package com.example.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.example.model.ModelProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

class RifeFlowShaders(
    private val width: Int,
    private val height: Int,
    private val halfResFlow: Boolean,
    private val profile: ModelProfile,
) {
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

    private val flowWidth: Int = ((if (halfResFlow) width / 2 else width) / 2 * 2).coerceAtLeast(64)
    private val flowHeight: Int = ((if (halfResFlow) height / 2 else height) / 2 * 2).coerceAtLeast(64)
    private val sadSize = 32

    private val fboIds = IntArray(4)
    private val texIds = IntArray(4) // 0=prev, 1=next, 2=flow, 3=sad32x32
    private val sadReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(sadSize * sadSize * 4)
        .order(ByteOrder.nativeOrder())

    private val oesTo2dProgram: Int
    private val copy2dProgram: Int
    private val sadProgram: Int
    private val flowProgram: Int
    private val warpProgram: Int

    init {
        GLES30.glGenFramebuffers(4, fboIds, 0)
        GLES30.glGenTextures(4, texIds, 0)

        setupFboTexture(0, width, height)
        setupFboTexture(1, width, height)
        setupFboTexture(2, flowWidth, flowHeight)
        setupFboTexture(3, sadSize, sadSize)

        oesTo2dProgram = linkProgram(VERTEX_FULLSCREEN_TRANSFORM, FRAGMENT_OES_BLIT)
        copy2dProgram = linkProgram(VERTEX_FULLSCREEN, FRAGMENT_COPY_2D)
        sadProgram = linkProgram(VERTEX_FULLSCREEN, FRAGMENT_SAD_DIFF)
        flowProgram = linkProgram(VERTEX_FULLSCREEN, FRAGMENT_MULTI_SCALE_FLOW)
        warpProgram = linkProgram(VERTEX_FULLSCREEN, FRAGMENT_BIDIRECTIONAL_WARP)
    }

    private fun setupFboTexture(slot: Int, w: Int, h: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[slot])
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            w,
            h,
            0,
            GLES30.GL_RGBA,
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
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun captureOesToSlot(oesTextureId: Int, texMatrix: FloatArray, slotIndex: Int) {
        val slot = slotIndex.coerceIn(0, 1)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[slot])
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(oesTo2dProgram)

        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(oesTo2dProgram, "uTexMatrix"),
            1,
            false,
            texMatrix,
            0,
        )
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(oesTo2dProgram, "uTexture"), 0)

        drawQuad(oesTo2dProgram)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun computeSceneCutSad(slotA: Int, slotB: Int): Float {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[3])
        GLES30.glViewport(0, 0, sadSize, sadSize)
        GLES30.glUseProgram(sadProgram)

        bindSlotTexture(sadProgram, "uTexA", 0, texIds[slotA])
        bindSlotTexture(sadProgram, "uTexB", 1, texIds[slotB])

        drawQuad(sadProgram)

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

        var sum = 0L
        val count = sadSize * sadSize
        sadReadBuffer.rewind()
        for (i in 0 until count) {
            val lumaDiff = sadReadBuffer.get().toInt() and 0xFF
            sadReadBuffer.get()
            sadReadBuffer.get()
            sadReadBuffer.get()
            sum += lumaDiff
        }
        return (sum.toFloat() / (count * 255f)).coerceIn(0f, 1f)
    }

    fun estimateFlow(prevSlot: Int, nextSlot: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[2])
        GLES30.glViewport(0, 0, flowWidth, flowHeight)
        GLES30.glUseProgram(flowProgram)

        bindSlotTexture(flowProgram, "uPrevTex", 0, texIds[prevSlot])
        bindSlotTexture(flowProgram, "uNextTex", 1, texIds[nextSlot])
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(flowProgram, "uTexelSize"),
            1f / flowWidth.toFloat(),
            1f / flowHeight.toFloat(),
        )
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(flowProgram, "uPyramidLevels"),
            profile.pyramidLevels,
        )
        val gridAlign = (profile.paddingMultiple / 64f).coerceIn(1f, 2f)
        GLES30.glUniform1f(
            GLES30.glGetUniformLocation(flowProgram, "uGridScale"),
            gridAlign,
        )

        drawQuad(flowProgram)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun renderBlitSlotToScreen(slot: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(copy2dProgram)
        bindSlotTexture(copy2dProgram, "uTexture", 0, texIds[slot])
        drawQuad(copy2dProgram)
    }

    fun renderInterpolatedToScreen(prevSlot: Int, nextSlot: Int, timestep: Float) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(warpProgram)

        bindSlotTexture(warpProgram, "uPrevTex", 0, texIds[prevSlot])
        bindSlotTexture(warpProgram, "uNextTex", 1, texIds[nextSlot])
        bindSlotTexture(warpProgram, "uFlowTex", 2, texIds[2])

        GLES30.glUniform1f(
            GLES30.glGetUniformLocation(warpProgram, "uTimestep"),
            timestep.coerceIn(0f, 1f),
        )
        GLES30.glUniform1f(
            GLES30.glGetUniformLocation(warpProgram, "uSmoothBias"),
            profile.temporalBlendBias,
        )
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(warpProgram, "uInvResolution"),
            1f / width.toFloat(),
            1f / height.toFloat(),
        )

        drawQuad(warpProgram)
    }

    private fun bindSlotTexture(program: Int, uniformName: String, unit: Int, textureId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, uniformName), unit)
    }

    private fun drawQuad(program: Int) {
        val posLoc = GLES30.glGetAttribLocation(program, "aPosition")
        val uvLoc = GLES30.glGetAttribLocation(program, "aTexCoord")

        quadVertices.position(0)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, quadVertices)
        GLES30.glEnableVertexAttribArray(posLoc)

        quadVertices.position(2)
        GLES30.glVertexAttribPointer(uvLoc, 2, GLES30.GL_FLOAT, false, 16, quadVertices)
        GLES30.glEnableVertexAttribArray(uvLoc)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glDisableVertexAttribArray(uvLoc)
    }

    fun release() {
        GLES30.glDeleteProgram(oesTo2dProgram)
        GLES30.glDeleteProgram(copy2dProgram)
        GLES30.glDeleteProgram(sadProgram)
        GLES30.glDeleteProgram(flowProgram)
        GLES30.glDeleteProgram(warpProgram)
        GLES30.glDeleteTextures(4, texIds, 0)
        GLES30.glDeleteFramebuffers(4, fboIds, 0)
    }

    private fun linkProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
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
out vec2 vUv;
void main() {
    vUv = aTexCoord;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        private const val VERTEX_FULLSCREEN_TRANSFORM = """#version 300 es
uniform mat4 uTexMatrix;
in vec2 aPosition;
in vec2 aTexCoord;
out vec2 vUv;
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
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vUv);
}
"""

        private const val FRAGMENT_COPY_2D = """#version 300 es
precision mediump float;
uniform sampler2D uTexture;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vUv);
}
"""

        private const val FRAGMENT_SAD_DIFF = """#version 300 es
precision mediump float;
uniform sampler2D uTexA;
uniform sampler2D uTexB;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}
void main() {
    float a = luma(texture(uTexA, vUv).rgb);
    float b = luma(texture(uTexB, vUv).rgb);
    float diff = abs(a - b);
    fragColor = vec4(diff, diff, diff, 1.0);
}
"""

        // Multi-scale coarse-to-fine local optical flow estimator
        // Encodes normalized flow (dx, dy) in RG [0..1] around 0.5 and confidence in B.
        private const val FRAGMENT_MULTI_SCALE_FLOW = """#version 300 es
precision highp float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform vec2 uTexelSize;
uniform int uPyramidLevels;
uniform float uGridScale;
in vec2 vUv;
out vec4 fragColor;

float patchCost(vec2 baseUv, vec2 disp) {
    float err = 0.0;
    vec2 stepUv = uTexelSize * 1.5;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec2 offset = vec2(float(x), float(y)) * stepUv;
            vec3 p = texture(uPrevTex, clamp(baseUv + offset, 0.0, 1.0)).rgb;
            vec3 n = texture(uNextTex, clamp(baseUv + offset + disp, 0.0, 1.0)).rgb;
            vec3 d = abs(p - n);
            err += d.r + d.g + d.b;
        }
    }
    return err / 27.0;
}

void main() {
    vec2 bestFlow = vec2(0.0);
    float bestCost = patchCost(vUv, vec2(0.0));
    float zeroCost = bestCost;

    // Coarse-to-fine search across 4 or 5 pyramid scales
    float radius = (uPyramidLevels >= 5) ? 24.0 : 16.0;
    radius *= uGridScale;

    for (int level = 0; level < 5; level++) {
        if (level >= uPyramidLevels) break;
        float stridePx = radius * pow(0.5, float(level));
        vec2 stepDelta = uTexelSize * stridePx;
        vec2 centerFlow = bestFlow;

        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                vec2 candidate = centerFlow + vec2(float(dx), float(dy)) * stepDelta;
                float cost = patchCost(vUv, candidate);
                if (cost + 0.002 < bestCost) {
                    bestCost = cost;
                    bestFlow = candidate;
                }
            }
        }
    }

    // Clamp displacement to +/- 0.08 normalized UV range and pack into RG
    float maxRange = 0.08;
    vec2 encoded = clamp(bestFlow / maxRange, -1.0, 1.0) * 0.5 + 0.5;
    float improvement = clamp((zeroCost - bestCost) * 6.0, 0.0, 1.0);
    float confidence = clamp(1.0 - bestCost * 2.5, 0.15, 1.0) * max(0.35, improvement);
    fragColor = vec4(encoded.x, encoded.y, confidence, 1.0);
}
"""

        // Bidirectional motion-compensated frame synthesis at arbitrary fractional timestep t.
        private const val FRAGMENT_BIDIRECTIONAL_WARP = """#version 300 es
precision highp float;
uniform sampler2D uPrevTex;
uniform sampler2D uNextTex;
uniform sampler2D uFlowTex;
uniform float uTimestep;
uniform float uSmoothBias;
uniform vec2 uInvResolution;
in vec2 vUv;
out vec4 fragColor;

vec2 sampleFlow(vec2 uv) {
    vec4 f = texture(uFlowTex, uv);
    vec2 vec = (f.xy - 0.5) * 2.0 * 0.08;
    return vec * f.z;
}

void main() {
    // 5-tap spatial regularization of flow to avoid block seam artifacts
    vec2 flow = sampleFlow(vUv) * 0.4
        + sampleFlow(vUv + vec2(uInvResolution.x * 2.0, 0.0)) * 0.15
        + sampleFlow(vUv - vec2(uInvResolution.x * 2.0, 0.0)) * 0.15
        + sampleFlow(vUv + vec2(0.0, uInvResolution.y * 2.0)) * 0.15
        + sampleFlow(vUv - vec2(0.0, uInvResolution.y * 2.0)) * 0.15;

    vec2 uvFwd = clamp(vUv - flow * uTimestep, 0.0, 1.0);
    vec2 uvBwd = clamp(vUv + flow * (1.0 - uTimestep), 0.0, 1.0);

    vec3 cPrev = texture(uPrevTex, uvFwd).rgb;
    vec3 cNext = texture(uNextTex, uvBwd).rgb;

    // Occlusion / consistency fallback blend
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
