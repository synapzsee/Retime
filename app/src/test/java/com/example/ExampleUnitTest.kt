package com.example

import com.example.engine.VideoInspector
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.floor

class ExampleUnitTest {
    @Test
    fun fractionalTimestepMathCoversArbitraryFps() {
        val sourceFps = 30f
        val targetFps = 50f
        val ratio = sourceFps / targetFps

        val p0 = 0 * ratio
        assertEquals(0, floor(p0).toInt())
        assertEquals(0.0f, p0 - floor(p0), 0.001f)

        val p1 = 1 * ratio
        assertEquals(0, floor(p1).toInt())
        assertEquals(0.6f, p1 - floor(p1), 0.001f)

        val p2 = 2 * ratio
        assertEquals(1, floor(p2).toInt())
        assertEquals(0.2f, p2 - floor(p2), 0.001f)
    }

    @Test
    fun formattersProduceExpectedTabularStrings() {
        assertEquals("01:05.25", VideoInspector.formatTimecode(65_250L))
        assertEquals("60", VideoInspector.formatFps(60.0f))
        assertEquals("23.9", VideoInspector.formatFps(23.94f))
    }
}
