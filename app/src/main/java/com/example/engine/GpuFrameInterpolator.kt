package com.example.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.example.model.InterpolationConfig
import com.example.model.ResolutionPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

data class RenderResult(
    val outputFile: File,
    val outWidth: Int,
    val outHeight: Int,
    val totalFrames: Int,
    val sceneCutsSkipped: Int,
    val renderDurationMs: Long,
)

data class RenderProgressUpdate(
    val currentFrame: Int,
    val totalFrames: Int,
    val processedFps: Float,
    val elapsedMs: Long,
    val etaMs: Long,
    val sceneCutsDetected: Int,
)

class GpuFrameInterpolator(private val context: Context) {

    suspend fun interpolate(
        config: InterpolationConfig,
        outputFile: File,
        isCancelled: () -> Boolean,
        onProgress: (RenderProgressUpdate) -> Unit,
    ): RenderResult {
        val glExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "RetimeGpuRenderThread")
        }
        val glDispatcher = glExecutor.asCoroutineDispatcher()
        return try {
            // Brief settle window so preview ExoPlayer decoders release before hardware encoder/decoder allocation
            delay(80L)
            withContext(glDispatcher) {
                val startClockMs = System.currentTimeMillis()
                val videoExtractor = MediaExtractor()
                var audioExtractor: MediaExtractor? = null
                var decoder: MediaCodec? = null
                var encoder: MediaCodec? = null
                var muxer: MediaMuxer? = null
                var eglSurface: EglVideoSurface? = null
                var shaders: RifeFlowShaders? = null

                try {
            videoExtractor.setDataSource(context, config.sourceUri, null)
            val videoTrackIndex = findTrackIndex(videoExtractor, "video/")
            require(videoTrackIndex >= 0) { "Source file has no video track." }
            videoExtractor.selectTrack(videoTrackIndex)

            val inputFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val codedW = inputFormat.getInteger(MediaFormat.KEY_WIDTH)
            val codedH = inputFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val (outW, outH) = computeOutputSize(codedW, codedH, config.resolutionPreset)

            val encoderFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                outW,
                outH,
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateMbps * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.targetFps.roundToInt().coerceIn(12, 240))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            eglSurface = EglVideoSurface(encoderInputSurface, outW, outH)
            eglSurface.makeCurrent()
            shaders = RifeFlowShaders(
                width = outW,
                height = outH,
                halfResFlow = config.halfResFlow,
                profile = config.modelProfile,
            )

            decoder = MediaCodec.createDecoderByType(inputMime).apply {
                configure(inputFormat, eglSurface.decoderSurface, null, 0)
                start()
            }

            if (outputFile.exists()) outputFile.delete()
            outputFile.parentFile?.mkdirs()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (config.rotationDegrees != 0) {
                muxer.setOrientationHint(config.rotationDegrees)
            }

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            var audioTrackIndex = -1
            if (config.preserveAudio && config.hasAudio) {
                audioExtractor = MediaExtractor().apply {
                    setDataSource(context, config.sourceUri, null)
                }
                audioTrackIndex = findTrackIndex(audioExtractor, "audio/")
                if (audioTrackIndex >= 0) {
                    audioExtractor.selectTrack(audioTrackIndex)
                    val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)
                    muxerAudioTrack = muxer.addTrack(audioFormat)
                }
            }

            val trimStartUs = config.trimStartMs * 1000L
            val trimEndUs = config.trimEndMs * 1000L
            videoExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val totalOutFrames = config.estimatedOutputFrames
            val ratio = config.sourceFps / config.targetFps

            var extractorDone = false
            var decoderDone = false
            var decodedCount = 0
            val slotFrameIndices = intArrayOf(-1, -1)
            var nextWriteSlot = 0
            var flowCachedPair = Pair(-1, -1)
            var sceneCutCachedPair = Pair(-1, -1)
            var sceneCutCachedFlag = false
            var sceneCutsSkipped = 0

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIndex = encoder.dequeueOutputBuffer(encoderInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val encodedData = encoder.getOutputBuffer(outIndex)
                                ?: error("Encoder output buffer was null.")
                            if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                encoderInfo.size = 0
                            }
                            if (encoderInfo.size > 0 && muxerStarted) {
                                encodedData.position(encoderInfo.offset)
                                encodedData.limit(encoderInfo.offset + encoderInfo.size)
                                muxer.writeSampleData(muxerVideoTrack, encodedData, encoderInfo)
                            }
                            val isEos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(outIndex, false)
                            if (isEos) break
                        }
                    }
                }
            }

            fun decodeNextFrameIntoSlot(targetSlot: Int): Boolean {
                while (!decoderDone) {
                    if (isCancelled()) throw CancellationException("Render cancelled by user.")

                    if (!extractorDone) {
                        val inIdx = decoder.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                            val samplePts = videoExtractor.sampleTime
                            if (sampleSize < 0 || (trimEndUs > 0 && samplePts > trimEndUs + 200_000L)) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                extractorDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, samplePts, 0)
                                videoExtractor.advance()
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(decoderInfo, 10_000L)
                    if (outIdx >= 0) {
                        val isEos = (decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val beforeTrim = decoderInfo.presentationTimeUs < trimStartUs - 5_000L
                        val doRender = decoderInfo.size > 0 && !beforeTrim
                        if (doRender) {
                            eglSurface.discardPendingFrameFlag()
                        }
                        decoder.releaseOutputBuffer(outIdx, doRender)
                        if (isEos) {
                            decoderDone = true
                        }
                        if (doRender) {
                            if (eglSurface.awaitNewFrame()) {
                                shaders.captureOesToSlot(
                                    eglSurface.decoderTextureId,
                                    eglSurface.texTransformMatrix,
                                    targetSlot,
                                )
                                slotFrameIndices[targetSlot] = decodedCount
                                decodedCount++
                                return true
                            }
                        }
                    }
                }
                return false
            }

            fun findSlotForFrame(frameIdx: Int): Int? {
                if (slotFrameIndices[0] == frameIdx) return 0
                if (slotFrameIndices[1] == frameIdx) return 1
                return null
            }

            // Prime frame 0
            decodeNextFrameIntoSlot(0)
            nextWriteSlot = 1

            for (i in 0 until totalOutFrames) {
                if (isCancelled()) throw CancellationException("Render cancelled by user.")

                val p = i.toDouble() * ratio.toDouble()
                val n = floor(p).toInt()
                val t = (p - n).toFloat().coerceIn(0f, 1f)

                while (decodedCount - 1 < n + 1 && !decoderDone) {
                    val targetSlot = nextWriteSlot
                    if (!decodeNextFrameIntoSlot(targetSlot)) break
                    nextWriteSlot = 1 - targetSlot
                }

                val slotA = findSlotForFrame(n) ?: findSlotForFrame(decodedCount - 1) ?: 0
                val slotB = findSlotForFrame(n + 1)

                if (slotB == null || t <= 0.02f) {
                    shaders.renderBlitSlotToScreen(slotA)
                } else if (t >= 0.98f) {
                    shaders.renderBlitSlotToScreen(slotB)
                } else {
                    val pairKey = Pair(slotFrameIndices[slotA], slotFrameIndices[slotB])
                    val isSceneCut = if (config.sceneCutEnabled) {
                        if (sceneCutCachedPair != pairKey) {
                            val sad = shaders.computeSceneCutSad(slotA, slotB)
                            sceneCutCachedFlag = sad >= config.sceneCutThreshold
                            sceneCutCachedPair = pairKey
                            if (sceneCutCachedFlag) {
                                sceneCutsSkipped++
                            }
                        }
                        sceneCutCachedFlag
                    } else {
                        false
                    }

                    if (isSceneCut) {
                        shaders.renderBlitSlotToScreen(slotA)
                    } else {
                        if (flowCachedPair != pairKey) {
                            shaders.estimateFlow(slotA, slotB)
                            flowCachedPair = pairKey
                        }
                        shaders.renderInterpolatedToScreen(slotA, slotB, t)
                    }
                }

                val ptsUs = ((i.toDouble() * 1_000_000.0) / config.targetFps.toDouble()).toLong()
                eglSurface.setPresentationTimeNs(ptsUs * 1000L)
                eglSurface.swapBuffers()
                drainEncoder(endOfStream = false)

                if (i == 0 || i == totalOutFrames - 1 || i % 4 == 0) {
                    val elapsedMs = (System.currentTimeMillis() - startClockMs).coerceAtLeast(1L)
                    val done = i + 1
                    val fpsSpeed = (done * 1000f) / elapsedMs.toFloat()
                    val remainingFrames = (totalOutFrames - done).coerceAtLeast(0)
                    val etaMs = if (fpsSpeed > 0.05f) ((remainingFrames / fpsSpeed) * 1000f).toLong() else 0L
                    onProgress(
                        RenderProgressUpdate(
                            currentFrame = done,
                            totalFrames = totalOutFrames,
                            processedFps = fpsSpeed,
                            elapsedMs = elapsedMs,
                            etaMs = etaMs,
                            sceneCutsDetected = sceneCutsSkipped,
                        )
                    )
                }
            }

            drainEncoder(endOfStream = true)

            if (muxerStarted && muxerAudioTrack >= 0 && audioExtractor != null) {
                copyAudioSamples(
                    audioExtractor = audioExtractor,
                    muxer = muxer,
                    muxerAudioTrack = muxerAudioTrack,
                    trimStartUs = trimStartUs,
                    trimEndUs = trimEndUs,
                    isCancelled = isCancelled,
                )
            }

            RenderResult(
                outputFile = outputFile,
                outWidth = outW,
                outHeight = outH,
                totalFrames = totalOutFrames,
                sceneCutsSkipped = sceneCutsSkipped,
                renderDurationMs = System.currentTimeMillis() - startClockMs,
            )
                } finally {
                    runCatching { decoder?.stop() }
                    runCatching { decoder?.release() }
                    runCatching { encoder?.stop() }
                    runCatching { encoder?.release() }
                    runCatching { shaders?.release() }
                    runCatching { eglSurface?.release() }
                    runCatching { muxer?.stop() }
                    runCatching { muxer?.release() }
                    runCatching { videoExtractor.release() }
                    runCatching { audioExtractor?.release() }
                }
            }
        } finally {
            runCatching { glDispatcher.close() }
            runCatching { glExecutor.shutdownNow() }
        }
    }

    private fun copyAudioSamples(
        audioExtractor: MediaExtractor,
        muxer: MediaMuxer,
        muxerAudioTrack: Int,
        trimStartUs: Long,
        trimEndUs: Long,
        isCancelled: () -> Boolean,
    ) {
        audioExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val buffer = java.nio.ByteBuffer.allocateDirect(256 * 1024)
        val info = MediaCodec.BufferInfo()
        while (!isCancelled()) {
            val size = audioExtractor.readSampleData(buffer, 0)
            if (size < 0) break
            val pts = audioExtractor.sampleTime
            if (pts > trimEndUs) break
            if (pts >= trimStartUs) {
                info.offset = 0
                info.size = size
                info.presentationTimeUs = (pts - trimStartUs).coerceAtLeast(0L)
                info.flags = audioExtractor.sampleFlags
                muxer.writeSampleData(muxerAudioTrack, buffer, info)
            }
            if (!audioExtractor.advance()) break
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun computeOutputSize(
        codedW: Int,
        codedH: Int,
        preset: ResolutionPreset,
    ): Pair<Int, Int> {
        val maxShort = preset.maxShortSide
        val currentShort = min(codedW, codedH)
        val scale = if (maxShort != null && currentShort > maxShort) {
            maxShort.toFloat() / currentShort.toFloat()
        } else {
            1f
        }
        val w = (((codedW * scale).roundToInt() / 16) * 16).coerceAtLeast(64)
        val h = (((codedH * scale).roundToInt() / 16) * 16).coerceAtLeast(64)
        return w to h
    }
}
