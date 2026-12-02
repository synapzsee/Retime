package com.example.engine

import android.os.Build
import com.example.BuildConfig
import com.example.model.InterpolationConfig

object DiagnosticFormatter {

    fun formatException(
        source: String,
        throwable: Throwable,
        config: InterpolationConfig? = null,
        extra: Map<String, String> = emptyMap(),
    ): String = buildString {
        appendLine("=== Retime Diagnostic Report ===")
        appendLine("Source: $source")
        appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
        if (config != null) {
            appendLine(
                "Config: title=${config.title}, src=${config.sourceWidth}x${config.sourceHeight}@${config.sourceFps}fps, " +
                    "target=${config.targetFps}fps, trim=${config.trimStartMs}..${config.trimEndMs}ms, " +
                    "profile=${config.modelProfile.name}, flowScale=${config.flowScale.name}, " +
                    "resPreset=${config.resolutionPreset.name}, bitrate=${config.bitrateMbps}Mbps, " +
                    "staticSkip=${config.staticSkipEnabled}(${config.staticSkipThreshold}), " +
                    "sceneCut=${config.sceneCutEnabled}(${config.sceneCutThreshold}), audio=${config.preserveAudio}"
            )
            appendLine("Source URI: ${config.sourceUri}")
        }
        extra.forEach { (key, value) ->
            appendLine("$key: $value")
        }
        appendLine("Exception: ${throwable::class.java.name}")
        appendLine("Message: ${throwable.message ?: "<none>"}")
        appendLine("--- Stacktrace ---")
        append(throwable.stackTraceToString().trimEnd())
    }

    fun formatMessage(
        source: String,
        summary: String,
        extra: Map<String, String> = emptyMap(),
    ): String = buildString {
        appendLine("=== Retime Diagnostic Report ===")
        appendLine("Source: $source")
        appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
        extra.forEach { (key, value) ->
            appendLine("$key: $value")
        }
        append("Message: $summary")
    }
}
