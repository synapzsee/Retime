package com.example.model

import android.net.Uri

enum class ModelProfile(
    val displayName: String,
    val summary: String,
    val pyramidLevels: Int,
    val paddingMultiple: Int,
    val temporalBlendBias: Float,
) {
    V4_6_FAST(
        displayName = "v4.6 Fast",
        summary = "4 pyramid scales, 64 px align, lowest GPU load",
        pyramidLevels = 4,
        paddingMultiple = 64,
        temporalBlendBias = 0.0f,
    ),
    V4_25_LITE(
        displayName = "v4.25-lite",
        summary = "4 pyramid scales, 128 px align, balanced detail",
        pyramidLevels = 4,
        paddingMultiple = 128,
        temporalBlendBias = 0.08f,
    ),
    V4_25_STUDIO(
        displayName = "v4.25",
        summary = "5 pyramid scales, 64 px align, default all-around",
        pyramidLevels = 5,
        paddingMultiple = 64,
        temporalBlendBias = 0.12f,
    ),
    V4_26_SMOOTH(
        displayName = "v4.26",
        summary = "5 pyramid scales, softer motion warp for anime/CG",
        pyramidLevels = 5,
        paddingMultiple = 64,
        temporalBlendBias = 0.22f,
    ),
}

enum class FlowScale(
    val label: String,
    val shortLabel: String,
    val scaleFactor: Float,
    val description: String,
) {
    FULL(
        label = "Full 1.0x",
        shortLabel = "1.0x",
        scaleFactor = 1.0f,
        description = "Refines motion vectors up to 1/2 resolution for maximum edge sharpness.",
    ),
    HALF(
        label = "Half 0.5x",
        shortLabel = "0.5x",
        scaleFactor = 0.5f,
        description = "Stops motion refinement at 1/4 resolution; much faster on 1080p and 4K clips.",
    ),
    TURBO_QUARTER(
        label = "Turbo 0.25x",
        shortLabel = "0.25x",
        scaleFactor = 0.25f,
        description = "Coarse 1/8 pyramid flow with 1x smoothing for peak speed on mobile GPUs.",
    ),
}

enum class ResolutionPreset(
    val label: String,
    val maxShortSide: Int?,
) {
    SOURCE("Source", null),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
}

enum class PreviewViewMode(val label: String) {
    SPLIT("Split"),
    ORIGINAL("Original"),
    INTERPOLATED("Interpolated"),
}

data class VideoMetadata(
    val uri: Uri,
    val displayName: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val sourceFps: Float,
    val hasAudio: Boolean,
    val mimeType: String,
    val rotationDegrees: Int,
) {
    val displayWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width

    val displayHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height
}

data class InterpolationConfig(
    val sourceUri: Uri,
    val title: String,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val rotationDegrees: Int,
    val sourceFps: Float,
    val hasAudio: Boolean,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val targetFps: Float,
    val modelProfile: ModelProfile,
    val flowScale: FlowScale = FlowScale.HALF,
    val staticSkipEnabled: Boolean = true,
    val staticSkipThreshold: Float = 0.008f,
    val sceneCutEnabled: Boolean,
    val sceneCutThreshold: Float,
    val resolutionPreset: ResolutionPreset,
    val bitrateMbps: Int,
    val preserveAudio: Boolean,
) {
    val halfResFlow: Boolean
        get() = flowScale != FlowScale.FULL

    val trimmedDurationMs: Long
        get() = (trimEndMs - trimStartMs).coerceAtLeast(100L)

    val estimatedOutputFrames: Int
        get() = ((trimmedDurationMs / 1000.0) * targetFps).toInt().coerceAtLeast(1)

    val estimatedSizeMb: Float
        get() = ((bitrateMbps.toFloat() * (trimmedDurationMs / 1000f)) / 8f).coerceAtLeast(0.1f)
}

sealed interface RenderProgressState {
    data object Idle : RenderProgressState

    data class Preparing(val title: String) : RenderProgressState

    data class Rendering(
        val jobId: String,
        val title: String,
        val currentFrame: Int,
        val totalFrames: Int,
        val processedFps: Float,
        val elapsedMs: Long,
        val etaMs: Long,
        val sceneCutsDetected: Int,
        val staticFramesSkipped: Int = 0,
        val activeFlowScale: FlowScale = FlowScale.HALF,
    ) : RenderProgressState {
        val progressFraction: Float
            get() = if (totalFrames > 0) (currentFrame.toFloat() / totalFrames).coerceIn(0f, 1f) else 0f
    }

    data class Completed(
        val recordId: Long,
        val title: String,
        val outputUri: Uri,
    ) : RenderProgressState

    data object Cancelled : RenderProgressState

    data class Failed(
        val title: String,
        val reason: String,
        val verboseLog: String = "",
        val suggestLowerResolution: Boolean = false,
    ) : RenderProgressState
}

data class AppErrorEvent(
    val id: Long = System.nanoTime(),
    val source: String,
    val title: String,
    val summary: String,
    val verboseLog: String,
    val suggestLowerResolution: Boolean = false,
)
