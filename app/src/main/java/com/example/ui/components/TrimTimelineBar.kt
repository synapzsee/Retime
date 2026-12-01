package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.engine.VideoInspector
import com.example.ui.theme.TabularMonoStyle
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

private enum class DragTarget {
    NONE,
    START_TRIM,
    END_TRIM,
    PLAYHEAD,
}

@Composable
fun TrimTimelineBar(
    durationMs: Long,
    trimStartMs: Long,
    trimEndMs: Long,
    playheadMsFlow: StateFlow<Long>,
    sceneCutsMs: List<Long>,
    onTrimChange: (Long, Long) -> Unit,
    onPlayheadScrub: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val safeDuration = durationMs.coerceAtLeast(100L)
    var barWidthPx by remember { mutableIntStateOf(1) }

    var activeDrag by remember { mutableStateOf(DragTarget.NONE) }
    var dragStartMs by remember(trimStartMs) { mutableLongStateOf(trimStartMs) }
    var dragEndMs by remember(trimEndMs) { mutableLongStateOf(trimEndMs) }

    val displayStartMs = if (activeDrag == DragTarget.START_TRIM) dragStartMs else trimStartMs
    val displayEndMs = if (activeDrag == DragTarget.END_TRIM) dragEndMs else trimEndMs

    val latestTrimStart by rememberUpdatedState(displayStartMs)
    val latestTrimEnd by rememberUpdatedState(displayEndMs)
    val latestOnTrimChange by rememberUpdatedState(onTrimChange)
    val latestOnPlayheadScrub by rememberUpdatedState(onPlayheadScrub)

    val trackBg = MaterialTheme.colorScheme.surfaceVariant
    val activeTrackColor = MaterialTheme.colorScheme.primary
    val handleColor = MaterialTheme.colorScheme.primary
    val playheadColor = MaterialTheme.colorScheme.onSurface
    val cutColor = MaterialTheme.colorScheme.tertiary

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "IN ${VideoInspector.formatTimecode(displayStartMs)}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PlayheadTimecodeLabel(playheadMsFlow = playheadMsFlow)
            Text(
                text = "OUT ${VideoInspector.formatTimecode(displayEndMs)}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val playheadMs by playheadMsFlow.collectAsStateWithLifecycle()

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("trim_timeline_bar")
                .onSizeChanged { barWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(safeDuration) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                        val tappedMs = (frac * safeDuration).toLong()
                        latestOnPlayheadScrub(tappedMs.coerceIn(latestTrimStart, latestTrimEnd))
                    }
                }
                .pointerInput(safeDuration) {
                    detectHorizontalDragGestures(
                        onDragStart = { startOffset ->
                            val currentStart = latestTrimStart
                            val currentEnd = latestTrimEnd
                            dragStartMs = currentStart
                            dragEndMs = currentEnd

                            val startX = (currentStart.toFloat() / safeDuration) * barWidthPx
                            val endX = (currentEnd.toFloat() / safeDuration) * barWidthPx
                            val tapX = startOffset.x
                            val distStart = abs(tapX - startX)
                            val distEnd = abs(tapX - endX)
                            val hitSlopPx = 36.dp.toPx()

                            activeDrag = when {
                                distStart <= hitSlopPx && distStart <= distEnd -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    DragTarget.START_TRIM
                                }
                                distEnd <= hitSlopPx -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    DragTarget.END_TRIM
                                }
                                else -> DragTarget.PLAYHEAD
                            }
                        },
                        onDragEnd = {
                            if (activeDrag == DragTarget.START_TRIM || activeDrag == DragTarget.END_TRIM) {
                                latestOnTrimChange(dragStartMs, dragEndMs)
                            }
                            activeDrag = DragTarget.NONE
                        },
                        onDragCancel = {
                            activeDrag = DragTarget.NONE
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val deltaMs = ((dragAmount / barWidthPx.toFloat()) * safeDuration).toLong()
                            when (activeDrag) {
                                DragTarget.START_TRIM -> {
                                    val nextStart = (dragStartMs + deltaMs)
                                        .coerceIn(0L, (dragEndMs - 250L).coerceAtLeast(0L))
                                    dragStartMs = nextStart
                                    latestOnTrimChange(nextStart, dragEndMs)
                                }
                                DragTarget.END_TRIM -> {
                                    val nextEnd = (dragEndMs + deltaMs)
                                        .coerceIn((dragStartMs + 250L).coerceAtMost(safeDuration), safeDuration)
                                    dragEndMs = nextEnd
                                    latestOnTrimChange(dragStartMs, nextEnd)
                                }
                                DragTarget.PLAYHEAD -> {
                                    val frac = (change.position.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                                    val targetMs = (frac * safeDuration).toLong()
                                        .coerceIn(latestTrimStart, latestTrimEnd)
                                    latestOnPlayheadScrub(targetMs)
                                }
                                DragTarget.NONE -> Unit
                            }
                        },
                    )
                },
        ) {
            val w = size.width
            val h = size.height
            val trackH = 8.dp.toPx()
            val trackTop = (h - trackH) / 2f

            // Background full track
            drawRoundRect(
                color = trackBg,
                topLeft = Offset(0f, trackTop),
                size = Size(w, trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
            )

            val startX = (displayStartMs.toFloat() / safeDuration) * w
            val endX = (displayEndMs.toFloat() / safeDuration) * w

            // Active trimmed segment
            drawRoundRect(
                color = activeTrackColor.copy(alpha = 0.35f),
                topLeft = Offset(startX, trackTop),
                size = Size((endX - startX).coerceAtLeast(4f), trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
            )

            // Scene cut amber ticks
            sceneCutsMs.forEach { cutMs ->
                val cx = (cutMs.toFloat() / safeDuration) * w
                drawLine(
                    color = cutColor,
                    start = Offset(cx, trackTop - 7.dp.toPx()),
                    end = Offset(cx, trackTop + trackH + 7.dp.toPx()),
                    strokeWidth = 2.5.dp.toPx(),
                )
            }

            // Trim handles
            val handleRadius = 8.dp.toPx()
            drawCircle(
                color = handleColor,
                radius = handleRadius,
                center = Offset(startX, h / 2f),
            )
            drawCircle(
                color = handleColor,
                radius = handleRadius,
                center = Offset(endX, h / 2f),
            )

            // Playhead needle
            val playX = (playheadMs.toFloat() / safeDuration) * w
            drawLine(
                color = playheadColor,
                start = Offset(playX, trackTop - 10.dp.toPx()),
                end = Offset(playX, trackTop + trackH + 10.dp.toPx()),
                strokeWidth = 2.5.dp.toPx(),
            )
        }
    }
}

@Composable
private fun PlayheadTimecodeLabel(playheadMsFlow: StateFlow<Long>) {
    val playheadMs by playheadMsFlow.collectAsStateWithLifecycle()
    Text(
        text = VideoInspector.formatTimecode(playheadMs),
        style = TabularMonoStyle,
        color = MaterialTheme.colorScheme.primary,
    )
}
