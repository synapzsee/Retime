package com.example.ui.components

import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.example.engine.VideoInspector
import com.example.model.PreviewViewMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlin.math.abs
import kotlin.math.roundToInt

private class HorizontalFractionClipShape(
    private val startFraction: Float,
    private val endFraction: Float,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val left = (size.width * startFraction.coerceIn(0f, 1f))
        val right = (size.width * endFraction.coerceIn(0f, 1f)).coerceAtLeast(left)
        return Outline.Rectangle(Rect(left, 0f, right, size.height))
    }
}

@OptIn(UnstableApi::class)
@Composable
fun SplitPreviewPlayer(
    sourceUri: Uri,
    previewClipUri: Uri?,
    previewWindowStartMs: Long,
    previewWindowEndMs: Long,
    displayWidth: Int,
    displayHeight: Int,
    sourceFps: Float,
    targetFps: Float,
    trimStartMs: Long,
    trimEndMs: Long,
    isPlaying: Boolean,
    splitFraction: Float,
    viewMode: PreviewViewMode,
    seekRequests: SharedFlow<Long>,
    onSplitChange: (Float) -> Unit,
    onTogglePlay: () -> Unit,
    onPlayheadTick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val aspectRatio = remember(displayWidth, displayHeight) {
        if (displayWidth > 0 && displayHeight > 0) {
            (displayWidth.toFloat() / displayHeight.toFloat()).coerceIn(0.5f, 2.4f)
        } else {
            16f / 9f
        }
    }

    val basePlayer = remember {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_500, 3_000, 300, 800)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                volume = 1f
            }
    }
    val previewPlayer = remember {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_000, 2_500, 250, 500)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                volume = 0f
            }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                basePlayer.stop()
                basePlayer.clearVideoSurface()
                basePlayer.release()
            }
            runCatching {
                previewPlayer.stop()
                previewPlayer.clearVideoSurface()
                previewPlayer.release()
            }
        }
    }

    // Prepare base source video only when sourceUri changes
    LaunchedEffect(sourceUri) {
        basePlayer.setMediaItem(MediaItem.fromUri(sourceUri))
        basePlayer.prepare()
    }

    // Prepare 2s interpolated sample only when previewClipUri changes
    LaunchedEffect(previewClipUri, previewWindowStartMs) {
        if (previewClipUri != null) {
            previewPlayer.setMediaItem(MediaItem.fromUri(previewClipUri))
            previewPlayer.prepare()
            basePlayer.seekTo(previewWindowStartMs)
            previewPlayer.seekTo(0L)
        } else {
            previewPlayer.playWhenReady = false
            previewPlayer.stop()
            previewPlayer.clearMediaItems()
        }
    }

    LaunchedEffect(isPlaying, previewClipUri) {
        basePlayer.playWhenReady = isPlaying
        previewPlayer.playWhenReady = isPlaying && previewClipUri != null
    }

    // Only seek ExoPlayer on explicit scrub/trim actions, never on playback ticks
    val latestPreviewUri by rememberUpdatedState(previewClipUri)
    val latestWindowStart by rememberUpdatedState(previewWindowStartMs)
    val latestWindowEnd by rememberUpdatedState(previewWindowEndMs)
    LaunchedEffect(seekRequests) {
        seekRequests.collect { targetMs ->
            basePlayer.seekTo(targetMs)
            if (latestPreviewUri != null) {
                val localOffset = (targetMs - latestWindowStart)
                    .coerceIn(0L, (latestWindowEnd - latestWindowStart).coerceAtLeast(0L))
                previewPlayer.seekTo(localOffset)
            }
        }
    }

    val latestTrimStart by rememberUpdatedState(trimStartMs)
    val latestTrimEnd by rememberUpdatedState(trimEndMs)
    val latestOnPlayheadTick by rememberUpdatedState(onPlayheadTick)
    LaunchedEffect(isPlaying, previewClipUri, previewWindowStartMs, previewWindowEndMs) {
        while (isPlaying) {
            if (previewClipUri != null) {
                val span = (previewWindowEndMs - previewWindowStartMs).coerceAtLeast(200L)
                val pos = basePlayer.currentPosition
                if (pos < previewWindowStartMs || pos >= previewWindowEndMs) {
                    basePlayer.seekTo(previewWindowStartMs)
                    previewPlayer.seekTo(0L)
                    latestOnPlayheadTick(previewWindowStartMs)
                } else {
                    val expectedPreview = (pos - previewWindowStartMs).coerceIn(0L, span)
                    if (abs(previewPlayer.currentPosition - expectedPreview) > 120L) {
                        previewPlayer.seekTo(expectedPreview)
                    }
                    latestOnPlayheadTick(pos)
                }
            } else {
                val pos = basePlayer.currentPosition
                val tStart = latestTrimStart
                val tEnd = latestTrimEnd
                if (pos < tStart || pos >= tEnd) {
                    basePlayer.seekTo(tStart)
                    latestOnPlayheadTick(tStart)
                } else {
                    latestOnPlayheadTick(pos)
                }
            }
            delay(100L)
        }
    }

    var isDraggingSplit by remember { mutableStateOf(false) }
    var dragSplit by remember { mutableFloatStateOf(splitFraction) }
    val activeSplit = if (isDraggingSplit) dragSplit else splitFraction
    val latestSplit by rememberUpdatedState(activeSplit)
    val latestOnSplitChange by rememberUpdatedState(onSplitChange)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black)
            .aspectRatio(aspectRatio)
            .clipToBounds(),
    ) {
        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }.coerceAtLeast(1f)
        val rightClipStart = when (viewMode) {
            PreviewViewMode.SPLIT -> activeSplit
            PreviewViewMode.ORIGINAL -> 1f
            PreviewViewMode.INTERPOLATED -> 0f
        }

        // Base Original Layer
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also { tv ->
                    basePlayer.setVideoTextureView(tv)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Interpolated Overlay Layer
        if (rightClipStart < 1f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        clip = true
                        shape = HorizontalFractionClipShape(rightClipStart, 1f)
                    },
            ) {
                if (previewClipUri != null) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).also { tv ->
                                previewPlayer.setVideoTextureView(tv)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)),
                    )
                }
            }
        }

        // Top badges showing Original FPS vs Target FPS
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (viewMode != PreviewViewMode.INTERPOLATED) {
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = "ORIG ${VideoInspector.formatFps(sourceFps)} fps",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            } else {
                Box(Modifier.width(1.dp))
            }

            if (viewMode != PreviewViewMode.ORIGINAL) {
                Surface(
                    color = if (previewClipUri != null) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.90f)
                    } else {
                        Color.Black.copy(alpha = 0.65f)
                    },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = if (previewClipUri != null) {
                            "GPU ${VideoInspector.formatFps(targetFps)} fps"
                        } else {
                            "TARGET ${VideoInspector.formatFps(targetFps)} fps"
                        },
                        color = if (previewClipUri != null) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            Color.White
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Draggable vertical divider in SPLIT mode
        if (viewMode == PreviewViewMode.SPLIT) {
            val dividerX = (activeSplit * widthPx).roundToInt()
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(48.dp)
                    .offset { IntOffset(dividerX - (24.dp.roundToPx()), 0) }
                    .testTag("split_divider_handle")
                    .pointerInput(widthPx) {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragSplit = latestSplit
                                isDraggingSplit = true
                            },
                            onDragEnd = {
                                isDraggingSplit = false
                                latestOnSplitChange(dragSplit)
                            },
                            onDragCancel = {
                                isDraggingSplit = false
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val next = (dragSplit + (dragAmount / widthPx)).coerceIn(0.05f, 0.95f)
                                dragSplit = next
                                latestOnSplitChange(next)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(Color.White.copy(alpha = 0.9f)),
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 4.dp,
                    modifier = Modifier.size(32.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.DragHandle,
                            contentDescription = "Drag split comparison line",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // Bottom-left Play / Pause button
        FilledIconButton(
            onClick = onTogglePlay,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp)
                .size(48.dp)
                .testTag("preview_play_button"),
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (isPlaying) "Pause preview" else "Play preview",
            )
        }
    }
}
