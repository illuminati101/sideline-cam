package com.clawmedia.sidelinecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
 * - When recording starts, the service promotes itself to a camera/microphone foreground
 *   service. Android then lets it keep the camera after the activity leaves the screen,
 *   so recording carries on when the phone is locked or another app is opened.
 * - The preview is switched off whenever the activity is not visible, so the camera only
 *   feeds the video file.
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
    private var wakeLock: PowerManager.WakeLock? = null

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
            ACTION_START -> {
                if (goForeground()) {
                    startRecording()
                } else {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                if (recording != null) stopRecording() else stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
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

    fun stopRecording() {
        val current = recording ?: return
        state = State.STOPPING
        current.stop()
    }

    // ---- Recording ----

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun goForeground(): Boolean {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasAudioPermission()) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_RECORDING, buildRecordingNotification(), type)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            listener?.onMessage(getString(R.string.start_failed, e.message ?: e.javaClass.simpleName))
            false
        }
    }

    @SuppressLint("MissingPermission")
    @OptIn(ExperimentalPersistentRecording::class)
    private fun startRecording() {
        if (recording != null) return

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

            state = State.STARTING
            recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                onRecordEvent(event)
            }
            acquireWakeLock()
        } catch (e: Exception) {
            Log.e(TAG, "Recording start failed", e)
            recording = null
            state = State.IDLE
            listener?.onMessage(getString(R.string.start_failed, e.message ?: e.javaClass.simpleName))
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun onRecordEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> state = State.RECORDING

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
                }
                if (ui == null || event.hasError()) {
                    postResultNotification(event.hasError(), message, if (saved) uri else null)
                }

                state = State.IDLE
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                // Ends the "started" part of the service. If the app is still open it stays bound
                // for the preview; otherwise the service shuts down and releases the camera.
                stopSelf()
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

    private fun buildRecordingNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(R.string.notif_recording_title))
            .setContentText(getString(R.string.notif_recording_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .setUsesChronometer(true)
            .setContentIntent(openApp)
            .addAction(R.drawable.ic_stat_stop, getString(R.string.notif_stop), stop)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC) // Stop button works from the lock screen
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun postResultNotification(isProblem: Boolean, message: String, videoUri: Uri?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val tapIntent = if (videoUri != null) {
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(videoUri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(this, MainActivity::class.java)
        }
        val pending = PendingIntent.getActivity(
            this, 2, tapIntent,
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
        const val ACTION_START = "com.clawmedia.sidelinecam.START"
        const val ACTION_STOP = "com.clawmedia.sidelinecam.STOP"
        private const val CHANNEL_RECORDING = "recording"
        private const val CHANNEL_SAVED = "saved"
        private const val NOTIFICATION_RECORDING = 1
        private const val NOTIFICATION_RESULT = 2
        private const val MAX_RECORDING_MS = 6L * 60 * 60 * 1000 // 6 hours
    }
}
