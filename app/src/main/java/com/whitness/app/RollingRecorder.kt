package com.whitness.app

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.text.format.DateUtils
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor

/**
 * Records camera + microphone continuously into 1-minute MP4 segments and keeps
 * only the last [WINDOW_MS] worth on disk (the rolling window). Segments are
 * chained with [MediaRecorder.setNextOutputFile], so there is no gap between
 * them; a watchdog rotates manually if the seamless switch is not delivered.
 *
 * All work happens on a single [HandlerThread]; the public methods are safe to
 * call from any thread.
 */
@SuppressLint("MissingPermission") // runtime permissions are guaranteed by MainActivity
class RollingRecorder(
    private val context: Context,
    private val rotationDegrees: Int,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit
) {
    data class Segment(val file: File, val startMs: Long, var endMs: Long = Long.MAX_VALUE)

    companion object {
        const val SEGMENT_MS = 60_000L
        const val WINDOW_MS = 62 * 60_000L
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val VIDEO_BIT_RATE = 4_000_000
        const val AUDIO_BIT_RATE = 128_000
    }

    private val thread = HandlerThread("whitness-rec").apply { start() }
    private val handler = Handler(thread.looper)
    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val segmentDir =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "segments")
    private val segments = ArrayList<Segment>()

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var armedNextFile: File? = null
    private var cameraId: String? = null
    private var segmentCounter = 0
    private var lastRolloverAt = 0L
    @Volatile private var running = false
    private var failed = false

    private val rolloverWatchdog = object : Runnable {
        override fun run() {
            if (!running) return
            if (System.currentTimeMillis() - lastRolloverAt > SEGMENT_MS + 15_000L) {
                rotate()
            }
            handler.postDelayed(this, SEGMENT_MS)
        }
    }

    fun start() {
        handler.post {
            wipeSegments()
            segmentDir.mkdirs()
            openCamera()
        }
    }

    fun stop(onStopped: () -> Unit = {}) {
        handler.post {
            running = false
            handler.removeCallbacks(rolloverWatchdog)
            session?.close()
            session = null
            teardownRecorder()
            camera?.close()
            camera = null
            wipeSegments()
            thread.quitSafely()
            onStopped()
        }
    }

    fun refreshPreview() {
        handler.post { if (running) rebuildSession() }
    }

    /**
     * Finalises the in-progress segment (with a brief seamless restart), then
     * merges everything inside the last [windowMs] into the gallery.
     */
    fun saveLast(windowMs: Long, executor: Executor, callback: (Boolean, String) -> Unit) {
        handler.post {
            if (!running) {
                callback(false, context.getString(R.string.not_recording))
                return@post
            }
            val now = System.currentTimeMillis()
            rotate()
            if (!running) { // rotate failed, onError already fired
                callback(false, context.getString(R.string.err_recorder))
                return@post
            }
            val windowStart = now - windowMs
            val covering = segments.filter { it.endMs > windowStart && it.file.length() > 0L }
            if (covering.isEmpty()) {
                callback(false, context.getString(R.string.no_footage))
                return@post
            }
            val trimUs = (windowStart - covering.first().startMs).coerceAtLeast(0L) * 1000L
            val files = covering.map { it.file }
            val seconds = ((now - covering.first().startMs) / 1000L).coerceIn(1L, windowMs / 1000L)
            executor.execute {
                val result = SegmentMerger.mergeIntoGallery(context, files, trimUs)
                handler.post {
                    when (result) {
                        is SegmentMerger.Result.Ok -> callback(
                            true,
                            context.getString(R.string.saved_msg, DateUtils.formatElapsedTime(seconds))
                        )
                        is SegmentMerger.Result.Err -> callback(false, result.message)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ camera

    private fun openCamera() {
        try {
            val id = cameraManager.cameraIdList.firstOrNull { candidate ->
                cameraManager.getCameraCharacteristics(candidate)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.first()
            cameraId = id
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    startRecorderChain()
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    fail(context.getString(R.string.err_camera))
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    fail(context.getString(R.string.err_camera) + " ($error)")
                }
            }, handler)
        } catch (e: Exception) {
            fail(context.getString(R.string.err_camera) + ": " + (e.message ?: e.javaClass.simpleName))
        }
    }

    @Suppress("DEPRECATION") // the simple session API is fine for two static targets
    private fun rebuildSession() {
        val cam = camera ?: return
        val rec = recorder ?: return
        try {
            session?.close()
            session = null
            val targets = ArrayList<Surface>()
            targets.add(rec.surface)
            PreviewHolder.surface?.takeIf { it.isValid }?.let { targets.add(it) }
            cam.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    try {
                        session = s
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        targets.forEach { req.addTarget(it) }
                        s.setRepeatingRequest(req.build(), null, handler)
                    } catch (e: Exception) {
                        fail(context.getString(R.string.err_camera))
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail(context.getString(R.string.err_camera))
                }
            }, handler)
        } catch (e: Exception) {
            fail(context.getString(R.string.err_camera))
        }
    }

    private fun orientationHint(): Int {
        val id = cameraId ?: return 90
        val sensor = runCatching {
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SENSOR_ORIENTATION)
        }.getOrNull() ?: 90
        // back camera only
        return (sensor - rotationDegrees + 360) % 360
    }

    // ---------------------------------------------------------------- recorder

    private fun startRecorderChain() {
        try {
            val first = newSegmentFile()
            val rec = buildRecorder(first)
            rec.start()
            val next = newSegmentFile()
            if (!tryArmNext(rec, next)) {
                // Seamless switching unsupported; the watchdog will rotate instead.
                armedNextFile = null
            } else {
                armedNextFile = next
            }
            recorder = rec
            currentFile = first
            segments.add(Segment(first, System.currentTimeMillis()))
            lastRolloverAt = System.currentTimeMillis()
            running = true
            handler.postDelayed(rolloverWatchdog, SEGMENT_MS)
            rebuildSession()
            onReady()
        } catch (e: Exception) {
            fail(context.getString(R.string.err_recorder) + ": " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun buildRecorder(out: File): MediaRecorder {
        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(context) else MediaRecorder()
        rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        rec.setVideoSize(WIDTH, HEIGHT)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(VIDEO_BIT_RATE)
        rec.setAudioChannels(1)
        rec.setAudioSamplingRate(44100)
        rec.setAudioEncodingBitRate(AUDIO_BIT_RATE)
        rec.setOrientationHint(orientationHint())
        rec.setOutputFile(out.absolutePath)
        rec.setMaxDuration(SEGMENT_MS.toInt())
        rec.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onRollover()
        }
        rec.setOnErrorListener { _, what, extra ->
            fail(context.getString(R.string.err_recorder) + " ($what/$extra)")
        }
        rec.prepare()
        return rec
    }

    /** Arms [file] as the recorder's next output. Returns false if unsupported. */
    private fun tryArmNext(rec: MediaRecorder, file: File): Boolean = try {
        rec.setNextOutputFile(file)
        true
    } catch (e: Exception) {
        file.delete()
        false
    }

    private fun onRollover() {
        if (!running) return
        val now = System.currentTimeMillis()
        lastRolloverAt = now
        segments.lastOrNull()?.endMs = now
        val armed = armedNextFile
        if (armed == null) {
            // No seamless file armed (should not normally happen); rotate manually.
            rotate()
            return
        }
        segments.add(Segment(armed, now))
        currentFile = armed
        val next = newSegmentFile()
        if (tryArmNext(recorder ?: return, next)) {
            armedNextFile = next
        } else {
            armedNextFile = null
        }
        pruneSegments()
    }

    /**
     * Stops the current recorder (finalising its segment) and immediately starts
     * a fresh one. There is a short gap; used for saves and as a fallback when
     * seamless switching is unavailable.
     */
    private fun rotate() {
        val now = System.currentTimeMillis()
        lastRolloverAt = now
        try {
            session?.close()
            session = null
            val rec = recorder ?: return
            recorder = null
            try {
                rec.stop()
                segments.lastOrNull()?.endMs = now
            } catch (e: RuntimeException) {
                // Segment too short to finalise — drop it.
                if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                currentFile?.delete()
            }
            rec.setOnInfoListener(null)
            rec.setOnErrorListener(null)
            rec.release()

            val first = newSegmentFile()
            val newRec = buildRecorder(first)
            newRec.start()
            val next = newSegmentFile()
            armedNextFile = if (tryArmNext(newRec, next)) next else null
            recorder = newRec
            currentFile = first
            segments.add(Segment(first, System.currentTimeMillis()))
            rebuildSession()
        } catch (e: Exception) {
            fail(context.getString(R.string.err_recorder) + ": " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun teardownRecorder() {
        val rec = recorder ?: return
        recorder = null
        try {
            rec.setOnInfoListener(null)
            rec.setOnErrorListener(null)
            rec.stop()
        } catch (_: Exception) {
        }
        rec.release()
    }

    // ---------------------------------------------------------------- segments

    private fun pruneSegments() {
        val cutoff = System.currentTimeMillis() - WINDOW_MS
        val it = segments.iterator()
        while (segments.size > 1 && it.hasNext()) {
            val s = it.next()
            if (s.endMs < cutoff) {
                it.remove()
                s.file.delete()
            } else {
                break
            }
        }
    }

    private fun newSegmentFile(): File {
        segmentDir.mkdirs()
        return File(segmentDir, "seg_${System.currentTimeMillis()}_${segmentCounter++}.mp4")
    }

    private fun wipeSegments() {
        segments.clear()
        segmentDir.listFiles()?.forEach { it.delete() }
    }

    private fun fail(message: String) {
        if (failed) return
        failed = true
        running = false
        onError(message)
    }
}
