package com.whitness.app

import android.os.SystemClock
import android.view.Surface

/**
 * In-process state shared between [RecordingService] and [MainActivity].
 * Both run in the same process, so plain volatile fields are enough.
 */
object RecordingState {
    @Volatile var isRecording = false
    @Volatile var startWallMs = 0L
    @Volatile var startElapsedMs = 0L

    fun reset() {
        isRecording = false
        startWallMs = 0L
        startElapsedMs = 0L
    }

    fun markStarted() {
        startWallMs = System.currentTimeMillis()
        startElapsedMs = SystemClock.elapsedRealtime()
        isRecording = true
    }
}

/** Holder for the preview surface owned by the activity's TextureView. */
object PreviewHolder {
    @Volatile var surface: Surface? = null
}
