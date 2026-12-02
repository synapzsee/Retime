package com.example.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.example.model.FlowScale
import com.example.model.ModelProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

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
    private val sadSize = 8
    private val sadByteCount = sadSize * sadSize * 4

    // FBO / Texture slots:
    // 0, 1: full-res RGBA8 frame A / B
    // 2, 3: 1/2-res R8 luma frame A / B (allocated when requestedFlowScale == FULL)
    // 4, 5: 1/4-res R8 luma frame A / B
    // 6, 7: 1/8-res R8 luma frame A / B
    // 8: 1/8-res raw coarse flow
    // 9: 1/4-res raw refined flow
    // 10: 1/2-res raw fine flow (allocated when requestedFlowScale == FULL)
    // 11: 1/8-res smoothed flow
    // 12: 1/4-res smoothed flow
    // 13: 1/2-res smoothed flow (allocated when requestedFlowScale == FULL)
    // 14: 8x8 luma MAD diff target (RGBA8 for spec-guaranteed glReadPixels)
    private val slotCount = 15
    private val fboIds = IntArray(slotCount)
    private val texIds = IntArray(slotCount)
    private val pboIds = IntArray(2)
    private val vboId: Int

    private var activeFlowScale: FlowScale = requestedFlowScale
    private var activeFlowSlot: Int = smoothSlotFor(requestedFlowScale)
    private var pboSupported: Boolean = false
    private var pboWriteIdx: Int = 0
    private var pendingPboIdx: Int = -1
    private var pendingPboPair: Pair<Int, Int>? = null

    private val sadReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(sadByteCount)
        .order(ByteOrder.nativeOrder())

    private val oesTo2dProgram: ShaderProgram
    private val lumaDownsampleProgram: ShaderProgram
    private val copy2dProgram: ShaderProgram
    private val sadProgram: ShaderProgram
    private val coarseFlowProgram: ShaderProgram
    private val refineFlowProgram: ShaderProgram
    private val smoothFlowProgram: ShaderProgram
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

        setupFboTexture(0, width, height, singleChannel = false)
        setupFboTexture(1, width, height, singleChannel = false)
        if (requestedFlowScale == FlowScale.FULL) {
            setupFboTexture(2, fineW, fineH, singleChannel = true)
            setupFboTexture(3, fineW, fineH, singleChannel = true)
        }
        setupFboTexture(4, medW, medH, singleChannel = true)
        setupFboTexture(5, medW, medH, singleChannel = true)
        setupFboTexture(6, coarseW, coarseH, singleChannel = true)
        setupFboTexture(7, coarseW, coarseH, singleChannel = true)

        setupFboTexture(8, coarseW, coarseH, singleChannel = false)
        setupFboTexture(9, medW, medH, singleChannel = false)
        setupFboTexture(11, coarseW, coarseH, singleChannel = false)
        setupFboTexture(12, medW, medH, singleChannel = false)
        if (requestedFlowScale == FlowScale.FULL) {
            setupFboTexture(10, fineW, fineH, singleChannel = false)
            setupFboTexture(13, fineW, fineH, singleChannel = false)
        }
        setupFboTexture(14, sadSize, sadSize, singleChannel = false)

        GLES30.glGenBuffers(2, pboIds, 0)
        var pboOk = pboIds[0] != 0 && pboIds[1] != 0
        if (pboOk) {
            for (idx in 0..1) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[idx])
                GLES30.glBufferData(
                    GLES30.GL_PIXEL_PACK_BUFFER,
                    sadByteCount,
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
        sadProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_SAD_DIFF,
            listOf("uTexA", "uTexB"),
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
        smoothFlowProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_SMOOTH_FLOW,
            listOf("uFlowTex", "uTexelSize"),
        )
        warpProgram = linkProgram(
            VERTEX_FULLSCREEN,
            FRAGMENT_BIDIRECTIONAL_WARP,
            listOf("uPrevTex", "uNextTex", "uFlowTex", "uTimestep", "uSmoothBias"),
        )
    }

    private fun setupFboTexture(slot: Int, w: Int, h: Int, singleChannel: Boolean) {
        val internalFormat = if (singleChannel) GLES30.GL_R8 else GLES30.GL_RGBA8
        val format = if (singleChannel) GLES30.GL_RED else GLES30.GL_RGBA

        configureTextureAttachment(slot, w, h, internalFormat, format)
        if (singleChannel &&
            GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE
        ) {
            configureTextureAttachment(slot, w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun configureTextureAttachment(
        slot: Int,
        w: Int,
        h: Int,
        internalFormat: Int,
        format: Int,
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
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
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
        val slot = slotIndex.coerceIn(0, 1)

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
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[2 + slot])
            GLES30.glViewport(0, 0, fineW, fineH)
            GLES30.glUseProgram(lumaDownsampleProgram.id)
            bindSlotTexture(lumaDownsampleProgram, "uTexture", 0, texIds[slot])
            drawQuad(lumaDownsampleProgram)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[4 + slot])
            GLES30.glViewport(0, 0, medW, medH)
            GLES30.glUseProgram(copy2dProgram.id)
            bindSlotTexture(copy2dProgram, "uTexture", 0, texIds[2 + slot])
            drawQuad(copy2dProgram)
            texIds[4 + slot]
        } else {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[4 + slot])
            GLES30.glViewport(0, 0, medW, medH)
            GLES30.glUseProgram(lumaDownsampleProgram.id)
            bindSlotTexture(lumaDownsampleProgram, "uTexture", 0, texIds[slot])
            drawQuad(lumaDownsampleProgram)
            texIds[4 + slot]
        }

        // 3. Downsample once to 1/8-res R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[6 + slot])
        GLES30.glViewport(0, 0, coarseW, coarseH)
        GLES30.glUseProgram(copy2dProgram.id)
        bindSlotTexture(copy2dProgram, "uTexture", 0, medSourceTex)
        drawQuad(copy2dProgram)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * Kicks off the 8x8 luma difference shader and async PBO DMA readback
     * so GPU work overlaps with CPU MediaExtractor / MediaCodec buffer prep.
     */
    fun scheduleFrameMad(slotA: Int, slotB: Int, pairKey: Pair<Int, Int>) {
        if (!pboSupported) return
        renderSadPass(slotA, slotB)
        val writeIdx = pboWriteIdx
        pboWriteIdx = 1 - pboWriteIdx
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[writeIdx])
        GLES30.glReadPixels(
            0,
            0,
            sadSize,
            sadSize,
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

    fun computeFrameMad(slotA: Int, slotB: Int, pairKey: Pair<Int, Int>): Float {
        if (pboSupported && pendingPboPair == pairKey && pendingPboIdx >= 0) {
            val readIdx = pendingPboIdx
            pendingPboPair = null
            pendingPboIdx = -1
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[readIdx])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                sadByteCount,
                GLES30.GL_MAP_READ_BIT,
            )
            if (mapped is ByteBuffer) {
                val mad = sumSadBuffer(mapped)
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                return mad
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }

        renderSadPass(slotA, slotB)
        sadReadBuffer.clear()
        GLES30.glReadPixels(
            0,
            0,
            sadSize,
            sadSize,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            sadReadBuffer,
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        sadReadBuffer.rewind()
        return sumSadBuffer(sadReadBuffer)
    }

    private fun renderSadPass(slotA: Int, slotB: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[14])
        GLES30.glViewport(0, 0, sadSize, sadSize)
        GLES30.glUseProgram(sadProgram.id)
        bindSlotTexture(sadProgram, "uTexA", 0, texIds[6 + slotA])
        bindSlotTexture(sadProgram, "uTexB", 1, texIds[6 + slotB])
        drawQuad(sadProgram)
    }

    private fun sumSadBuffer(buffer: ByteBuffer): Float {
        var sum = 0L
        val count = sadSize * sadSize
        buffer.position(0)
        for (i in 0 until count) {
            val lumaDiff = buffer.get().toInt() and 0xFF
            buffer.get()
            buffer.get()
            buffer.get()
            sum += lumaDiff
        }
        return (sum.toFloat() / (count * 255f)).coerceIn(0f, 1f)
    }

    fun estimateFlow(prevSlot: Int, nextSlot: Int, effectiveScale: FlowScale = requestedFlowScale) {
        val boundedScale = clampEffectiveScale(effectiveScale)
        activeFlowScale = boundedScale
        activeFlowSlot = smoothSlotFor(boundedScale)

        val radiusScale = when (profile) {
            ModelProfile.V4_6_FAST -> 0.85f
            ModelProfile.V4_25_LITE -> 1.15f
            ModelProfile.V4_25_STUDIO -> 1.0f
            ModelProfile.V4_26_SMOOTH -> 1.1f
        }

        // Level 1: 1/8-res coarse motion search on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[8])
        GLES30.glViewport(0, 0, coarseW, coarseH)
        GLES30.glUseProgram(coarseFlowProgram.id)
        bindSlotTexture(coarseFlowProgram, "uPrevTex", 0, texIds[6 + prevSlot])
        bindSlotTexture(coarseFlowProgram, "uNextTex", 1, texIds[6 + nextSlot])
        GLES30.glUniform2f(
            coarseFlowProgram.uniform("uTexelSize"),
            1f / coarseW.toFloat(),
            1f / coarseH.toFloat(),
        )
        GLES30.glUniform1f(coarseFlowProgram.uniform("uRadiusScale"), radiusScale)
        drawQuad(coarseFlowProgram)

        if (boundedScale == FlowScale.TURBO_QUARTER) {
            smoothFlowField(srcSlot = 8, dstSlot = 11, w = coarseW, h = coarseH)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }

        // Level 2: 1/4-res refinement on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[9])
        GLES30.glViewport(0, 0, medW, medH)
        GLES30.glUseProgram(refineFlowProgram.id)
        bindSlotTexture(refineFlowProgram, "uPrevTex", 0, texIds[4 + prevSlot])
        bindSlotTexture(refineFlowProgram, "uNextTex", 1, texIds[4 + nextSlot])
        bindSlotTexture(refineFlowProgram, "uPrevFlowTex", 2, texIds[8])
        GLES30.glUniform2f(
            refineFlowProgram.uniform("uTexelSize"),
            1f / medW.toFloat(),
            1f / medH.toFloat(),
        )
        GLES30.glUniform1f(refineFlowProgram.uniform("uStepPx"), 1.5f)
        drawQuad(refineFlowProgram)

        if (boundedScale == FlowScale.HALF) {
            smoothFlowField(srcSlot = 9, dstSlot = 12, w = medW, h = medH)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }

        // Level 3: 1/2-res fine refinement on R8 luma
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[10])
        GLES30.glViewport(0, 0, fineW, fineH)
        GLES30.glUseProgram(refineFlowProgram.id)
        bindSlotTexture(refineFlowProgram, "uPrevTex", 0, texIds[2 + prevSlot])
        bindSlotTexture(refineFlowProgram, "uNextTex", 1, texIds[2 + nextSlot])
        bindSlotTexture(refineFlowProgram, "uPrevFlowTex", 2, texIds[9])
        GLES30.glUniform2f(
            refineFlowProgram.uniform("uTexelSize"),
            1f / fineW.toFloat(),
            1f / fineH.toFloat(),
        )
        GLES30.glUniform1f(refineFlowProgram.uniform("uStepPx"), 1.25f)
        drawQuad(refineFlowProgram)

        smoothFlowField(srcSlot = 10, dstSlot = 13, w = fineW, h = fineH)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun smoothFlowField(srcSlot: Int, dstSlot: Int, w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[dstSlot])
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(smoothFlowProgram.id)
        bindSlotTexture(smoothFlowProgram, "uFlowTex", 0, texIds[srcSlot])
        GLES30.glUniform2f(
            smoothFlowProgram.uniform("uTexelSize"),
            1f / w.toFloat(),
            1f / h.toFloat(),
        )
        drawQuad(smoothFlowProgram)
    }

    private fun clampEffectiveScale(scale: FlowScale): FlowScale {
        return if (requestedFlowScale != FlowScale.FULL && scale == FlowScale.FULL) {
            requestedFlowScale
        } else {
            scale
        }
    }

    private fun smoothSlotFor(scale: FlowScale): Int = when (scale) {
        FlowScale.FULL -> 13
        FlowScale.HALF -> 12
        FlowScale.TURBO_QUARTER -> 11
    }

    fun renderBlitSlotToScreen(slot: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(copy2dProgram.id)
        bindSlotTexture(copy2dProgram, "uTexture", 0, texIds[slot])
        drawQuad(copy2dProgram)
    }

    fun renderInterpolatedToScreen(prevSlot: Int, nextSlot: Int, timestep: Float) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(warpProgram.id)

        bindSlotTexture(warpProgram, "uPrevTex", 0, texIds[prevSlot])
        bindSlotTexture(warpProgram, "uNextTex", 1, texIds[nextSlot])
        bindSlotTexture(warpProgram, "uFlowTex", 2, texIds[activeFlowSlot])

        GLES30.glUniform1f(warpProgram.uniform("uTimestep"), timestep.coerceIn(0f, 1f))
        GLES30.glUniform1f(warpProgram.uniform("uSmoothBias"), profile.temporalBlendBias)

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
        GLES30.glDeleteProgram(sadProgram.id)
        GLES30.glDeleteProgram(coarseFlowProgram.id)
        GLES30.glDeleteProgram(refineFlowProgram.id)
        GLES30.glDeleteProgram(smoothFlowProgram.id)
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

        private const val FRAGMENT_SAD_DIFF = """#version 300 es
precision mediump float;
uniform sampler2D uTexA;
uniform sampler2D uTexB;
in highp vec2 vUv;
out vec4 fragColor;
void main() {
    float a = texture(uTexA, vUv).r;
    float b = texture(uTexB, vUv).r;
    float diff = abs(a - b);
    fragColor = vec4(diff, diff, diff, 1.0);
}
"""

        // Level 1 (1/8 resolution): 2-step coarse diamond search on R8 luma
        private const val FRAGMENT_COARSE_FLOW = """#version 300 es
precision mediump float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform vec2 uTexelSize;
uniform float uRadiusScale;
in highp vec2 vUv;
out vec4 fragColor;

float crossPatchCost(vec2 baseUv, vec2 disp) {
    vec2 s = uTexelSize * 1.5;
    float err = abs(texture(uPrevTex, baseUv).r - texture(uNextTex, clamp(baseUv + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    return err * 0.2;
}

void main() {
    vec2 bestFlow = vec2(0.0);
    float bestCost = crossPatchCost(vUv, vec2(0.0));
    float zeroCost = bestCost;

    for (int stage = 0; stage < 2; stage++) {
        float stridePx = (stage == 0) ? (3.5 * uRadiusScale) : (1.5 * uRadiusScale);
        vec2 stepDelta = uTexelSize * stridePx;
        vec2 center = bestFlow;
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

            vec2 cand = center + dir * stepDelta;
            float cost = crossPatchCost(vUv, cand);
            if (cost + 0.002 < bestCost) {
                bestCost = cost;
                bestFlow = cand;
            }
        }
    }

    float maxRange = 0.08;
    vec2 encoded = clamp(bestFlow / maxRange, -1.0, 1.0) * 0.5 + 0.5;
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
uniform vec2 uTexelSize;
uniform float uStepPx;
in highp vec2 vUv;
out vec4 fragColor;

float crossPatchCost(vec2 baseUv, vec2 disp) {
    vec2 s = uTexelSize * 1.25;
    float err = abs(texture(uPrevTex, baseUv).r - texture(uNextTex, clamp(baseUv + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(s.x, 0.0), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(s.x, 0.0) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv + vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv + vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    err += abs(texture(uPrevTex, clamp(baseUv - vec2(0.0, s.y), 0.0, 1.0)).r - texture(uNextTex, clamp(baseUv - vec2(0.0, s.y) + disp, 0.0, 1.0)).r);
    return err * 0.2;
}

void main() {
    vec4 prior = texture(uPrevFlowTex, vUv);
    vec2 bestFlow = (prior.xy - 0.5) * 0.16;
    float bestCost = crossPatchCost(vUv, bestFlow);
    float zeroCost = crossPatchCost(vUv, vec2(0.0));

    vec2 stepDelta = uTexelSize * uStepPx;
    vec2 center = bestFlow;
    for (int i = 0; i < 4; i++) {
        vec2 dir;
        if (i == 0) dir = vec2(1.0, 0.0);
        else if (i == 1) dir = vec2(-1.0, 0.0);
        else if (i == 2) dir = vec2(0.0, 1.0);
        else dir = vec2(0.0, -1.0);

        vec2 cand = center + dir * stepDelta;
        float cost = crossPatchCost(vUv, cand);
        if (cost + 0.0015 < bestCost) {
            bestCost = cost;
            bestFlow = cand;
        }
    }

    float maxRange = 0.08;
    vec2 encoded = clamp(bestFlow / maxRange, -1.0, 1.0) * 0.5 + 0.5;
    float improvement = clamp((zeroCost - bestCost) * 6.0, 0.0, 1.0);
    float confidence = clamp(1.0 - bestCost * 2.5, 0.15, 1.0) * max(0.35, improvement);
    fragColor = vec4(encoded.x, encoded.y, max(confidence, prior.z * 0.8), 1.0);
}
"""

        // Pre-smooth flow once per source frame pair at flow resolution
        private const val FRAGMENT_SMOOTH_FLOW = """#version 300 es
precision mediump float;
uniform sampler2D uFlowTex;
uniform highp vec2 uTexelSize;
in highp vec2 vUv;
out vec4 fragColor;

vec2 sampleWeighted(highp vec2 uv) {
    vec4 f = texture(uFlowTex, clamp(uv, 0.0, 1.0));
    vec2 vec = (f.xy - 0.5) * 0.16;
    return vec * f.z;
}

void main() {
    vec4 center = texture(uFlowTex, vUv);
    vec2 smoothed = sampleWeighted(vUv) * 0.40
        + sampleWeighted(vUv + vec2(uTexelSize.x, 0.0)) * 0.15
        + sampleWeighted(vUv - vec2(uTexelSize.x, 0.0)) * 0.15
        + sampleWeighted(vUv + vec2(0.0, uTexelSize.y)) * 0.15
        + sampleWeighted(vUv - vec2(0.0, uTexelSize.y)) * 0.15;
    vec2 encoded = clamp(smoothed / 0.08, -1.0, 1.0) * 0.5 + 0.5;
    fragColor = vec4(encoded.x, encoded.y, center.z, 1.0);
}
"""

        // Bidirectional motion-compensated synthesis with highp UV math and mediump color math
        private const val FRAGMENT_BIDIRECTIONAL_WARP = """#version 300 es
precision mediump float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform sampler2D uFlowTex;
uniform float uTimestep;
uniform float uSmoothBias;
in highp vec2 vUv;
out vec4 fragColor;

void main() {
    highp vec2 rawFlow = texture(uFlowTex, vUv).xy;
    highp vec2 flow = (rawFlow - 0.5) * 0.16;

    highp vec2 uvFwd = clamp(vUv - flow * uTimestep, 0.0, 1.0);
    highp vec2 uvBwd = clamp(vUv + flow * (1.0 - uTimestep), 0.0, 1.0);

    vec3 cPrev = texture(uPrevTex, uvFwd).rgb;
    vec3 cNext = texture(uNextTex, uvBwd).rgb;

    float mismatch = length(cPrev - cNext);
    float fallback = smoothstep(0.18, 0.55, mismatch);
    vec3 cPrevRaw = texture(uPrevTex, vUv).rgb;
    vec3 cNextRaw = texture(uNextTex, vUv).rgb;

    vec3 warped = mix(cPrev, cNext, uTimestep);
    vec3 linearFallback = mix(cPrevRaw, cNextRaw, uTimestep);
    float blendRatio = clamp(fallback * (0.45 + uSmoothBias), 0.0, 0.85);

    fragColor = vec4(mix(warped, linearFallback, blendRatio), 1.0);
}
"""
    }
}
