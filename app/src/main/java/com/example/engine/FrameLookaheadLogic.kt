package com.example.engine

data class FrameDiffMetrics(
    val avgMad: Float,
    val maxBlockDiff: Float,
)

enum class LookaheadDecision {
    INTERPOLATE,
    COLLAPSE_MIDDLE_DUPLICATE,
    STATIC_HOLD,
    SCENE_CUT,
}

object FrameLookaheadLogic {

    const val DUPLICATE_MAX_BLOCK_DIFF = 0.008f
    const val DUPLICATE_RATIO_MULTIPLIER = 4.0f

    fun computePtsTimestep(
        targetOutUs: Long,
        ptsCurrUs: Long,
        ptsNextUs: Long,
    ): Float {
        val spanUs = (ptsNextUs - ptsCurrUs).coerceAtLeast(1L)
        return ((targetOutUs - ptsCurrUs).toDouble() / spanUs.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    fun classifyWindow(
        diff01: FrameDiffMetrics,
        diff12: FrameDiffMetrics?,
        staticSkipEnabled: Boolean,
        staticSkipThreshold: Float,
        sceneCutEnabled: Boolean,
        sceneCutThreshold: Float,
    ): LookaheadDecision {
        if (sceneCutEnabled && diff01.avgMad >= sceneCutThreshold) {
            return LookaheadDecision.SCENE_CUT
        }

        if (diff12 != null) {
            val nextIsSceneCut = sceneCutEnabled && diff12.avgMad >= sceneCutThreshold
            val isTrueDuplicate = !nextIsSceneCut &&
                (diff01.maxBlockDiff < DUPLICATE_MAX_BLOCK_DIFF) &&
                (diff12.maxBlockDiff > diff01.maxBlockDiff * DUPLICATE_RATIO_MULTIPLIER)
            if (isTrueDuplicate) {
                return LookaheadDecision.COLLAPSE_MIDDLE_DUPLICATE
            }
        }

        if (staticSkipEnabled && diff01.avgMad <= staticSkipThreshold) {
            return LookaheadDecision.STATIC_HOLD
        }

        return LookaheadDecision.INTERPOLATE
    }
}
