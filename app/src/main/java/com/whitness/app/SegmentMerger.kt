package com.whitness.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Concatenates recorded MP4 segments into a single MP4 inside
 * Movies/WhitnessRecordings via MediaStore, without re-encoding.
 * Optionally trims the start of the first segment to a keyframe so the saved
 * clip starts close to the requested duration.
 */
object SegmentMerger {

    sealed interface Result {
        data class Ok(val uri: Uri) : Result
        data class Err(val message: String) : Result
    }

    fun mergeIntoGallery(context: Context, inputs: List<File>, trimFirstUs: Long): Result {
        val name = "WIT_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/WhitnessRecordings"
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: return Result.Err(context.getString(R.string.err_save))
        return try {
            val pfd = resolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Cannot open output")
            pfd.use { merge(inputs, trimFirstUs, it.fileDescriptor) }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                null,
                null
            )
            Result.Ok(uri)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            Result.Err(
                context.getString(R.string.err_save) + ": " +
                    (e.message ?: e.javaClass.simpleName)
            )
        }
    }

    /** One read position over a single track of a segment file. */
    private class Cursor(val extractor: MediaExtractor, val mime: String) {
        var firstPts: Long = 0
        var pts: Long = Long.MAX_VALUE
        var done: Boolean = false
    }

    private fun merge(inputs: List<File>, trimFirstUs: Long, out: FileDescriptor) {
        val muxer = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        val muxerTracks = HashMap<String, Int>()   // mime -> muxer track index
        val runningBase = HashMap<String, Long>()  // mime -> pts base for the current file
        val lastWritten = HashMap<String, Long>()  // mime -> last written pts
        val prevWritten = HashMap<String, Long>()  // mime -> pts written before the last one
        var muxerStarted = false
        var wroteAnything = false

        try {
            inputs.forEachIndexed { fileIndex, file ->
                // Discover tracks and (for the first file) register them with the muxer.
                val trackExtractor = MediaExtractor()
                trackExtractor.setDataSource(file.absolutePath)
                val tracks = ArrayList<Pair<Int, String>>()
                for (i in 0 until trackExtractor.trackCount) {
                    val format = trackExtractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                    tracks.add(i to mime)
                    if (!muxerStarted && !muxerTracks.containsKey(mime)) {
                        muxerTracks[mime] = muxer.addTrack(format)
                    }
                }
                trackExtractor.release()
                if (!muxerStarted) {
                    muxer.start()
                    muxerStarted = true
                }

                // One cursor per track so audio/video can be interleaved by pts.
                val cursors = tracks.map { (trackIndex, mime) ->
                    val ex = MediaExtractor()
                    ex.setDataSource(file.absolutePath)
                    ex.selectTrack(trackIndex)
                    if (fileIndex == 0 && trimFirstUs > 0) {
                        // All our frames are self-contained after a keyframe; previous
                        // sync keeps the video cut on a keyframe and audio close to it.
                        ex.seekTo(trimFirstUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }
                    Cursor(ex, mime).apply {
                        val t = ex.sampleTime
                        if (t < 0) {
                            done = true
                        } else {
                            firstPts = t
                            pts = t
                        }
                    }
                }

                while (true) {
                    var current: Cursor? = null
                    for (c in cursors) {
                        if (!c.done && c.pts < (current?.pts ?: Long.MAX_VALUE)) current = c
                    }
                    if (current == null) break
                    val outTrack = muxerTracks[current.mime]
                    if (outTrack == null) {
                        current.done = true
                        continue
                    }
                    buffer.clear()
                    val size = current.extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        current.done = true
                        continue
                    }
                    var pts = current.pts - current.firstPts + (runningBase[current.mime] ?: 0L)
                    val last = lastWritten[current.mime]
                    if (last != null && pts <= last) pts = last + 1
                    info.set(0, size, pts, current.extractor.sampleFlags)
                    muxer.writeSampleData(outTrack, buffer, info)
                    if (last != null) prevWritten[current.mime] = last
                    lastWritten[current.mime] = pts
                    wroteAnything = true
                    if (!current.extractor.advance()) {
                        current.done = true
                        current.pts = Long.MAX_VALUE
                    } else {
                        current.pts = current.extractor.sampleTime
                    }
                }
                cursors.forEach { it.extractor.release() }

                // The next file continues right after this file's last frame.
                for ((mime, last) in lastWritten) {
                    val prev = prevWritten[mime]
                    val delta = if (prev != null && last > prev) last - prev else 1L
                    runningBase[mime] = last + delta
                }
            }
            if (!wroteAnything) throw IOException("No samples to write")
        } finally {
            if (muxerStarted) try {
                muxer.stop()
            } catch (_: Exception) {
            }
            muxer.release()
        }
    }
}
