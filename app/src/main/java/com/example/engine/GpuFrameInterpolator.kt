package com.example.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Process
import com.example.model.FlowScale
import com.example.model.InterpolationConfig
import com.example.model.ResolutionPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

data class RenderResult(
    val outputFile: File,
    val outWidth: Int,
    val outHeight: Int,
    val totalFrames: Int,
    val sceneCutsSkipped: Int,
    val staticFramesSkipped: Int,
    val effectiveFlowScale: FlowScale,
    val renderDurationMs: Long,
)

data class RenderProgressUpdate(
    val currentFrame: Int,
    val totalFrames: Int,
    val processedFps: Float,
    val elapsedMs: Long,
    val etaMs: Long,
    val sceneCutsDetected: Int,
    val staticFramesSkipped: Int,
    val activeFlowScale: FlowScale,
)

private data class DecodedFrameSlot(
    val slotIndex: Int,
    val frameIndex: Int,
    val relPtsUs: Long,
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
                var adpfBoost: AdpfBoostSessionHelper? = null

                try {
                    adpfBoost = AdpfBoostSessionHelper(
                        context = context,
                        threadIds = intArrayOf(Process.myTid()),
                        targetWorkDurationNanos = AdpfBoostSessionHelper.targetDurationForFps(config.targetFps),
                    ).apply {
                        notifyWorkloadIncrease("retime_gpu_export")
                    }

                    videoExtractor.setDataSource(context, config.sourceUri, null)
                    val videoTrackIndex = findTrackIndex(videoExtractor, "video/")
                    require(videoTrackIndex >= 0) { "Source file has no video track." }
                    videoExtractor.selectTrack(videoTrackIndex)

                    val baseInputFormat = videoExtractor.getTrackFormat(videoTrackIndex)
                    val inputMime = baseInputFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
                    val codedW = baseInputFormat.getInteger(MediaFormat.KEY_WIDTH)
                    val codedH = baseInputFormat.getInteger(MediaFormat.KEY_HEIGHT)
                    val (outW, outH) = computeOutputSize(codedW, codedH, config.resolutionPreset)

                    encoder = configureEncoderWithTurboFallback(outW, outH, config)
                    val encoderInputSurface = encoder.createInputSurface()
                    encoder.start()

                    eglSurface = EglVideoSurface(encoderInputSurface, outW, outH)
                    eglSurface.makeCurrent()
                    shaders = RifeFlowShaders(
                        width = outW,
                        height = outH,
                        requestedFlowScale = config.flowScale,
                        profile = config.modelProfile,
                    )

                    decoder = configureDecoderWithTurboFallback(
                        inputMime = inputMime,
                        surface = eglSurface.decoderSurface,
                        formatSupplier = { videoExtractor.getTrackFormat(videoTrackIndex) },
                    )
                    decoder.start()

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
                    val window = ArrayList<DecodedFrameSlot>(3)
                    val diffCache = HashMap<Pair<Int, Int>, FrameDiffMetrics>()

                    var firstSrcPtsUs: Long? = null
                    var extractorDone = false
                    var decoderDone = false
                    var decodedCount = 0
                    var flowCachedPair = Pair(-1, -1)
                    var sceneCutsSkipped = 0
                    var staticFramesSkipped = 0
                    var lastRecordedStaticPair = Pair(-1, -1)
                    var lastRecordedCutPair = Pair(-1, -1)
                    var lastCollapsedFrameIdx = -1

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

                    fun freeSlotIndex(): Int {
                        for (candidate in 0..2) {
                            if (window.none { it.slotIndex == candidate }) return candidate
                        }
                        return 0
                    }

                    fun decodeNextFrameIntoWindow(): Boolean {
                        if (window.size >= 3) return false
                        val targetSlot = freeSlotIndex()
                        while (!decoderDone) {
                            if (isCancelled()) throw CancellationException("Render cancelled by user.")

                            var fedCount = 0
                            while (!extractorDone && fedCount < 4) {
                                val inIdx = decoder.dequeueInputBuffer(0L)
                                if (inIdx < 0) break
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
                                fedCount++
                            }

                            val outIdx = decoder.dequeueOutputBuffer(decoderInfo, 2_000L)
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
                                        val rawPtsUs = decoderInfo.presentationTimeUs
                                        if (firstSrcPtsUs == null) {
                                            firstSrcPtsUs = rawPtsUs
                                        }
                                        val relPts = (rawPtsUs - (firstSrcPtsUs ?: rawPtsUs)).coerceAtLeast(0L)
                                        val safePts = if (window.isNotEmpty()) {
                                            maxOf(relPts, window.last().relPtsUs + 1L)
                                        } else {
                                            relPts
                                        }
                                        val prevEntry = window.lastOrNull()
                                        val newEntry = DecodedFrameSlot(
                                            slotIndex = targetSlot,
                                            frameIndex = decodedCount,
                                            relPtsUs = safePts,
                                        )
                                        decodedCount++
                                        window.add(newEntry)

                                        if (prevEntry != null) {
                                            val pairKey = Pair(prevEntry.frameIndex, newEntry.frameIndex)
                                            shaders.scheduleFrameDiff(prevEntry.slotIndex, newEntry.slotIndex, pairKey)
                                        }
                                        return true
                                    }
                                }
                            }
                        }
                        return false
                    }

                    fun fillWindowToThree() {
                        while (window.size < 3 && !decoderDone) {
                            if (!decodeNextFrameIntoWindow()) break
                        }
                    }

                    fun diffFor(a: DecodedFrameSlot, b: DecodedFrameSlot): FrameDiffMetrics {
                        val key = Pair(a.frameIndex, b.frameIndex)
                        return diffCache.getOrPut(key) {
                            if (diffCache.size > 16) diffCache.clear()
                            shaders.computeFrameDiff(a.slotIndex, b.slotIndex, key)
                        }
                    }

                    fillWindowToThree()

                    for (i in 0 until totalOutFrames) {
                        if (isCancelled()) throw CancellationException("Render cancelled by user.")
                        val frameStartNs = System.nanoTime()

                        val targetOutUs = ((i.toDouble() * 1_000_000.0) / config.targetFps.toDouble()).toLong()

                        while (window.size >= 2 && targetOutUs > window[1].relPtsUs) {
                            if (window.size == 2 && decoderDone) break
                            window.removeAt(0)
                            fillWindowToThree()
                        }

                        var collapseGuards = 0
                        while (collapseGuards < 2 && window.size == 3) {
                            val f0 = window[0]
                            val f1 = window[1]
                            val f2 = window[2]
                            val d01 = diffFor(f0, f1)
                            val d12 = diffFor(f1, f2)
                            val decision = FrameLookaheadLogic.classifyWindow(
                                diff01 = d01,
                                diff12 = d12,
                                staticSkipEnabled = config.staticSkipEnabled,
                                staticSkipThreshold = config.staticSkipThreshold,
                                sceneCutEnabled = config.sceneCutEnabled,
                                sceneCutThreshold = config.sceneCutThreshold,
                            )
                            if (decision == LookaheadDecision.COLLAPSE_MIDDLE_DUPLICATE) {
                                if (lastCollapsedFrameIdx != f1.frameIndex) {
                                    staticFramesSkipped++
                                    lastCollapsedFrameIdx = f1.frameIndex
                                }
                                window.removeAt(1)
                                fillWindowToThree()
                                collapseGuards++
                            } else {
                                break
                            }
                        }

                        if (window.isEmpty()) {
                            break
                        } else if (window.size == 1) {
                            shaders.renderBlitSlotToScreen(window[0].slotIndex)
                        } else {
                            val f0 = window[0]
                            val f1 = window[1]
                            val pairKey = Pair(f0.frameIndex, f1.frameIndex)
                            val d01 = diffFor(f0, f1)
                            val d12 = window.getOrNull(2)?.let { f2 -> diffFor(f1, f2) }
                            val decision = FrameLookaheadLogic.classifyWindow(
                                diff01 = d01,
                                diff12 = d12,
                                staticSkipEnabled = config.staticSkipEnabled,
                                staticSkipThreshold = config.staticSkipThreshold,
                                sceneCutEnabled = config.sceneCutEnabled,
                                sceneCutThreshold = config.sceneCutThreshold,
                            )

                            val t = FrameLookaheadLogic.computePtsTimestep(
                                targetOutUs = targetOutUs,
                                ptsCurrUs = f0.relPtsUs,
                                ptsNextUs = f1.relPtsUs,
                            )

                            when (decision) {
                                LookaheadDecision.STATIC_HOLD -> {
                                    if (lastRecordedStaticPair != pairKey) {
                                        staticFramesSkipped++
                                        lastRecordedStaticPair = pairKey
                                    }
                                    shaders.renderBlitSlotToScreen(f0.slotIndex)
                                }
                                LookaheadDecision.SCENE_CUT -> {
                                    if (lastRecordedCutPair != pairKey) {
                                        sceneCutsSkipped++
                                        lastRecordedCutPair = pairKey
                                    }
                                    shaders.renderBlitSlotToScreen(f0.slotIndex)
                                }
                                LookaheadDecision.COLLAPSE_MIDDLE_DUPLICATE,
                                LookaheadDecision.INTERPOLATE -> {
                                    if (t <= 0.02f) {
                                        shaders.renderBlitSlotToScreen(f0.slotIndex)
                                    } else if (t >= 0.98f) {
                                        shaders.renderBlitSlotToScreen(f1.slotIndex)
                                    } else {
                                        if (flowCachedPair != pairKey) {
                                            shaders.estimateFlow(f0.slotIndex, f1.slotIndex)
                                            flowCachedPair = pairKey
                                        }
                                        shaders.renderInterpolatedToScreen(f0.slotIndex, f1.slotIndex, t)
                                    }
                                }
                            }
                        }

                        eglSurface.setPresentationTimeNs(targetOutUs * 1000L)
                        eglSurface.swapBuffers()
                        drainEncoder(endOfStream = false)
                        adpfBoost?.reportWorkDuration(System.nanoTime() - frameStartNs)

                        if (i == 0 || i == totalOutFrames - 1 || i % 8 == 0) {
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
                                    staticFramesSkipped = staticFramesSkipped,
                                    activeFlowScale = config.flowScale,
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
                        staticFramesSkipped = staticFramesSkipped,
                        effectiveFlowScale = config.flowScale,
                        renderDurationMs = System.currentTimeMillis() - startClockMs,
                    )
                } finally {
                    runCatching { adpfBoost?.close() }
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

    private fun configureEncoderWithTurboFallback(
        outW: Int,
        outH: Int,
        config: InterpolationConfig,
    ): MediaCodec {
        val attempts = listOf(
            480 to true,
            240 to true,
            0 to true,
            0 to false,
            -1 to false,
        )
        var lastError: Throwable? = null
        for ((operatingRate, applyLowLatencyFlags) in attempts) {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(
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
                if (operatingRate >= 0) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                if (operatingRate > 0) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
                }
                if (applyLowLatencyFlags && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (t: Throwable) {
                lastError = t
                runCatching { codec.release() }
            }
        }
        throw lastError ?: IllegalStateException("Unable to configure video encoder.")
    }

    private fun configureDecoderWithTurboFallback(
        inputMime: String,
        surface: android.view.Surface,
        formatSupplier: () -> MediaFormat,
    ): MediaCodec {
        val attempts = listOf(
            480 to true,
            240 to true,
            0 to true,
            0 to false,
            -1 to false,
        )
        var lastError: Throwable? = null
        for ((operatingRate, applyLowLatencyFlags) in attempts) {
            val codec = MediaCodec.createDecoderByType(inputMime)
            val format = formatSupplier().apply {
                if (operatingRate >= 0) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                if (operatingRate > 0) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
                }
                if (applyLowLatencyFlags) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
            }
            try {
                codec.configure(format, surface, null, 0)
                return codec
            } catch (t: Throwable) {
                lastError = t
                runCatching { codec.release() }
            }
        }
        throw lastError ?: IllegalStateException("Unable to configure video decoder.")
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
