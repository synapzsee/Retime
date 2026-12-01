package com.example

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.engine.DiagnosticFormatter
import com.example.model.InterpolationConfig
import com.example.model.ModelProfile
import com.example.model.ResolutionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun readAppNameFromContext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Retime", appName)
    }

    @Test
    fun interpolationConfigEstimatesTrimmedFrames() {
        val config = InterpolationConfig(
            sourceUri = Uri.EMPTY,
            title = "sample.mp4",
            sourceWidth = 1920,
            sourceHeight = 1080,
            rotationDegrees = 0,
            sourceFps = 30f,
            hasAudio = true,
            trimStartMs = 1000L,
            trimEndMs = 3500L,
            targetFps = 72f,
            modelProfile = ModelProfile.V4_25_STUDIO,
            halfResFlow = true,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
            resolutionPreset = ResolutionPreset.SOURCE,
            bitrateMbps = 16,
            preserveAudio = true,
        )
        assertEquals(2500L, config.trimmedDurationMs)
        assertEquals(180, config.estimatedOutputFrames)
    }

    @Test
    fun diagnosticFormatterIncludesStacktraceAndContext() {
        val err = IllegalStateException("MediaCodec encoder configure failed")
        val log = DiagnosticFormatter.formatException(
            source = "Background Render",
            throwable = err,
            extra = mapOf("fgsType" to "0x2000"),
        )
        assertTrue(log.contains("Source: Background Render"))
        assertTrue(log.contains("IllegalStateException"))
        assertTrue(log.contains("MediaCodec encoder configure failed"))
        assertTrue(log.contains("fgsType: 0x2000"))
        assertTrue(log.contains("--- Stacktrace ---"))
    }

    @Test
    fun mediaProcessingServiceTypeIsNonZeroOnAndroid15Plus() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        assertTrue(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING != 0)
    }
}
