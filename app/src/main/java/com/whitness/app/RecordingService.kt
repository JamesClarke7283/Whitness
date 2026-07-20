package com.whitness.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.Executors

/**
 * Foreground service (camera + microphone) that owns the [RollingRecorder].
 * Started from the main screen; keeps recording while the app is in the
 * background and shows an ongoing notification with the elapsed time.
 */
class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.whitness.app.action.START"
        const val ACTION_STOP = "com.whitness.app.action.STOP"
        const val ACTION_SAVE = "com.whitness.app.action.SAVE"
        const val ACTION_REFRESH_PREVIEW = "com.whitness.app.action.REFRESH_PREVIEW"
        const val EXTRA_MINUTES = "extra_minutes"
        const val EXTRA_ROTATION = "extra_rotation"

        const val BROADCAST_STATE = "com.whitness.app.broadcast.STATE"
        const val BROADCAST_SAVE = "com.whitness.app.broadcast.SAVE"
        const val EXTRA_FINISHED = "extra_finished"
        const val EXTRA_SUCCESS = "extra_success"
        const val EXTRA_MESSAGE = "extra_message"

        const val MAX_MINUTES = 60
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 42
    }

    private var recorder: RollingRecorder? = null
    private val saveExecutor = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var saving = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(intent.getIntExtra(EXTRA_ROTATION, 0))
            ACTION_SAVE -> saveLast(intent.getIntExtra(EXTRA_MINUTES, 5))
            ACTION_STOP -> stopRecording()
            ACTION_REFRESH_PREVIEW -> recorder?.refreshPreview()
            null -> stopSelf() // restarted after process death: nothing sensible to resume
        }
        return START_STICKY
    }

    override fun onDestroy() {
        recorder?.stop {}
        saveExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startRecording(rotationDegrees: Int) {
        if (RecordingState.isRecording || recorder != null) return
        goForeground()
        acquireWakeLock()
        val r = RollingRecorder(
            context = this,
            rotationDegrees = rotationDegrees,
            onReady = {
                RecordingState.markStarted()
                broadcastState()
                updateNotification()
            },
            onError = { message ->
                broadcastSave(finished = true, success = false, message = message)
                stopRecording()
            }
        )
        recorder = r
        r.start()
    }

    private fun stopRecording() {
        val r = recorder
        recorder = null
        RecordingState.reset()
        broadcastState()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        releaseWakeLock()
        if (r == null) {
            stopSelf()
            return
        }
        r.stop { stopSelf() }
    }

    private fun saveLast(minutes: Int) {
        val r = recorder
        if (!RecordingState.isRecording || r == null) {
            broadcastSave(finished = true, success = false, message = getString(R.string.not_recording))
            return
        }
        if (saving) {
            broadcastSave(finished = true, success = false, message = getString(R.string.save_in_progress))
            return
        }
        saving = true
        broadcastSave(finished = false, success = true, message = getString(R.string.saving))
        r.saveLast(minutes * 60_000L, saveExecutor) { success, message ->
            saving = false
            broadcastSave(finished = true, success = success, message = message)
        }
    }

    // ------------------------------------------------------------- foreground

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (RecordingState.startWallMs > 0) {
            builder.setWhen(RecordingState.startWallMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
        }
        return builder.build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "whitness:recording")
                .apply { setReferenceCounted(false) }
        }
        runCatching { wakeLock?.acquire() }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    // ------------------------------------------------------------- broadcasts

    private fun broadcastState() {
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
    }

    private fun broadcastSave(finished: Boolean, success: Boolean, message: String) {
        sendBroadcast(
            Intent(BROADCAST_SAVE).setPackage(packageName)
                .putExtra(EXTRA_FINISHED, finished)
                .putExtra(EXTRA_SUCCESS, success)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }
}
