package com.clawmedia.sidelinecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the camera for the whole app.
 *
 * - While the screen is open, MainActivity binds to this service and shows the live preview.
 * - Opening the app "arms" the service: it becomes a camera/microphone foreground service and
 *   stays that way between recordings until you tap Close in its notification, swipe the app
 *   away, or it sits idle for an hour. Android lets a foreground service started from the
 *   open app keep using the camera after the app leaves the screen.
 * - While armed and the phone is locked (or the screen is off), a "remote volume" media
 *   session receives the volume buttons, so either button starts / stops recording.
 *   When the phone is unlocked the session is switched off and the buttons work as normal.
 */
class RecordingService : LifecycleService() {

    enum class State { IDLE, STARTING, RECORDING, STOPPING }

    interface Listener {
        fun onStateChanged(state: State)
        fun onDurationChanged(nanos: Long)
        fun onMessage(message: String)
    }

    inner class LocalBinder : Binder() {
        val service: RecordingService get() = this@RecordingService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    // 16:9 preview so what you see on screen matches the framing of the Full HD video.
    private val preview: Preview = Preview.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()
        )
        .build()

    private val recorder: Recorder = Recorder.Builder()
        .setQualitySelector(
            QualitySelector.from(
                Quality.FHD,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
            )
        )
        .build()

    private val videoCapture: VideoCapture<Recorder> = VideoCapture.withOutput(recorder)

    private var recording: Recording? = null
    private var recordingStartedAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    /** True while running as a foreground service with volume-button control switched on. */
    var armed = false
        private set
    private var closeAfterStop = false

    // Volume-button control
    private var mediaSession: MediaSession? = null
    private var screenReceiverRegistered = false
    private var lastVolumeEventAt = 0L
    private var lastToggleAt = 0L

    var state: State = State.IDLE
        private set(value) {
            field = value
            listener?.onStateChanged(value)
        }

    /** Set by MainActivity while it is on screen; null when the app is in the background. */
    var listener: Listener? = null
        set(value) {
            field = value
            value?.onStateChanged(state)
            if (value == null) scheduleIdleTimeout() else cancelIdleTimeout()
        }

    override fun onCreate() {
        super.onCreate()
        createChannels()

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (lifecycle.currentState == Lifecycle.State.DESTROYED) return@addListener
            try {
                val provider = future.get()
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    videoCapture
                )
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                listener?.onMessage(getString(R.string.camera_failed, e.message ?: e.javaClass.simpleName))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            // From the open app (startForegroundService), so it is allowed to go foreground.
            ACTION_ARM -> {
                if (arm()) {
                    if (intent.getBooleanExtra(EXTRA_START_RECORDING, false)) startRecording()
                } else {
                    stopSelf(startId)
                }
            }
            // From the notification buttons and the idle alarm.
            ACTION_RECORD -> if (armed) startRecording() else stopSelf(startId)
            ACTION_STOP -> if (armed) stopRecording() else stopSelf(startId)
            ACTION_CLOSE -> close()
            ACTION_IDLE_CHECK -> onIdleTimeout()
        }
        return START_NOT_STICKY
    }

    /** Swiping the app away from Recent apps closes it (after the current clip, if recording). */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (state == State.IDLE) disarm() else closeAfterStop = true
    }

    override fun onDestroy() {
        cancelIdleTimeout()
        tearDownVolumeButtons()
        recording?.stop()
        recording = null
        releaseWakeLock()
        super.onDestroy() // Lifecycle goes to DESTROYED here, which releases the camera.
    }

    // ---- Called by MainActivity (main thread) ----

    fun attachPreview(surfaceProvider: Preview.SurfaceProvider, displayRotation: Int) {
        preview.targetRotation = displayRotation
        preview.setSurfaceProvider(surfaceProvider)
    }

    fun detachPreview() {
        // Takes the preview out of the camera pipeline; video recording is unaffected.
        preview.setSurfaceProvider(null)
    }

    /** Which way up the video is saved. Only changes between recordings, never mid-clip. */
    fun setVideoRotation(rotation: Int) {
        if (recording == null) {
            videoCapture.targetRotation = rotation
        }
    }

    fun toggleRecording() {
        when (state) {
            State.IDLE -> startRecording()
            State.STARTING, State.RECORDING -> stopRecording()
            State.STOPPING -> Unit
        }
    }

    fun stopRecording() {
        val current = recording ?: return
        state = State.STOPPING
        updateOngoingNotification()
        current.stop()
    }

    // ---- Arming (foreground service + volume buttons) ----

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun arm(): Boolean {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasAudioPermission()) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ONGOING, buildOngoingNotification(), type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            if (!armed) {
                listener?.onMessage(getString(R.string.start_failed, e.message ?: e.javaClass.simpleName))
            }
            return armed
        }
        if (!armed) {
            armed = true
            setUpVolumeButtons()
        }
        scheduleIdleTimeout()
        return true
    }

    private fun close() {
        if (recording != null) {
            closeAfterStop = true
            stopRecording()
        } else {
            disarm()
        }
    }

    private fun disarm() {
        armed = false
        closeAfterStop = false
        cancelIdleTimeout()
        tearDownVolumeButtons()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Ends the "started" part. If the app is still open it stays bound for the preview;
        // otherwise the service shuts down and releases the camera.
        stopSelf()
    }

    private val volumeProvider = object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 10, 5) {
        override fun onAdjustVolume(direction: Int) {
            // direction 0 is sent when the button is released; ignore it.
            if (direction != 0) onVolumeButton()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateVolumeButtonRouting()
        }
    }

    private fun setUpVolumeButtons() {
        if (mediaSession != null) return
        val session = MediaSession(this, "SidelineCam")
        // A callback must be set, otherwise the session never forwards volume presses.
        session.setCallback(object : MediaSession.Callback() {}, mainHandler)
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                .build()
        )
        session.setPlaybackToRemote(volumeProvider)
        mediaSession = session

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true

        updateVolumeButtonRouting()
    }

    private fun tearDownVolumeButtons() {
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
    }

    /** Volume buttons come to us only while the phone is locked or the screen is off. */
    private fun updateVolumeButtonRouting() {
        val session = mediaSession ?: return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        val phoneLocked = !pm.isInteractive || km.isKeyguardLocked
        if (session.isActive != phoneLocked) session.isActive = phoneLocked
    }

    private fun onVolumeButton() {
        val now = SystemClock.elapsedRealtime()
        val sinceLastEvent = now - lastVolumeEventAt
        lastVolumeEventAt = now
        // Holding a button sends a stream of repeats: only the first press of a hold counts,
        // and a short cool-down stops an accidental double press from undoing itself.
        if (sinceLastEvent < KEY_REPEAT_GAP_MS || now - lastToggleAt < TOGGLE_COOLDOWN_MS) return
        lastToggleAt = now
        toggleRecording()
    }

    // ---- Recording ----

    @SuppressLint("MissingPermission")
    @OptIn(ExperimentalPersistentRecording::class)
    private fun startRecording() {
        if (!armed || recording != null) return
        cancelIdleTimeout()

        val name = "Sideline_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Sideline Cam")
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        try {
            // Persistent: the clip survives the camera pipeline being reconfigured when the
            // preview is switched off or back on as you leave and return to the app.
            var pending = recorder.prepareRecording(this, output).asPersistentRecording()
            if (hasAudioPermission()) pending = pending.withAudioEnabled()

            recordingStartedAt = System.currentTimeMillis()
            state = State.STARTING
            recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                onRecordEvent(event)
            }
            acquireWakeLock()
            updateOngoingNotification()
        } catch (e: Exception) {
            Log.e(TAG, "Recording start failed", e)
            recording = null
            state = State.IDLE
            listener?.onMessage(getString(R.string.start_failed, e.message ?: e.javaClass.simpleName))
            if (listener == null) buzz(BUZZ_ERROR)
            updateOngoingNotification()
            scheduleIdleTimeout()
        }
    }

    private fun onRecordEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> {
                state = State.RECORDING
                updateOngoingNotification()
                if (listener == null) buzz(BUZZ_START)
            }

            is VideoRecordEvent.Status ->
                listener?.onDurationChanged(event.recordingStats.recordedDurationNanos)

            is VideoRecordEvent.Finalize -> {
                recording = null
                releaseWakeLock()

                val uri = event.outputResults.outputUri
                val saved = uri != Uri.EMPTY
                val message = when (event.error) {
                    VideoRecordEvent.Finalize.ERROR_NONE -> getString(R.string.saved_ok)
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> getString(R.string.saved_storage_full)
                    VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ->
                        if (saved) getString(R.string.saved_camera_lost) else getString(R.string.not_saved)
                    VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> getString(R.string.not_saved_no_data)
                    else -> if (saved) getString(R.string.saved_with_problem) else getString(R.string.not_saved)
                }
                if (event.hasError()) Log.w(TAG, "Recording finished with error ${event.error}", event.cause)

                val ui = listener
                if (ui != null) {
                    ui.onMessage(message)
                } else {
                    buzz(if (saved) BUZZ_STOP else BUZZ_ERROR)
                }
                if (event.hasError()) {
                    postResultNotification(true, message, if (saved) uri else null)
                }

                state = State.IDLE
                if (closeAfterStop || !armed) {
                    disarm()
                } else {
                    updateOngoingNotification()
                    scheduleIdleTimeout()
                }
            }
        }
    }

    // ---- Keep the CPU awake while recording with the screen off ----

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SidelineCam:recording").apply {
            setReferenceCounted(false)
            acquire(MAX_RECORDING_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---- Vibration feedback (so you know what happened without looking) ----

    @Suppress("DEPRECATION")
    private fun buzz(pattern: LongArray) {
        val vibrator: Vibrator =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
        if (!vibrator.hasVibrator()) return
        val effect = VibrationEffect.createWaveform(pattern, -1)
        // Alarm usage so the buzz still happens when the phone is on silent at a game.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            vibrator.vibrate(
                effect,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            )
        }
    }

    // ---- Auto-close after an hour armed but not recording ----

    private fun idleAlarmIntent(): PendingIntent = PendingIntent.getService(
        this, 4,
        Intent(this, RecordingService::class.java).setAction(ACTION_IDLE_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun scheduleIdleTimeout() {
        cancelIdleTimeout()
        if (!armed || state != State.IDLE || listener != null) return
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        am.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + IDLE_TIMEOUT_MS,
            idleAlarmIntent()
        )
    }

    private fun cancelIdleTimeout() {
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        am.cancel(idleAlarmIntent())
    }

    private fun onIdleTimeout() {
        if (!armed) {
            if (listener == null) stopSelf()
            return
        }
        if (state != State.IDLE || listener != null) return
        postClosedNotice()
        disarm()
    }

    // ---- Notifications ----

    private fun createChannels() {
        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RECORDING,
                getString(R.string.channel_recording),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SAVED,
                getString(R.string.channel_saved),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this, requestCode,
        Intent(this, RecordingService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildOngoingNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC) // buttons work from the lock screen
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        when (state) {
            State.STARTING, State.RECORDING -> builder
                .setContentTitle(getString(R.string.notif_recording_title))
                .setContentText(getString(R.string.notif_recording_text))
                .setShowWhen(true)
                .setWhen(recordingStartedAt)
                .setUsesChronometer(true)
                .addAction(R.drawable.ic_stat_stop, getString(R.string.notif_stop), serviceIntent(ACTION_STOP, 1))

            State.STOPPING -> builder
                .setContentTitle(getString(R.string.notif_saving_title))
                .setShowWhen(false)

            State.IDLE -> builder
                .setContentTitle(getString(R.string.notif_ready_title))
                .setContentText(getString(R.string.notif_ready_text))
                .setShowWhen(false)
                .addAction(R.drawable.ic_stat_rec, getString(R.string.notif_record), serviceIntent(ACTION_RECORD, 2))
                .addAction(R.drawable.ic_stat_close, getString(R.string.notif_close), serviceIntent(ACTION_CLOSE, 3))
        }
        return builder.build()
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun updateOngoingNotification() {
        if (!armed || !canPostNotifications()) return
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ONGOING, buildOngoingNotification())
    }

    @SuppressLint("MissingPermission")
    private fun postClosedNotice() {
        if (!canPostNotifications()) return
        val notification = NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(R.string.notif_closed_title))
            .setContentText(getString(R.string.notif_closed_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.notif_closed_text)))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 5, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(this).notify(NOTIFICATION_CLOSED, notification)
    }

    @SuppressLint("MissingPermission")
    private fun postResultNotification(isProblem: Boolean, message: String, videoUri: Uri?) {
        if (!canPostNotifications()) return

        val tapIntent = if (videoUri != null) {
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(videoUri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(this, MainActivity::class.java)
        }
        val pending = PendingIntent.getActivity(
            this, 6, tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_SAVED)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(if (isProblem) R.string.notif_problem_title else R.string.notif_saved_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(this).notify(NOTIFICATION_RESULT, notification)
    }

    companion object {
        private const val TAG = "SidelineCam"
        const val ACTION_ARM = "com.clawmedia.sidelinecam.ARM"
        const val EXTRA_START_RECORDING = "start_recording"
        private const val ACTION_RECORD = "com.clawmedia.sidelinecam.RECORD"
        private const val ACTION_STOP = "com.clawmedia.sidelinecam.STOP"
        private const val ACTION_CLOSE = "com.clawmedia.sidelinecam.CLOSE"
        private const val ACTION_IDLE_CHECK = "com.clawmedia.sidelinecam.IDLE_CHECK"
        private const val CHANNEL_RECORDING = "recording"
        private const val CHANNEL_SAVED = "saved"
        private const val NOTIFICATION_ONGOING = 1
        private const val NOTIFICATION_RESULT = 2
        private const val NOTIFICATION_CLOSED = 3
        private const val MAX_RECORDING_MS = 6L * 60 * 60 * 1000 // 6 hours
        private const val IDLE_TIMEOUT_MS = 60L * 60 * 1000 // 1 hour
        private const val KEY_REPEAT_GAP_MS = 350L
        private const val TOGGLE_COOLDOWN_MS = 1000L
        private val BUZZ_START = longArrayOf(0, 250)
        private val BUZZ_STOP = longArrayOf(0, 120, 120, 120)
        private val BUZZ_ERROR = longArrayOf(0, 100, 100, 100, 100, 100)
    }
}
