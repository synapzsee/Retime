package com.example.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.example.model.FlowScale
import com.example.model.ModelProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

class RifeFlowShaders(
    private val width: Int,
    private val height: Int,
    private val requestedFlowScale: FlowScale,
    private val profile: ModelProfile,
) {
    private class ShaderProgram(
        val id: Int,
        val posLoc: Int,
        val uvLoc: Int,
        private val uniforms: Map<String, Int>,
    ) {
        fun uniform(name: String): Int = uniforms.getValue(name)
    }

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(
            floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f,
            )
        )
        .apply { position(0) }

    // 16px / 8px tile alignment avoids wasted padding pixels on Mali-G52 bins
    private val fineW: Int = ((width / 2) / 16 * 16).coerceAtLeast(64)
    private val fineH: Int = ((height / 2) / 16 * 16).coerceAtLeast(64)
    private val medW: Int = ((width / 4) / 16 * 16).coerceAtLeast(32)
    private val medH: Int = ((height / 4) / 16 * 16).coerceAtLeast(32)
    private val coarseW: Int = ((width / 8) / 8 * 8).coerceAtLeast(16)
    private val coarseH: Int = ((height / 8) / 8 * 8).coerceAtLeast(16)
    private val diffGridSize = 8
    private val diffByteCount = diffGridSize * diffGridSize * 4

    // FBO / Texture slots (3-frame lookahead ring):
    // 0, 1, 2:   full-res RGBA8 decoded frames
    // 3, 4, 5:   1/2-res R8 luma frames (allocated when requestedFlowScale == FULL)
    // 6, 7, 8:   1/4-res R8 luma frames
    // 9, 10, 11: 1/8-res R8 luma frames
    // 12:        1/8-res raw coarse flow (GL_LINEAR)
    // 13:        1/4-res raw refined flow (GL_LINEAR)
    // 14:        1/2-res raw fine flow (GL_LINEAR, allocated when FULL)
    // 15:        1/8-res median-filtered flow (GL_NEAREST for JBU)
    // 16:        1/4-res median-filtered flow (GL_NEAREST for JBU)
    // 17:        1/2-res median-filtered flow (GL_NEAREST for JBU, allocated when FULL)
    // 18:        8x8 luma diff target (R = avg MAD, G = max block diff)
    private val slotCount = 19
    private val fboIds = IntArray(slotCount)
    private val texIds = IntArray(slotCount)
    private val pboIds = IntArray(2)
    private val vboId: Int

    private var activeFlowScale: FlowScale = requestedFlowScale
    private var activeFlowSlot: Int = medianSlotFor(requestedFlowScale)
    private var activeFlowW: Int = flowWidthFor(requestedFlowScale)
    private var activeFlowH: Int = flowHeightFor(requestedFlowScale)

    private var pboSupported: Boolean = false
    private var pboWriteIdx: Int = 0
    private var pendingPboIdx: Int = -1
    private var pendingPboPair: Pair<Int, Int>? = null

    private val diffReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(diffByteCount)
        .order(ByteOrder.nativeOrder())

    private val oesTo2dProgram: ShaderProgram
    private val lumaDownsampleProgram: ShaderProgram
    private val copy2dProgram: ShaderProgram
    private val diffProgram: ShaderProgram
    private val coarseFlowProgram: ShaderProgram
    private val refineFlowProgram: ShaderProgram
    private val medianFlowProgram: ShaderProgram
    private val warpProgram: ShaderProgram

    init {
        val vbos = IntArray(1)
        GLES30.glGenBuffers(1, vbos, 0)
        vboId = vbos[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 16 * 4, quadVertices, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        GLES30.glGenFramebuffers(slotCount, fboIds, 0)
        GLES30.glGenTextures(slotCount, texIds, 0)

        for (slot in 0..2) {
            setupFboTexture(slot, width, height, singleChannel = false, filterMode = GLES30.GL_LINEAR)
            if (requestedFlowScale == FlowScale.FULL) {
                setupFboTexture(3 + slot, fineW, fineH, singleChannel = true, filterMode = GLES30.GL_LINEAR)
            }
            setupFboTexture(6 + slot, medW, medH, singleChannel = true, filterMode = GLES30.GL_LINEAR)
            setupFboTexture(9 + slot, coarseW, coarseH, singleChannel = true, filterMode = GLES30.GL_LINEAR)
        }

        setupFboTexture(12, coarseW, coarseH, singleChannel = false, filterMode = GLES30.GL_LINEAR)
        setupFboTexture(13, medW, medH, singleChannel = false, filterMode = GLES30.GL_LINEAR)
        setupFboTexture(15, coarseW, coarseH, singleChannel = false, filterMode = GLES30.GL_NEAREST)
        setupFboTexture(16, medW, medH, singleChannel = false, filterMode = GLES30.GL_NEAREST)
        if (requestedFlowScale == FlowScale.FULL) {
            setupFboTexture(14, fineW, fineH, singleChannel = false, filterMode = GLES30.GL_LINEAR)
            setupFboTexture(17, fineW, fineH, singleChannel = false, filterMode = GLES30.GL_NEAREST)
        }
        setupFboTexture(18, diffGridSize, diffGridSize, singleChannel = false, filterMode = GLES30.GL_NEAREST)

        GLES30.glGenBuffers(2, pboIds, 0)
        var pboOk = pboIds[0] != 0 && pboIds[1] != 0
        if (pboOk) {
            for (idx in 0..1) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[idx])
                GLES30.glBufferData(
                    GLES30.GL_PIXEL_PACK_BUFFER,
                    diffByteCount,
                    null,
                    GLES30.GL_STREAM_READ,
                )
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                    pboOk = false
                }
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
        pboSupported = pboOk

        oesTo2dProgram = linkProgram(
            VERTEX_FULLSCREEN_TRANSFORM,
            FRAGMENT_OES_BLIT,
            listOf("uTexMatrix", "uTexture"),
        )
        lumaDownsampleProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_LUMA_DOWNSAMPLE,
            listOf("uTexture"),
        )
        copy2dProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_COPY_2D,
            listOf("uTexture"),
        )
        diffProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_CELL_DIFF,
            listOf("uTexA", "uTexB", "uTapOffset"),
        )
        coarseFlowProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_COARSE_FLOW,
            listOf("uPrevTex", "uNextTex", "uTexelSize", "uRadiusScale"),
        )
        refineFlowProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_REFINE_FLOW,
            listOf("uPrevTex", "uNextTex", "uPrevFlowTex", "uTexelSize", "uStepPx"),
        )
        medianFlowProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_MEDIAN_FLOW,
            listOf("uFlowTex", "uTexelSize"),
        )
        warpProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_BIDIRECTIONAL_WARP,
            listOf(
                "uPrevTex",
                "uNextTex",
                "uFlowTex",
                "uTimestep",
                "uSmoothBias",
                "uInvResolution",
                "uFlowSize",
                "uInvFlowSize",
            ),
        )
    }

    private fun setupFboTexture(
        slot: Int,
        w: Int,
        h: Int,
        singleChannel: Boolean,
        filterMode: Int,
    ) {
        val internalFormat = if (singleChannel) GLES30.GL_R8 else GLES30.GL_RGBA8
        val format = if (singleChannel) GLES30.GL_RED else GLES30.GL_RGBA

        configureTextureAttachment(slot, w, h, internalFormat, format, filterMode)
        if (singleChannel &&
            GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE
        ) {
            configureTextureAttachment(slot, w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, filterMode)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun configureTextureAttachment(
        slot: Int,
        w: Int,
        h: Int,
        internalFormat: Int,
        format: Int,
        filterMode: Int,
    ) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[slot])
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            internalFormat,
            w,
            h,
            0,
            format,
            GLES30.GL_UNSIGNED_BYTE,
            null,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filterMode)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filterMode)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[slot])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            texIds[slot],
            0,
        )
    }

    fun captureOesToSlot(oesTextureId: Int, texMatrix: FloatArray, slotIndex: Int) {
        val slot = slotIndex.coerceIn(0, 2)

        // 1. Capture OES frame into full-res RGBA8 texture
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[slot])
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(oesTo2dProgram.id)
        GLES30.glUniformMatrix4fv(oesTo2dProgram.uniform("uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(oesTo2dProgram.uniform("uTexture"), 0)
        drawQuad(oesTo2dProgram)

        // 2. Downsample to R8 luma pyramid (skip 1/2-res pass unless FULL requested)
        val medSourceTex = if (requestedFlowScale == FlowScale.FULL) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[3 + slot])
            GLES30.glViewport(0, 0, fineW, fineH)
            GLES30.glUseProgram(lumaDownsampleProgram.id)
            bindSlotTexture(lumaDownsampleProgram, "uTexture", 0, texIds[slot])
            drawQuad(lumaDownsampleProgram)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[6 + slot])
            GLES30.glViewport(0, 0, medW, medH)
            GLES30.glUseProgram(copy2dProgram.id)
            bindSlotTexture(copy2dProgram, "uTexture", 0, texIds[3 + slot])
            drawQuad(copy2dProgram)
            texIds[6 + slot]
        } else {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[6 + slot])
            GLES30.glViewport(0, 0, medW, medH)
            GLES30.glUseProgram(lumaDownsampleProgram.id)
            bindSlotTexture(lumaDownsampleProgram, "uTexture", 0, texIds[slot])
            drawQuad(lumaDownsampleProgram)
            texIds[6 + slot]
        }

        // 3. Downsample once to 1/8-res R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[9 + slot])
        GLES30.glViewport(0, 0, coarseW, coarseH)
        GLES30.glUseProgram(copy2dProgram.id)
        bindSlotTexture(copy2dProgram, "uTexture", 0, medSourceTex)
        drawQuad(copy2dProgram)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * Kicks off the 8x8 block difference shader and async PBO DMA readback
     * so GPU work overlaps with MediaExtractor / MediaCodec buffer prep.
     */
    fun scheduleFrameDiff(slotA: Int, slotB: Int, pairKey: Pair<Int, Int>) {
        if (!pboSupported) return
        renderDiffPass(slotA, slotB)
        val writeIdx = pboWriteIdx
        pboWriteIdx = 1 - pboWriteIdx
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[writeIdx])
        GLES30.glReadPixels(
            0,
            0,
            diffGridSize,
            diffGridSize,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            0,
        )
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glFlush()
        pendingPboIdx = writeIdx
        pendingPboPair = pairKey
    }

    fun computeFrameDiff(slotA: Int, slotB: Int, pairKey: Pair<Int, Int>): FrameDiffMetrics {
        if (pboSupported && pendingPboPair == pairKey && pendingPboIdx >= 0) {
            val readIdx = pendingPboIdx
            pendingPboPair = null
            pendingPboIdx = -1
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[readIdx])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                diffByteCount,
                GLES30.GL_MAP_READ_BIT,
            )
            if (mapped is ByteBuffer) {
                val metrics = reduceDiffBuffer(mapped)
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                return metrics
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }

        renderDiffPass(slotA, slotB)
        diffReadBuffer.clear()
        GLES30.glReadPixels(
            0,
            0,
            diffGridSize,
            diffGridSize,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            diffReadBuffer,
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        diffReadBuffer.rewind()
        return reduceDiffBuffer(diffReadBuffer)
    }

    private fun renderDiffPass(slotA: Int, slotB: Int) {
        val safeA = slotA.coerceIn(0, 2)
        val safeB = slotB.coerceIn(0, 2)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[18])
        GLES30.glViewport(0, 0, diffGridSize, diffGridSize)
        GLES30.glUseProgram(diffProgram.id)
        bindSlotTexture(diffProgram, "uTexA", 0, texIds[9 + safeA])
        bindSlotTexture(diffProgram, "uTexB", 1, texIds[9 + safeB])
        // Sub-sample quarter-cell offsets inside each 8x8 tile (1/32 of frame dimension)
        GLES30.glUniform2f(diffProgram.uniform("uTapOffset"), 0.03125f, 0.03125f)
        drawQuad(diffProgram)
    }

    private fun reduceDiffBuffer(buffer: ByteBuffer): FrameDiffMetrics {
        var sumAvg = 0L
        var maxBlock = 0
        val count = diffGridSize * diffGridSize
        buffer.position(0)
        for (i in 0 until count) {
            val avgByte = buffer.get().toInt() and 0xFF
            val maxByte = buffer.get().toInt() and 0xFF
            buffer.get()
            buffer.get()
            sumAvg += avgByte
            maxBlock = max(maxBlock, maxByte)
        }
        return FrameDiffMetrics(
            avgMad = (sumAvg.toFloat() / (count * 255f)).coerceIn(0f, 1f),
            maxBlockDiff = (maxBlock.toFloat() / 255f).coerceIn(0f, 1f),
        )
    }

    fun estimateFlow(prevSlot: Int, nextSlot: Int) {
        val safePrev = prevSlot.coerceIn(0, 2)
        val safeNext = nextSlot.coerceIn(0, 2)
        activeFlowScale = requestedFlowScale
        activeFlowSlot = medianSlotFor(requestedFlowScale)
        activeFlowW = flowWidthFor(requestedFlowScale)
        activeFlowH = flowHeightFor(requestedFlowScale)

        val radiusScale = when (profile) {
            ModelProfile.V4_6_FAST -> 0.85f
            ModelProfile.V4_25_LITE -> 1.15f
            ModelProfile.V4_25_STUDIO -> 1.0f
            ModelProfile.V4_26_SMOOTH -> 1.1f
        }

        // Level 1: 1/8-res coarse motion search on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[12])
        GLES30.glViewport(0, 0, coarseW, coarseH)
        GLES30.glUseProgram(coarseFlowProgram.id)
        bindSlotTexture(coarseFlowProgram, "uPrevTex", 0, texIds[9 + safePrev])
        bindSlotTexture(coarseFlowProgram, "uNextTex", 1, texIds[9 + safeNext])
        GLES30.glUniform2f(
            coarseFlowProgram.uniform("uTexelSize"),
            1f / coarseW.toFloat(),
            1f / coarseH.toFloat(),
        )
        GLES30.glUniform1f(coarseFlowProgram.uniform("uRadiusScale"), radiusScale)
        drawQuad(coarseFlowProgram)

        if (requestedFlowScale == FlowScale.TURBO_QUARTER) {
            medianFlowField(srcSlot = 12, dstSlot = 15, w = coarseW, h = coarseH)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }

        // Level 2: 1/4-res refinement on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[13])
        GLES30.glViewport(0, 0, medW, medH)
        GLES30.glUseProgram(refineFlowProgram.id)
        bindSlotTexture(refineFlowProgram, "uPrevTex", 0, texIds[6 + safePrev])
        bindSlotTexture(refineFlowProgram, "uNextTex", 1, texIds[6 + safeNext])
        bindSlotTexture(refineFlowProgram, "uPrevFlowTex", 2, texIds[12])
        GLES30.glUniform2f(
            refineFlowProgram.uniform("uTexelSize"),
            1f / medW.toFloat(),
            1f / medH.toFloat(),
        )
        GLES30.glUniform1f(refineFlowProgram.uniform("uStepPx"), 1.5f)
        drawQuad(refineFlowProgram)

        if (requestedFlowScale == FlowScale.HALF) {
            medianFlowField(srcSlot = 13, dstSlot = 16, w = medW, h = medH)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }

        // Level 3: 1/2-res fine refinement on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[14])
        GLES30.glViewport(0, 0, fineW, fineH)
        GLES30.glUseProgram(refineFlowProgram.id)
        bindSlotTexture(refineFlowProgram, "uPrevTex", 0, texIds[3 + safePrev])
        bindSlotTexture(refineFlowProgram, "uNextTex", 1, texIds[3 + safeNext])
        bindSlotTexture(refineFlowProgram, "uPrevFlowTex", 2, texIds[13])
        GLES30.glUniform2f(
            refineFlowProgram.uniform("uTexelSize"),
            1f / fineW.toFloat(),
            1f / fineH.toFloat(),
        )
        GLES30.glUniform1f(refineFlowProgram.uniform("uStepPx"), 1.25f)
        drawQuad(refineFlowProgram)

        medianFlowField(srcSlot = 14, dstSlot = 17, w = fineW, h = fineH)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun medianFlowField(srcSlot: Int, dstSlot: Int, w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[dstSlot])
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(medianFlowProgram.id)
        bindSlotTexture(medianFlowProgram, "uFlowTex", 0, texIds[srcSlot])
        GLES30.glUniform2f(
            medianFlowProgram.uniform("uTexelSize"),
            1f / w.toFloat(),
            1f / h.toFloat(),
        )
        drawQuad(medianFlowProgram)
    }

    private fun medianSlotFor(scale: FlowScale): Int = when (scale) {
        FlowScale.FULL -> 17
        FlowScale.HALF -> 16
        FlowScale.TURBO_QUARTER -> 15
    }

    private fun flowWidthFor(scale: FlowScale): Int = when (scale) {
        FlowScale.FULL -> fineW
        FlowScale.HALF -> medW
        FlowScale.TURBO_QUARTER -> coarseW
    }

    private fun flowHeightFor(scale: FlowScale): Int = when (scale) {
        FlowScale.FULL -> fineH
        FlowScale.HALF -> medH
        FlowScale.TURBO_QUARTER -> coarseH
    }

    fun renderBlitSlotToScreen(slot: Int) {
        val safeSlot = slot.coerceIn(0, 2)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(copy2dProgram.id)
        bindSlotTexture(copy2dProgram, "uTexture", 0, texIds[safeSlot])
        drawQuad(copy2dProgram)
    }

    fun renderInterpolatedToScreen(prevSlot: Int, nextSlot: Int, timestep: Float) {
        val safePrev = prevSlot.coerceIn(0, 2)
        val safeNext = nextSlot.coerceIn(0, 2)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(warpProgram.id)

        bindSlotTexture(warpProgram, "uPrevTex", 0, texIds[safePrev])
        bindSlotTexture(warpProgram, "uNextTex", 1, texIds[safeNext])
        bindSlotTexture(warpProgram, "uFlowTex", 2, texIds[activeFlowSlot])

        GLES30.glUniform1f(warpProgram.uniform("uTimestep"), timestep.coerceIn(0f, 1f))
        GLES30.glUniform1f(warpProgram.uniform("uSmoothBias"), profile.temporalBlendBias)
        GLES30.glUniform2f(
            warpProgram.uniform("uInvResolution"),
            1f / width.toFloat(),
            1f / height.toFloat(),
        )
        GLES30.glUniform2f(
            warpProgram.uniform("uFlowSize"),
            activeFlowW.toFloat(),
            activeFlowH.toFloat(),
        )
        GLES30.glUniform2f(
            warpProgram.uniform("uInvFlowSize"),
            1f / activeFlowW.toFloat(),
            1f / activeFlowH.toFloat(),
        )

        drawQuad(warpProgram)
    }

    private fun bindSlotTexture(program: ShaderProgram, uniformName: String, unit: Int, textureId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(program.uniform(uniformName), unit)
    }

    private fun drawQuad(program: ShaderProgram) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glEnableVertexAttribArray(program.posLoc)
        GLES30.glVertexAttribPointer(program.posLoc, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(program.uvLoc)
        GLES30.glVertexAttribPointer(program.uvLoc, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(program.posLoc)
        GLES30.glDisableVertexAttribArray(program.uvLoc)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    fun release() {
        GLES30.glDeleteProgram(oesTo2dProgram.id)
        GLES30.glDeleteProgram(lumaDownsampleProgram.id)
        GLES30.glDeleteProgram(copy2dProgram.id)
        GLES30.glDeleteProgram(diffProgram.id)
        GLES30.glDeleteProgram(coarseFlowProgram.id)
        GLES30.glDeleteProgram(refineFlowProgram.id)
        GLES30.glDeleteProgram(medianFlowProgram.id)
        GLES30.glDeleteProgram(warpProgram.id)
        GLES30.glDeleteTextures(slotCount, texIds, 0)
        GLES30.glDeleteFramebuffers(slotCount, fboIds, 0)
        GLES30.glDeleteBuffers(2, pboIds, 0)
        GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
    }

    private fun linkProgram(
        vertexSrc: String,
        fragmentSrc: String,
        uniformNames: List<String>,
    ): ShaderProgram {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = createProgramSafe(vs, fs)
        val posLoc = GLES30.glGetAttribLocation(program, "aPosition")
        val uvLoc = GLES30.glGetAttribLocation(program, "aTexCoord")
        val uniformMap = buildMap {
            for (name in uniformNames) {
                put(name, GLES30.glGetUniformLocation(program, name))
            }
        }
        return ShaderProgram(program, posLoc, uvLoc, uniformMap)
    }

    private fun createProgramSafe(vs: Int, fs: Int): Int {
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            error("Shader link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val VERTEX_FULLSCREEN = """#version 300 es
in vec2 aPosition;
in vec2 aTexCoord;
out highp vec2 vUv;
void main() {
    vUv = aTexCoord;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        private const val VERTEX_FULLSCREEN_TRANSFORM = """#version 300 es
uniform mat4 uTexMatrix;
in vec2 aPosition;
in vec2 aTexCoord;
out highp vec2 vUv;
void main() {
    vec4 transformed = uTexMatrix * vec4(aTexCoord, 0.0, 1.0);
    vUv = transformed.xy;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        private const val FRAGMENT_OES_BLIT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTexture;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vUv);
}
"""

        private const val FRAGMENT_LUMA_DOWNSAMPLE = """#version 300 es
precision mediump float;
uniform sampler2D uTexture;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 c = texture(uTexture, vUv).rgb;
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    fragColor = vec4(y, y, y, 1.0);
}
"""

        private const val FRAGMENT_COPY_2D = """#version 300 es
precision mediump float;
uniform sampler2D uTexture;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vUv);
}
"""

        // Computes per-cell mean difference (R) and local peak difference (G) across 4 sub-taps
        private const val FRAGMENT_CELL_DIFF = """#version 300 es
precision mediump float;
uniform sampler2D uTexA;
uniform sampler2D uTexB;
uniform highp vec2 uTapOffset;
in highp vec2 vUv;
out vec4 fragColor;

float tapDiff(highp vec2 offset) {
    highp vec2 uv = clamp(vUv + offset, 0.0, 1.0);
    return abs(texture(uTexA, uv).r - texture(uTexB, uv).r);
}

void main() {
    float d0 = tapDiff(vec2(-uTapOffset.x, -uTapOffset.y));
    float d1 = tapDiff(vec2( uTapOffset.x, -uTapOffset.y));
    float d2 = tapDiff(vec2(-uTapOffset.x,  uTapOffset.y));
    float d3 = tapDiff(vec2( uTapOffset.x,  uTapOffset.y));
    float avgDiff = (d0 + d1 + d2 + d3) * 0.25;
    float maxDiff = max(max(d0, d1), max(d2, d3));
    fragColor = vec4(avgDiff, maxDiff, avgDiff, 1.0);
}
"""

        // Level 1 (1/8 resolution): 2-step coarse diamond search on R8 luma
        private const val FRAGMENT_COARSE_FLOW = """#version 300 es
precision mediump float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform highp vec2 uTexelSize;
uniform float uRadiusScale;
in highp vec2 vUv;
out vec4 fragColor;

float crossPatchCost(highp vec2 baseUv, highp vec2 disp) {
    highp vec2 s = uTexelSize * 1.5;
    float err = abs(texture(uPrevTex, baseUv).r - texture(uNextTex, clamp(baseUv + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    return err * 0.2;
}

void main() {
    highp vec2 bestFlow = vec2(0.0);
    float bestCost = crossPatchCost(vUv, vec2(0.0));
    float zeroCost = bestCost;

    for (int stage = 0; stage < 2; stage++) {
        float stridePx = (stage == 0) ? (3.5 * uRadiusScale) : (1.5 * uRadiusScale);
        highp vec2 stepDelta = uTexelSize * stridePx;
        highp vec2 center = bestFlow;
        for (int i = 0; i < 8; i++) {
            vec2 dir;
            if (i == 0) dir = vec2(1.0, 0.0);
            else if (i == 1) dir = vec2(-1.0, 0.0);
            else if (i == 2) dir = vec2(0.0, 1.0);
            else if (i == 3) dir = vec2(0.0, -1.0);
            else if (i == 4) dir = vec2(0.707, 0.707);
            else if (i == 5) dir = vec2(-0.707, 0.707);
            else if (i == 6) dir = vec2(0.707, -0.707);
            else dir = vec2(-0.707, -0.707);

            highp vec2 cand = center + dir * stepDelta;
            float cost = crossPatchCost(vUv, cand);
            if (cost + 0.002 < bestCost) {
                bestCost = cost;
                bestFlow = cand;
            }
        }
    }

    highp float maxRange = 0.08;
    highp vec2 encoded = clamp(bestFlow / maxRange, -1.0, 1.0) * 0.5 + 0.5;
    float improvement = clamp((zeroCost - bestCost) * 6.0, 0.0, 1.0);
    float confidence = clamp(1.0 - bestCost * 2.5, 0.15, 1.0) * max(0.35, improvement);
    fragColor = vec4(encoded.x, encoded.y, confidence, 1.0);
}
"""

        // Level 2 (1/4 res) and Level 3 (1/2 res): local refinement on R8 luma
        private const val FRAGMENT_REFINE_FLOW = """#version 300 es
precision mediump float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform sampler2D uPrevFlowTex;
uniform highp vec2 uTexelSize;
uniform float uStepPx;
in highp vec2 vUv;
out vec4 fragColor;

float crossPatchCost(highp vec2 baseUv, highp vec2 disp) {
    highp vec2 s = uTexelSize * 1.25;
    float err = abs(texture(uPrevTex, baseUv).r - texture(uNextTex, clamp(baseUv + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    return err * 0.2;
}

void main() {
    vec4 prior = texture(uPrevFlowTex, vUv);
    highp vec2 bestFlow = (prior.xy - 0.5) * 0.16;
    float bestCost = crossPatchCost(vUv, bestFlow);
    float zeroCost = crossPatchCost(vUv, vec2(0.0));

    highp vec2 stepDelta = uTexelSize * uStepPx;
    highp vec2 center = bestFlow;
    for (int i = 0; i < 4; i++) {
        vec2 dir;
        if (i == 0) dir = vec2(1.0, 0.0);
        else if (i == 1) dir = vec2(-1.0, 0.0);
        else if (i == 2) dir = vec2(0.0, 1.0);
        else dir = vec2(0.0, -1.0);

        highp vec2 cand = center + dir * stepDelta;
        float cost = crossPatchCost(vUv, cand);
        if (cost + 0.0015 < bestCost) {
            bestCost = cost;
            bestFlow = cand;
        }
    }

    highp float maxRange = 0.08;
    highp vec2 encoded = clamp(bestFlow / maxRange, -1.0, 1.0) * 0.5 + 0.5;
    float improvement = clamp((zeroCost - bestCost) * 6.0, 0.0, 1.0);
    float confidence = clamp(1.0 - bestCost * 2.5, 0.15, 1.0) * max(0.35, improvement);
    fragColor = vec4(encoded.x, encoded.y, max(confidence, prior.z * 0.8), 1.0);
}
"""

        // 5-tap cross median filter removes isolated flow outliers while preserving crisp edges
        private const val FRAGMENT_MEDIAN_FLOW = """#version 300 es
precision mediump float;
uniform sampler2D uFlowTex;
uniform highp vec2 uTexelSize;
in highp vec2 vUv;
out vec4 fragColor;

float median5(float a, float b, float c, float d, float e) {
    float t;
    t = min(a, b); b = max(a, b); a = t;
    t = min(c, d); d = max(c, d); c = t;
    if (a < c) { t = b; b = d; d = t; a = c; }
    t = min(a, e); e = max(a, e); a = t;
    t = min(e, b); b = max(e, b); e = t;
    if (e < c) { return min(d, c); } else { return min(e, b); }
}

void main() {
    vec3 f0 = texture(uFlowTex, clamp(vUv, 0.0, 1.0)).xyz;
    vec3 f1 = texture(uFlowTex, clamp(vUv + vec2(uTexelSize.x, 0.0), 0.0, 1.0)).xyz;
    vec3 f2 = texture(uFlowTex, clamp(vUv - vec2(uTexelSize.x, 0.0), 0.0, 1.0)).xyz;
    vec3 f3 = texture(uFlowTex, clamp(vUv + vec2(0.0, uTexelSize.y), 0.0, 1.0)).xyz;
    vec3 f4 = texture(uFlowTex, clamp(vUv - vec2(0.0, uTexelSize.y), 0.0, 1.0)).xyz;

    float mx = median5(f0.x, f1.x, f2.x, f3.x, f4.x);
    float my = median5(f0.y, f1.y, f2.y, f3.y, f4.y);
    float mz = median5(f0.z, f1.z, f2.z, f3.z, f4.z);
    fragColor = vec4(mx, my, mz, 1.0);
}
"""

        // Full-res warp: Joint Bilateral Upsampling (JBU), static-line edge lock,
        // bidirectional disocclusion gate, and highp (FP32) UV arithmetic.
        private const val FRAGMENT_BIDIRECTIONAL_WARP = """#version 300 es
precision mediump float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform sampler2D uFlowTex;
uniform highp float uTimestep;
uniform float uSmoothBias;
uniform highp vec2 uInvResolution;
uniform highp vec2 uFlowSize;
uniform highp vec2 uInvFlowSize;
in highp vec2 vUv;
out vec4 fragColor;

highp vec2 sampleJbuFlow(vec3 centerPrev, vec3 centerNext) {
    highp vec2 gridPos = vUv * uFlowSize - 0.5;
    highp vec2 baseIdx = floor(gridPos);
    highp vec2 frac = clamp(gridPos - baseIdx, 0.0, 1.0);

    highp vec2 uv00 = clamp((baseIdx + vec2(0.5, 0.5)) * uInvFlowSize, 0.0, 1.0);
    highp vec2 uv10 = clamp((baseIdx + vec2(1.5, 0.5)) * uInvFlowSize, 0.0, 1.0);
    highp vec2 uv01 = clamp((baseIdx + vec2(0.5, 1.5)) * uInvFlowSize, 0.0, 1.0);
    highp vec2 uv11 = clamp((baseIdx + vec2(1.5, 1.5)) * uInvFlowSize, 0.0, 1.0);

    vec3 p00 = texture(uPrevTex, uv00).rgb;
    vec3 p10 = texture(uPrevTex, uv10).rgb;
    vec3 p01 = texture(uPrevTex, uv01).rgb;
    vec3 p11 = texture(uPrevTex, uv11).rgb;

    vec3 n00 = texture(uNextTex, uv00).rgb;
    vec3 n10 = texture(uNextTex, uv10).rgb;
    vec3 n01 = texture(uNextTex, uv01).rgb;
    vec3 n11 = texture(uNextTex, uv11).rgb;

    vec3 d00p = centerPrev - p00; vec3 d00n = centerNext - n00;
    vec3 d10p = centerPrev - p10; vec3 d10n = centerNext - n10;
    vec3 d01p = centerPrev - p01; vec3 d01n = centerNext - n01;
    vec3 d11p = centerPrev - p11; vec3 d11n = centerNext - n11;

    float w00 = (1.0 - frac.x) * (1.0 - frac.y) * exp(-min(dot(d00p, d00p), dot(d00n, d00n)) * 28.0);
    float w10 = frac.x * (1.0 - frac.y) * exp(-min(dot(d10p, d10p), dot(d10n, d10n)) * 28.0);
    float w01 = (1.0 - frac.x) * frac.y * exp(-min(dot(d01p, d01p), dot(d01n, d01n)) * 28.0);
    float w11 = frac.x * frac.y * exp(-min(dot(d11p, d11p), dot(d11n, d11n)) * 28.0);

    highp vec2 f00 = (texture(uFlowTex, uv00).xy - 0.5) * 0.16;
    highp vec2 f10 = (texture(uFlowTex, uv10).xy - 0.5) * 0.16;
    highp vec2 f01 = (texture(uFlowTex, uv01).xy - 0.5) * 0.16;
    highp vec2 f11 = (texture(uFlowTex, uv11).xy - 0.5) * 0.16;

    highp float wSum = max(w00 + w10 + w01 + w11, 1e-4);
    return (f00 * w00 + f10 * w10 + f01 * w01 + f11 * w11) / wSum;
}

void main() {
    vec3 cPrevRaw = texture(uPrevTex, vUv).rgb;
    vec3 cNextRaw = texture(uNextTex, vUv).rgb;

    // 3x3 cross spatial gradient + temporal difference to lock stationary ink edges
    vec3 cLeft = texture(uPrevTex, clamp(vUv - vec2(uInvResolution.x, 0.0), 0.0, 1.0)).rgb;
    vec3 cRight = texture(uPrevTex, clamp(vUv + vec2(uInvResolution.x, 0.0), 0.0, 1.0)).rgb;
    vec3 cDown = texture(uPrevTex, clamp(vUv - vec2(0.0, uInvResolution.y), 0.0, 1.0)).rgb;
    vec3 cUp = texture(uPrevTex, clamp(vUv + vec2(0.0, uInvResolution.y), 0.0, 1.0)).rgb;
    float edgeGrad = max(length(cLeft - cRight), length(cDown - cUp));
    float dStatic = length(cPrevRaw - cNextRaw);
    float staticEdgeLock = smoothstep(0.10, 0.28, edgeGrad) * (1.0 - smoothstep(0.03, 0.11, dStatic));

    highp vec2 flow = sampleJbuFlow(cPrevRaw, cNextRaw);
    flow *= (1.0 - staticEdgeLock * 0.92);

    highp vec2 uvFwd = clamp(vUv - flow * uTimestep, 0.0, 1.0);
    highp vec2 uvBwd = clamp(vUv + flow * (1.0 - uTimestep), 0.0, 1.0);

    vec3 cPrev = texture(uPrevTex, uvFwd).rgb;
    vec3 cNext = texture(uNextTex, uvBwd).rgb;

    // Bidirectional flow consistency & photometric mismatch gate for disocclusion seams
    highp vec2 flowAtFwd = (texture(uFlowTex, uvFwd).xy - 0.5) * 0.16;
    highp vec2 flowAtBwd = (texture(uFlowTex, uvBwd).xy - 0.5) * 0.16;
    highp float fbDiff = length(flowAtFwd - flowAtBwd);
    float occFactor = smoothstep(0.008, 0.032, float(fbDiff));

    float mismatch = length(cPrev - cNext);
    float fallback = max(smoothstep(0.18, 0.55, mismatch), occFactor * 0.85);

    vec3 warped = mix(cPrev, cNext, float(uTimestep));
    vec3 linearFallback = mix(cPrevRaw, cNextRaw, float(uTimestep));
    float blendRatio = clamp(fallback * (0.45 + uSmoothBias), 0.0, 0.85);

    fragColor = vec4(mix(warped, linearFallback, blendRatio), 1.0);
}
"""
    }
}
