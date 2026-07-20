package com.whitness.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.NumberPicker
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.whitness.app.databinding.ActivityMainBinding

/**
 * Single activity with three steps shown in sequence:
 * 1. battery optimisation exemption + background settings (mandatory gate),
 * 2. camera/microphone/notification permissions,
 * 3. the recorder UI (start/stop, timer, save-last buttons).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var saving = false

    private val essentialPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private val allPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            updateScreens()
        }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateRecordingUi()
    }

    private val saveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val finished = intent.getBooleanExtra(RecordingService.EXTRA_FINISHED, true)
            val message = intent.getStringExtra(RecordingService.EXTRA_MESSAGE) ?: return
            saving = !finished
            if (finished) {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
            updateRecordingUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBattery.setOnClickListener { openBatterySettings() }
        binding.btnAppSettings.setOnClickListener { openAppSettings() }
        binding.btnGrant.setOnClickListener { permissionLauncher.launch(allPermissions) }
        binding.btnToggle.setOnClickListener { toggleRecording() }

        mapOf(
            binding.btnSave5 to 5,
            binding.btnSave10 to 10,
            binding.btnSave20 to 20,
            binding.btnSave30 to 30,
            binding.btnSave60 to 60
        ).forEach { (button, minutes) -> button.setOnClickListener { saveLast(minutes) } }
        binding.btnSaveCustom.setOnClickListener { showCustomDurationDialog() }

        binding.preview.surfaceTextureListener = previewListener
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, stateReceiver,
            IntentFilter(RecordingService.BROADCAST_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this, saveReceiver,
            IntentFilter(RecordingService.BROADCAST_SAVE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        updateScreens()
    }

    override fun onStop() {
        unregisterReceiver(stateReceiver)
        unregisterReceiver(saveReceiver)
        super.onStop()
    }

    // ------------------------------------------------------------- onboarding

    private fun batteryExempt(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun permissionsGranted(): Boolean = essentialPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun updateScreens() {
        val batteryOk = batteryExempt()
        val permsOk = permissionsGranted()
        binding.batteryScreen.visibility = if (!batteryOk) View.VISIBLE else View.GONE
        binding.permissionScreen.visibility =
            if (batteryOk && !permsOk) View.VISIBLE else View.GONE
        binding.mainScreen.visibility = if (batteryOk && permsOk) View.VISIBLE else View.GONE
        binding.txtBatteryStatus.setText(
            if (batteryOk) R.string.battery_done else R.string.battery_pending
        )
        if (batteryOk && permsOk) updateRecordingUi()
    }

    private fun openBatterySettings() {
        val direct = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }
        if (direct.isFailure) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    // -------------------------------------------------------------- recording

    private fun toggleRecording() {
        if (RecordingState.isRecording) {
            startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
        } else {
            val rotation = if (Build.VERSION.SDK_INT >= 30) {
                display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
            }
            val degrees = when (rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            ContextCompat.startForegroundService(
                this,
                Intent(this, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_START)
                    .putExtra(RecordingService.EXTRA_ROTATION, degrees)
            )
        }
    }

    private fun saveLast(minutes: Int) {
        startService(
            Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_SAVE)
                .putExtra(RecordingService.EXTRA_MINUTES, minutes)
        )
    }

    private fun showCustomDurationDialog() {
        val picker = NumberPicker(this).apply {
            minValue = 1
            maxValue = RecordingService.MAX_MINUTES
            value = 15
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.custom_title)
            .setView(picker)
            .setPositiveButton(R.string.save) { _, _ -> saveLast(picker.value) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateRecordingUi() {
        val recording = RecordingState.isRecording
        binding.btnToggle.setText(if (recording) R.string.stop else R.string.start)
        if (recording) {
            if (RecordingState.startElapsedMs > 0) {
                binding.chronometer.base = RecordingState.startElapsedMs
            }
            binding.chronometer.start()
            binding.statusText.setText(if (saving) R.string.saving else R.string.recording)
            binding.recDot.visibility = View.VISIBLE
            binding.previewHint.visibility = View.GONE
        } else {
            binding.chronometer.stop()
            binding.chronometer.text = "00:00"
            binding.statusText.setText(R.string.ready)
            binding.recDot.visibility = View.GONE
            binding.previewHint.visibility = View.VISIBLE
        }
        val savesEnabled = recording && !saving
        listOf(
            binding.btnSave5, binding.btnSave10, binding.btnSave20,
            binding.btnSave30, binding.btnSave60, binding.btnSaveCustom
        ).forEach { it.isEnabled = savesEnabled }
    }

    // ---------------------------------------------------------------- preview

    private val previewListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            st.setDefaultBufferSize(RollingRecorder.WIDTH, RollingRecorder.HEIGHT)
            PreviewHolder.surface = Surface(st)
            applyPreviewTransform(width, height)
            refreshServicePreview()
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            applyPreviewTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            PreviewHolder.surface?.release()
            PreviewHolder.surface = null
            refreshServicePreview()
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    private fun refreshServicePreview() {
        if (RecordingState.isRecording) {
            startService(
                Intent(this, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_REFRESH_PREVIEW)
            )
        }
    }

    /** Centre-crop the 9:16 portrait video into the view without distortion. */
    private fun applyPreviewTransform(width: Int, height: Int) {
        if (width == 0 || height == 0) return
        val scale = maxOf(width / 9f, height / 16f)
        val matrix = Matrix()
        matrix.setScale(scale * 9f / width, scale * 16f / height, width / 2f, height / 2f)
        binding.preview.setTransform(matrix)
    }
}
