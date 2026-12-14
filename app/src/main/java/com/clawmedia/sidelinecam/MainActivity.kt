package com.clawmedia.sidelinecam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity(), RecordingService.Listener {

    private lateinit var previewView: PreviewView
    private lateinit var recordButton: ImageButton
    private lateinit var timerText: TextView
    private lateinit var hintText: TextView
    private lateinit var batteryButton: Button

    private var service: RecordingService? = null
    private var bound = false
    private var videoRotation = Surface.ROTATION_0
    private var lastVolumeKeyAt = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as RecordingService.LocalBinder).service
            service = s
            s.setVideoRotation(videoRotation)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                s.attachPreview(previewView.surfaceProvider, displayRotation())
            }
            s.listener = this@MainActivity
            recordButton.isEnabled = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            recordButton.isEnabled = false
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshPermissionHint()
            if (hasPermission(Manifest.permission.CAMERA) &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                bindRecorder()
            }
        }

    // The screen stays upright, but the video is saved the way you hold the phone
    // (hold it sideways for landscape footage).
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation != videoRotation) {
                    videoRotation = rotation
                    service?.setVideoRotation(rotation)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview)
        recordButton = findViewById(R.id.record_button)
        timerText = findViewById(R.id.timer)
        hintText = findViewById(R.id.hint)
        batteryButton = findViewById(R.id.battery_button)

        // TextureView-based preview copes best with the app being backgrounded mid-recording.
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER

        val topBar = findViewById<View>(R.id.top_bar)
        val bottomBar = findViewById<View>(R.id.bottom_bar)
        val topPad = topBar.paddingTop
        val bottomPad = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.updatePadding(top = topPad + bars.top)
            bottomBar.updatePadding(bottom = bottomPad + bars.bottom)
            insets
        }

        recordButton.isEnabled = false
        recordButton.setOnClickListener { onRecordClicked() }
        batteryButton.setOnClickListener { requestBatteryExemption() }
        hintText.setOnClickListener {
            if (!hasPermission(Manifest.permission.CAMERA)) openAppSettings()
        }

        val missing = requiredPermissions().filterNot { hasPermission(it) }
        if (missing.isNotEmpty() && savedInstanceState == null) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    override fun onStart() {
        super.onStart()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        refreshPermissionHint()
        if (hasPermission(Manifest.permission.CAMERA)) bindRecorder()
    }

    override fun onResume() {
        super.onResume()
        // Opening the app arms it: volume buttons control recording while the phone is locked,
        // until you tap Close in the notification or swipe the app away.
        if (hasPermission(Manifest.permission.CAMERA)) armService(startRecording = false)
        service?.attachPreview(previewView.surfaceProvider, displayRotation())
        batteryButton.visibility = if (isIgnoringBatteryOptimizations()) View.GONE else View.VISIBLE
    }

    override fun onPause() {
        // Switch the preview off before the screen goes away. Recording (if any) carries on.
        service?.detachPreview()
        super.onPause()
    }

    override fun onStop() {
        orientationListener.disable()
        unbindRecorder()
        super.onStop()
    }

    // ---- Service binding ----

    private fun bindRecorder() {
        if (bound) return
        bound = bindService(
            Intent(this, RecordingService::class.java),
            connection,
            BIND_AUTO_CREATE
        )
    }

    private fun unbindRecorder() {
        if (!bound) return
        service?.let {
            it.listener = null
            it.detachPreview()
        }
        unbindService(connection)
        bound = false
        service = null
        recordButton.isEnabled = false
    }

    // ---- Recording controls ----

    private fun onRecordClicked() {
        val s = service ?: return
        if (!hasPermission(Manifest.permission.CAMERA)) {
            permissionLauncher.launch(requiredPermissions())
            return
        }
        if (s.armed) {
            s.toggleRecording()
        } else if (s.state == RecordingService.State.IDLE) {
            armService(startRecording = true)
        }
    }

    private fun armService(startRecording: Boolean) {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_ARM)
                    .putExtra(RecordingService.EXTRA_START_RECORDING, startRecording)
            )
        } catch (e: Exception) {
            Log.e("SidelineCam", "Could not start the recording service", e)
        }
    }

    // While the app is on screen the volume buttons work like a shutter button.
    // (When the phone is locked, RecordingService handles them instead.)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeKey(keyCode) && hasPermission(Manifest.permission.CAMERA)) {
            if (event.repeatCount == 0 && recordButton.isEnabled) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastVolumeKeyAt > 1000) {
                    lastVolumeKeyAt = now
                    onRecordClicked()
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeKey(keyCode) && hasPermission(Manifest.permission.CAMERA)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    override fun onStateChanged(state: RecordingService.State) {
        when (state) {
            RecordingService.State.IDLE -> {
                recordButton.setImageResource(R.drawable.ic_record_dot)
                recordButton.contentDescription = getString(R.string.start_recording)
                timerText.visibility = View.INVISIBLE
                hintText.setText(R.string.hint_idle)
                refreshPermissionHint()
            }
            RecordingService.State.STARTING -> {
                recordButton.setImageResource(R.drawable.ic_stop_square)
                recordButton.contentDescription = getString(R.string.stop_recording)
                timerText.text = formatDuration(0)
                timerText.visibility = View.VISIBLE
                hintText.setText(R.string.hint_starting)
            }
            RecordingService.State.RECORDING -> {
                recordButton.setImageResource(R.drawable.ic_stop_square)
                recordButton.contentDescription = getString(R.string.stop_recording)
                timerText.visibility = View.VISIBLE
                hintText.setText(R.string.hint_recording)
            }
            RecordingService.State.STOPPING -> {
                hintText.setText(R.string.hint_saving)
            }
        }
    }

    override fun onDurationChanged(nanos: Long) {
        timerText.text = formatDuration(nanos)
    }

    override fun onMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ---- Permissions & settings ----

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list.toTypedArray()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun refreshPermissionHint() {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            hintText.setText(R.string.hint_need_camera)
        } else if (service == null || service?.state == RecordingService.State.IDLE) {
            hintText.setText(R.string.hint_idle)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
        )
    }

    // ---- Helpers ----

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }

    private fun formatDuration(nanos: Long): String {
        val total = TimeUnit.NANOSECONDS.toSeconds(nanos)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
