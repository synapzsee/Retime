package com.example

import com.example.engine.FrameDiffMetrics
import com.example.engine.FrameLookaheadLogic
import com.example.engine.LookaheadDecision
import com.example.engine.VideoInspector
import org.junit.Assert.assertEquals
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun ptsTimestepHandles23976FpsAndVfrSpans() {
        // Standard 23.976 fps frame interval (~41,708 us)
        val dt23976 = 41_708L
        val mid60 = FrameLookaheadLogic.computePtsTimestep(
            targetOutUs = 16_667L,
            ptsCurrUs = 0L,
            ptsNextUs = dt23976,
        )
        assertEquals(16_667f / 41_708f, mid60, 0.001f)

        // Variable frame rate jump across collapsed duplicate (83,416 us span)
        val vfrMid = FrameLookaheadLogic.computePtsTimestep(
            targetOutUs = 62_562L,
            ptsCurrUs = 0L,
            ptsNextUs = 83_416L,
        )
        assertEquals(0.75f, vfrMid, 0.001f)

        // Clamped ends
        assertEquals(0f, FrameLookaheadLogic.computePtsTimestep(0L, 10_000L, 50_000L), 0.0001f)
        assertEquals(1f, FrameLookaheadLogic.computePtsTimestep(60_000L, 10_000L, 50_000L), 0.0001f)
    }

    @Test
    fun lookaheadCollapsesAnimeDuplicateWithoutBreakingSlowPan() {
        // Slow continuous game pan (GTA6): d01 small, d12 similarly small -> interpolate normally
        val slowPan = FrameLookaheadLogic.classifyWindow(
            diff01 = FrameDiffMetrics(avgMad = 0.004f, maxBlockDiff = 0.006f),
            diff12 = FrameDiffMetrics(avgMad = 0.005f, maxBlockDiff = 0.007f),
            staticSkipEnabled = true,
            staticSkipThreshold = 0.008f,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
        )
        assertEquals(LookaheadDecision.STATIC_HOLD, slowPan)

        val slowPanUnheld = FrameLookaheadLogic.classifyWindow(
            diff01 = FrameDiffMetrics(avgMad = 0.009f, maxBlockDiff = 0.006f),
            diff12 = FrameDiffMetrics(avgMad = 0.009f, maxBlockDiff = 0.007f),
            staticSkipEnabled = true,
            staticSkipThreshold = 0.008f,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
        )
        assertEquals(LookaheadDecision.INTERPOLATE, slowPanUnheld)

        // Anime on 2s (A -> A -> B): d01 has tiny compression noise, d12 jumps > 4x d01 -> collapse A, interpolate A -> B
        val animeOnTwos = FrameLookaheadLogic.classifyWindow(
            diff01 = FrameDiffMetrics(avgMad = 0.002f, maxBlockDiff = 0.004f),
            diff12 = FrameDiffMetrics(avgMad = 0.028f, maxBlockDiff = 0.055f),
            staticSkipEnabled = true,
            staticSkipThreshold = 0.008f,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
        )
        assertEquals(LookaheadDecision.COLLAPSE_MIDDLE_DUPLICATE, animeOnTwos)

        // Do not collapse into a hard scene cut on the next frame
        val cutNext = FrameLookaheadLogic.classifyWindow(
            diff01 = FrameDiffMetrics(avgMad = 0.002f, maxBlockDiff = 0.003f),
            diff12 = FrameDiffMetrics(avgMad = 0.42f, maxBlockDiff = 0.65f),
            staticSkipEnabled = true,
            staticSkipThreshold = 0.008f,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
        )
        assertEquals(LookaheadDecision.STATIC_HOLD, cutNext)
    }

    @Test
    fun formattersProduceExpectedTabularStrings() {
        assertEquals("01:05.25", VideoInspector.formatTimecode(65_250L))
        assertEquals("60", VideoInspector.formatFps(60.0f))
        assertEquals("23.9", VideoInspector.formatFps(23.94f))
    }
}
