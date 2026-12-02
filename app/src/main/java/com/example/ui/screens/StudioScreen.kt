package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesomeMotion
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.VideoInspector
import com.example.model.FlowScale
import com.example.model.ModelProfile
import com.example.model.PreviewViewMode
import com.example.model.RenderProgressState
import com.example.model.ResolutionPreset
import com.example.model.VideoMetadata
import com.example.ui.components.SplitPreviewPlayer
import com.example.ui.components.TrimTimelineBar
import com.example.ui.theme.TabularMonoStyle
import com.example.ui.viewmodel.StudioUiState
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

private val QUICK_FPS_OPTIONS = listOf(24f, 30f, 48f, 50f, 60f, 72f, 90f, 120f)

@Composable
fun StudioScreen(
    uiState: StudioUiState,
    playheadMsFlow: StateFlow<Long>,
    seekRequests: SharedFlow<Long>,
    renderState: RenderProgressState,
    onPickVideo: () -> Unit,
    onSplitChange: (Float) -> Unit,
    onViewModeChange: (PreviewViewMode) -> Unit,
    onTogglePlay: () -> Unit,
    onPlayheadTick: (Long) -> Unit,
    onPlayheadScrub: (Long) -> Unit,
    onTrimChange: (Long, Long) -> Unit,
    onScanCuts: () -> Unit,
    onGeneratePreviewSample: () -> Unit,
    onClearPreviewSample: () -> Unit,
    onTargetFpsChange: (Float) -> Unit,
    onModelProfileChange: (ModelProfile) -> Unit,
    onFlowScaleChange: (FlowScale) -> Unit,
    onStaticSkipEnabledChange: (Boolean) -> Unit,
    onStaticSkipThresholdChange: (Float) -> Unit,
    onSceneCutEnabledChange: (Boolean) -> Unit,
    onSceneCutThresholdChange: (Float) -> Unit,
    onResolutionPresetChange: (ResolutionPreset) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onPreserveAudioChange: (Boolean) -> Unit,
    onStartRender: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRenderBusy = renderState is RenderProgressState.Preparing ||
        renderState is RenderProgressState.Rendering

    when {
        uiState.isLoadingMetadata -> {
            Box(
                modifier = modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("Inspecting video tracks...", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        uiState.metadata == null -> {
            EmptyStudioState(
                errorMessage = uiState.loadError,
                onPickVideo = onPickVideo,
                modifier = modifier,
            )
        }
        else -> {
            val metadata = uiState.metadata
            BoxWithConstraints(modifier = modifier.fillMaxSize()) {
                val isWide = maxWidth >= 800.dp
                if (isWide) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1.1f)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            PreviewAndTrimSection(
                                metadata = metadata,
                                uiState = uiState,
                                playheadMsFlow = playheadMsFlow,
                                seekRequests = seekRequests,
                                onPickVideo = onPickVideo,
                                onSplitChange = onSplitChange,
                                onViewModeChange = onViewModeChange,
                                onTogglePlay = onTogglePlay,
                                onPlayheadTick = onPlayheadTick,
                                onPlayheadScrub = onPlayheadScrub,
                                onTrimChange = onTrimChange,
                                onScanCuts = onScanCuts,
                                onGeneratePreviewSample = onGeneratePreviewSample,
                                onClearPreviewSample = onClearPreviewSample,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(0.9f)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            ParameterPanelSection(
                                metadata = metadata,
                                uiState = uiState,
                                isRenderBusy = isRenderBusy,
                                onTargetFpsChange = onTargetFpsChange,
                                onModelProfileChange = onModelProfileChange,
                                onFlowScaleChange = onFlowScaleChange,
                                onStaticSkipEnabledChange = onStaticSkipEnabledChange,
                                onStaticSkipThresholdChange = onStaticSkipThresholdChange,
                                onSceneCutEnabledChange = onSceneCutEnabledChange,
                                onSceneCutThresholdChange = onSceneCutThresholdChange,
                                onResolutionPresetChange = onResolutionPresetChange,
                                onBitrateChange = onBitrateChange,
                                onPreserveAudioChange = onPreserveAudioChange,
                                onStartRender = onStartRender,
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(modifier = Modifier.widthIn(max = 640.dp)) {
                            PreviewAndTrimSection(
                                metadata = metadata,
                                uiState = uiState,
                                playheadMsFlow = playheadMsFlow,
                                seekRequests = seekRequests,
                                onPickVideo = onPickVideo,
                                onSplitChange = onSplitChange,
                                onViewModeChange = onViewModeChange,
                                onTogglePlay = onTogglePlay,
                                onPlayheadTick = onPlayheadTick,
                                onPlayheadScrub = onPlayheadScrub,
                                onTrimChange = onTrimChange,
                                onScanCuts = onScanCuts,
                                onGeneratePreviewSample = onGeneratePreviewSample,
                                onClearPreviewSample = onClearPreviewSample,
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
                            ParameterPanelSection(
                                metadata = metadata,
                                uiState = uiState,
                                isRenderBusy = isRenderBusy,
                                onTargetFpsChange = onTargetFpsChange,
                                onModelProfileChange = onModelProfileChange,
                                onFlowScaleChange = onFlowScaleChange,
                                onStaticSkipEnabledChange = onStaticSkipEnabledChange,
                                onStaticSkipThresholdChange = onStaticSkipThresholdChange,
                                onSceneCutEnabledChange = onSceneCutEnabledChange,
                                onSceneCutThresholdChange = onSceneCutThresholdChange,
                                onResolutionPresetChange = onResolutionPresetChange,
                                onBitrateChange = onBitrateChange,
                                onPreserveAudioChange = onPreserveAudioChange,
                                onStartRender = onStartRender,
                            )
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyStudioState(
    errorMessage: String?,
    onPickVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 460.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.VideoFile,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = stringResource(R.string.studio_empty_title),
                style = MaterialTheme.typography.headlineMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.studio_empty_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (errorMessage != null) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = errorMessage,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onPickVideo,
                modifier = Modifier
                    .height(52.dp)
                    .testTag("empty_pick_video_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Movie,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp),
                )
                Text(stringResource(R.string.action_pick_video))
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = "Includes fractional timestep t interpolation (12 to 240 fps), luma scene-cut protection, clip trimming, and background MediaStore export.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PreviewAndTrimSection(
    metadata: VideoMetadata,
    uiState: StudioUiState,
    playheadMsFlow: StateFlow<Long>,
    seekRequests: SharedFlow<Long>,
    onPickVideo: () -> Unit,
    onSplitChange: (Float) -> Unit,
    onViewModeChange: (PreviewViewMode) -> Unit,
    onTogglePlay: () -> Unit,
    onPlayheadTick: (Long) -> Unit,
    onPlayheadScrub: (Long) -> Unit,
    onTrimChange: (Long, Long) -> Unit,
    onScanCuts: () -> Unit,
    onGeneratePreviewSample: () -> Unit,
    onClearPreviewSample: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = metadata.displayName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${metadata.displayWidth}x${metadata.displayHeight} · ${VideoInspector.formatFps(metadata.sourceFps)} fps · ${VideoInspector.formatTimecode(metadata.durationMs)}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
            onClick = onPickVideo,
            modifier = Modifier.testTag("replace_video_button"),
        ) {
            Text(stringResource(R.string.action_change_video))
        }
    }

    Spacer(Modifier.height(10.dp))

    SplitPreviewPlayer(
        sourceUri = metadata.uri,
        previewClipUri = uiState.previewClipUri,
        previewWindowStartMs = uiState.previewWindowStartMs,
        previewWindowEndMs = uiState.previewWindowEndMs,
        displayWidth = metadata.displayWidth,
        displayHeight = metadata.displayHeight,
        sourceFps = metadata.sourceFps,
        targetFps = uiState.targetFps,
        trimStartMs = uiState.trimStartMs,
        trimEndMs = uiState.trimEndMs,
        isPlaying = uiState.isPlaying,
        splitFraction = uiState.splitFraction,
        viewMode = uiState.viewMode,
        seekRequests = seekRequests,
        onSplitChange = onSplitChange,
        onTogglePlay = onTogglePlay,
        onPlayheadTick = onPlayheadTick,
    )

    Spacer(Modifier.height(10.dp))

    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth(),
    ) {
        PreviewViewMode.entries.forEachIndexed { idx, mode ->
            SegmentedButton(
                selected = uiState.viewMode == mode,
                onClick = { onViewModeChange(mode) },
                shape = SegmentedButtonDefaults.itemShape(
                    index = idx,
                    count = PreviewViewMode.entries.size,
                ),
                modifier = Modifier.testTag("view_mode_${mode.name.lowercase()}"),
            ) {
                Text(mode.label)
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    TrimTimelineBar(
        durationMs = metadata.durationMs,
        trimStartMs = uiState.trimStartMs,
        trimEndMs = uiState.trimEndMs,
        playheadMsFlow = playheadMsFlow,
        sceneCutsMs = uiState.detectedCutsMs,
        onTrimChange = onTrimChange,
        onPlayheadScrub = onPlayheadScrub,
    )

    Spacer(Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalButton(
            onClick = onScanCuts,
            enabled = !uiState.isScanningCuts,
            modifier = Modifier
                .weight(1f)
                .testTag("scan_cuts_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.ContentCut,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (uiState.isScanningCuts) {
                    "Scanning ${(uiState.scanProgress * 100).roundToInt()}%"
                } else {
                    stringResource(R.string.action_scan_cuts)
                }
            )
        }

        FilledTonalButton(
            onClick = {
                if (uiState.previewClipUri != null) {
                    onClearPreviewSample()
                } else {
                    onGeneratePreviewSample()
                }
            },
            enabled = !uiState.isGeneratingPreview,
            modifier = Modifier
                .weight(1f)
                .testTag("preview_sample_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                when {
                    uiState.isGeneratingPreview -> "Rendering 2s..."
                    uiState.previewClipUri != null -> "Exit 2s sample"
                    else -> stringResource(R.string.action_preview_sample)
                }
            )
        }
    }

    if (uiState.isScanningCuts || uiState.isGeneratingPreview) {
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { if (uiState.isScanningCuts) uiState.scanProgress else 0.5f },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (uiState.hasScannedCuts && !uiState.isScanningCuts) {
        Text(
            text = if (uiState.detectedCutsMs.isEmpty()) {
                "No hard scene cuts found at ${(uiState.sceneCutThreshold * 100).roundToInt()}% threshold."
            } else {
                "${uiState.detectedCutsMs.size} scene cut(s) marked in amber on the timeline."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    if (uiState.previewError != null) {
        Text(
            text = uiState.previewError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ParameterPanelSection(
    metadata: VideoMetadata,
    uiState: StudioUiState,
    isRenderBusy: Boolean,
    onTargetFpsChange: (Float) -> Unit,
    onModelProfileChange: (ModelProfile) -> Unit,
    onFlowScaleChange: (FlowScale) -> Unit,
    onStaticSkipEnabledChange: (Boolean) -> Unit,
    onStaticSkipThresholdChange: (Float) -> Unit,
    onSceneCutEnabledChange: (Boolean) -> Unit,
    onSceneCutThresholdChange: (Float) -> Unit,
    onResolutionPresetChange: (ResolutionPreset) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onPreserveAudioChange: (Boolean) -> Unit,
    onStartRender: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    var showAdvancedEncoder by remember { mutableStateOf(false) }

    var sliderFps by remember(uiState.targetFps) { mutableFloatStateOf(uiState.targetFps) }
    var sliderStaticThreshold by remember(uiState.staticSkipThreshold) { mutableFloatStateOf(uiState.staticSkipThreshold) }
    var sliderCutThreshold by remember(uiState.sceneCutThreshold) { mutableFloatStateOf(uiState.sceneCutThreshold) }
    var sliderBitrate by remember(uiState.bitrateMbps) { mutableIntStateOf(uiState.bitrateMbps) }

    val ratio = sliderFps / metadata.sourceFps.coerceAtLeast(1f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Column {
            Text("Target frame rate", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "${VideoInspector.formatFps(metadata.sourceFps)} -> ${VideoInspector.formatFps(sliderFps)} fps (${"%.2f".format(ratio)}x)",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            text = "${sliderFps.roundToInt()} fps",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }

    Spacer(Modifier.height(8.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        QUICK_FPS_OPTIONS.forEach { preset ->
            val selected = kotlin.math.abs(sliderFps - preset) < 0.5f
            FilterChip(
                selected = selected,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    sliderFps = preset
                    onTargetFpsChange(preset)
                },
                label = { Text("${preset.toInt()}") },
                modifier = Modifier.testTag("fps_chip_${preset.toInt()}"),
            )
        }
    }

    Slider(
        value = sliderFps,
        onValueChange = { sliderFps = it.roundToInt().toFloat() },
        onValueChangeFinished = { onTargetFpsChange(sliderFps) },
        valueRange = 12f..240f,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("target_fps_slider"),
    )

    Spacer(Modifier.height(10.dp))

    Text("Interpolation profile", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(8.dp))

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = 2,
    ) {
        ModelProfile.entries.forEach { profile ->
            val selected = uiState.modelProfile == profile
            OutlinedCard(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onModelProfileChange(profile)
                },
                colors = CardDefaults.outlinedCardColors(
                    containerColor = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                ),
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("profile_card_${profile.name.lowercase()}"),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = profile.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = profile.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // Motion flow scale selector
    Text("Motion flow scale", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth(),
    ) {
        FlowScale.entries.forEachIndexed { idx, scale ->
            SegmentedButton(
                selected = uiState.flowScale == scale,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onFlowScaleChange(scale)
                },
                shape = SegmentedButtonDefaults.itemShape(
                    index = idx,
                    count = FlowScale.entries.size,
                ),
                modifier = Modifier.testTag("flow_scale_${scale.name.lowercase()}"),
            ) {
                Text(
                    text = scale.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    Text(
        text = uiState.flowScale.description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )

    Spacer(Modifier.height(12.dp))

    // Static frame skip toggle and sensitivity threshold
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Skip static frames", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "Copies repeated frames straight to the encoder without running optical flow.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = uiState.staticSkipEnabled,
            onCheckedChange = onStaticSkipEnabledChange,
            modifier = Modifier.testTag("static_skip_switch"),
        )
    }

    AnimatedVisibility(visible = uiState.staticSkipEnabled) {
        Column(modifier = Modifier.padding(top = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Static threshold (luma MAD)", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = "${"%.1f".format(sliderStaticThreshold * 100f)}%",
                    style = TabularMonoStyle,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = sliderStaticThreshold,
                onValueChange = { sliderStaticThreshold = it },
                onValueChangeFinished = { onStaticSkipThresholdChange(sliderStaticThreshold) },
                valueRange = 0.002f..0.030f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("static_skip_slider"),
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    // Scene cut protection
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Scene-cut duplication", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "Duplicates the frame instead of morphing across shot transitions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = uiState.sceneCutEnabled,
            onCheckedChange = onSceneCutEnabledChange,
            modifier = Modifier.testTag("scene_cut_switch"),
        )
    }

    AnimatedVisibility(visible = uiState.sceneCutEnabled) {
        Column(modifier = Modifier.padding(top = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Cut threshold (luma SAD)", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = "${(sliderCutThreshold * 100).roundToInt()}%",
                    style = TabularMonoStyle,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Slider(
                value = sliderCutThreshold,
                onValueChange = { sliderCutThreshold = it },
                onValueChangeFinished = { onSceneCutThresholdChange(sliderCutThreshold) },
                valueRange = 0.10f..0.60f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("scene_cut_slider"),
            )
        }
    }

    Spacer(Modifier.height(6.dp))

    OutlinedButton(
        onClick = { showAdvancedEncoder = !showAdvancedEncoder },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("encoder_options_toggle"),
    ) {
        Icon(
            imageVector = Icons.Outlined.Tune,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(if (showAdvancedEncoder) "Hide output encoding options" else "Output resolution, bitrate, and audio")
    }

    AnimatedVisibility(visible = showAdvancedEncoder) {
        Column(modifier = Modifier.padding(top = 12.dp)) {
            Text("Max output resolution", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ResolutionPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = uiState.resolutionPreset == preset,
                        onClick = { onResolutionPresetChange(preset) },
                        label = { Text(preset.label) },
                        modifier = Modifier.testTag("res_chip_${preset.name.lowercase()}"),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Video bitrate", style = MaterialTheme.typography.labelLarge)
                Text("$sliderBitrate Mbps", style = TabularMonoStyle)
            }
            Slider(
                value = sliderBitrate.toFloat(),
                onValueChange = { sliderBitrate = it.roundToInt() },
                onValueChangeFinished = { onBitrateChange(sliderBitrate) },
                valueRange = 4f..50f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bitrate_slider"),
            )

            if (metadata.hasAudio) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Keep original audio track", style = MaterialTheme.typography.titleSmall)
                    Switch(
                        checked = uiState.preserveAudio,
                        onCheckedChange = onPreserveAudioChange,
                        modifier = Modifier.testTag("audio_passthrough_switch"),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    val activeConfig = uiState.activeConfig
    if (activeConfig != null) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "${activeConfig.estimatedOutputFrames} output frames",
                        style = TabularMonoStyle,
                    )
                    Text(
                        text = "Span ${VideoInspector.formatTimecode(activeConfig.trimmedDurationMs)} · ~${"%.1f".format(activeConfig.estimatedSizeMb)} MB",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Outlined.AutoAwesomeMotion,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    Button(
        onClick = onStartRender,
        enabled = !isRenderBusy && activeConfig != null,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .testTag("render_video_button"),
    ) {
        Icon(
            imageVector = Icons.Outlined.SlowMotionVideo,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (isRenderBusy) "Render in progress..." else stringResource(R.string.action_render_video)
        )
    }
}
