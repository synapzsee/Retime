package com.example.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

object VideoInspector {

    suspend fun extractMetadata(context: Context, uri: Uri): VideoMetadata =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            val extractor = MediaExtractor()
            try {
                retriever.setDataSource(context, uri)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 1280
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 720
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(100L) ?: 1000L
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                    ?: "video/mp4"

                extractor.setDataSource(context, uri, null)
                var videoTrackIdx = -1
                var hasAudio = false
                var detectedFps = 0f

                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val trackMime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (trackMime.startsWith("video/") && videoTrackIdx < 0) {
                        videoTrackIdx = i
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            detectedFps = runCatching {
                                format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                            }.getOrElse {
                                runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f)
                            }
                        }
                    } else if (trackMime.startsWith("audio/")) {
                        hasAudio = true
                    }
                }

                if (detectedFps <= 1f && videoTrackIdx >= 0) {
                    detectedFps = estimateFpsFromSamples(extractor, videoTrackIdx)
                }
                if (detectedFps <= 1f) {
                    val captureFps = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE
                    )?.toFloatOrNull() ?: 0f
                    detectedFps = if (captureFps > 1f) captureFps else 30f
                }

                VideoMetadata(
                    uri = uri,
                    displayName = queryDisplayName(context, uri),
                    width = width,
                    height = height,
                    durationMs = durationMs,
                    sourceFps = detectedFps.coerceIn(1f, 240f),
                    hasAudio = hasAudio,
                    mimeType = mime,
                    rotationDegrees = rotation,
                )
            } finally {
                runCatching { extractor.release() }
                runCatching { retriever.release() }
            }
        }

    private fun estimateFpsFromSamples(extractor: MediaExtractor, trackIndex: Int): Float {
        extractor.selectTrack(trackIndex)
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val timestamps = mutableListOf<Long>()
        var count = 0
        while (count < 45) {
            val pts = extractor.sampleTime
            if (pts < 0L) break
            timestamps.add(pts)
            count++
            if (!extractor.advance()) break
        }
        if (timestamps.size < 4) return 0f
        val sorted = timestamps.sorted()
        val deltas = mutableListOf<Long>()
        for (i in 1 until sorted.size) {
            val diff = sorted[i] - sorted[i - 1]
            if (diff in 2_000L..500_000L) {
                deltas.add(diff)
            }
        }
        if (deltas.isEmpty()) return 0f
        val medianDelta = deltas.sorted()[deltas.size / 2]
        return (1_000_000f / medianDelta.toFloat()).coerceIn(1f, 240f)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = it.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "clip.mp4"
    }

    suspend fun scanSceneCuts(
        context: Context,
        uri: Uri,
        startMs: Long,
        endMs: Long,
        threshold: Float,
        onProgress: (Float) -> Unit,
    ): List<Long> = withContext(Dispatchers.Default) {
        val spanMs = (endMs - startMs).coerceAtLeast(200L)
        val sampleCount = (spanMs / 150L).toInt().coerceIn(8, 60)
        val stepMs = spanMs / sampleCount.toFloat()
        val cuts = mutableListOf<Long>()
        val retriever = MediaMetadataRetriever()

        try {
            retriever.setDataSource(context, uri)
            var prevLuma: IntArray? = null

            for (i in 0..sampleCount) {
                coroutineContext.ensureActive()
                val timeMs = (startMs + (i * stepMs)).toLong().coerceIn(startMs, endMs)
                val timeUs = timeMs * 1000L
                val rawBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        64,
                        64,
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }

                if (rawBitmap != null) {
                    val scaled = if (rawBitmap.width > 64 || rawBitmap.height > 64) {
                        Bitmap.createScaledBitmap(rawBitmap, 32, 32, false).also {
                            if (it !== rawBitmap) rawBitmap.recycle()
                        }
                    } else {
                        rawBitmap
                    }
                    val luma = extractLumaArray(scaled)
                    scaled.recycle()

                    val previous = prevLuma
                    if (previous != null) {
                        val sad = normalizedSad(previous, luma)
                        if (sad >= threshold) {
                            cuts.add(timeMs)
                        }
                    }
                    prevLuma = luma
                }
                onProgress((i + 1).toFloat() / (sampleCount + 1).toFloat())
            }
            cuts
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractLumaArray(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            luma[i] = ((r * 77 + g * 150 + b * 29) shr 8)
        }
        return luma
    }

    private fun normalizedSad(a: IntArray, b: IntArray): Float {
        val len = minOf(a.size, b.size)
        if (len == 0) return 0f
        var diffSum = 0L
        for (i in 0 until len) {
            diffSum += abs(a[i] - b[i])
        }
        return (diffSum.toFloat() / (len * 255f)).coerceIn(0f, 1f)
    }

    fun formatTimecode(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val hundredths = (clamped % 1000L) / 10L
        return "%02d:%02d.%02d".format(mins, secs, hundredths)
    }

    fun formatFps(fps: Float): String {
        val rounded = (fps * 10f).roundToInt() / 10f
        return if (rounded % 1f == 0f) {
            rounded.toInt().toString()
        } else {
            "%.1f".format(rounded)
        }
    }
}
