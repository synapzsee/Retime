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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import com.example.engine.VideoInspector
import com.example.ui.theme.TabularMonoStyle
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
    playheadMs: Long,
    sceneCutsMs: List<Long>,
    onTrimChange: (Long, Long) -> Unit,
    onPlayheadScrub: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val safeDuration = durationMs.coerceAtLeast(100L)
    var barWidthPx by remember { mutableIntStateOf(1) }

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
                text = "IN ${VideoInspector.formatTimecode(trimStartMs)}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = VideoInspector.formatTimecode(playheadMs),
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "OUT ${VideoInspector.formatTimecode(trimEndMs)}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("trim_timeline_bar")
                .onSizeChanged { barWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(safeDuration, trimStartMs, trimEndMs) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                        val tappedMs = (frac * safeDuration).toLong()
                        onPlayheadScrub(tappedMs.coerceIn(trimStartMs, trimEndMs))
                    }
                }
                .pointerInput(safeDuration, trimStartMs, trimEndMs) {
                    var activeDrag = DragTarget.NONE
                    detectHorizontalDragGestures(
                        onDragStart = { startOffset ->
                            val startX = (trimStartMs.toFloat() / safeDuration) * barWidthPx
                            val endX = (trimEndMs.toFloat() / safeDuration) * barWidthPx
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
                        onDragEnd = { activeDrag = DragTarget.NONE },
                        onDragCancel = { activeDrag = DragTarget.NONE },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val deltaMs = ((dragAmount / barWidthPx.toFloat()) * safeDuration).toLong()
                            when (activeDrag) {
                                DragTarget.START_TRIM -> {
                                    val nextStart = (trimStartMs + deltaMs)
                                        .coerceIn(0L, (trimEndMs - 250L).coerceAtLeast(0L))
                                    onTrimChange(nextStart, trimEndMs)
                                }
                                DragTarget.END_TRIM -> {
                                    val nextEnd = (trimEndMs + deltaMs)
                                        .coerceIn((trimStartMs + 250L).coerceAtMost(safeDuration), safeDuration)
                                    onTrimChange(trimStartMs, nextEnd)
                                }
                                DragTarget.PLAYHEAD -> {
                                    val frac = (change.position.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                                    val targetMs = (frac * safeDuration).toLong().coerceIn(trimStartMs, trimEndMs)
                                    onPlayheadScrub(targetMs)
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

            val startX = (trimStartMs.toFloat() / safeDuration) * w
            val endX = (trimEndMs.toFloat() / safeDuration) * w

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
