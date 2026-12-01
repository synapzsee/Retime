package com.example.ui.components

import android.net.Uri
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.remember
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
import androidx.media3.exoplayer.ExoPlayer
import com.example.engine.VideoInspector
import com.example.model.PreviewViewMode
import kotlinx.coroutines.delay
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
    playheadMs: Long,
    isPlaying: Boolean,
    splitFraction: Float,
    viewMode: PreviewViewMode,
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
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 1f
        }
    }
    val previewPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            basePlayer.release()
            previewPlayer.release()
        }
    }

    LaunchedEffect(sourceUri, previewClipUri, previewWindowStartMs, previewWindowEndMs) {
        basePlayer.setMediaItem(MediaItem.fromUri(sourceUri))
        basePlayer.prepare()
        if (previewClipUri != null) {
            previewPlayer.setMediaItem(MediaItem.fromUri(previewClipUri))
            previewPlayer.prepare()
            basePlayer.seekTo(previewWindowStartMs)
            previewPlayer.seekTo(0L)
        } else {
            previewPlayer.stop()
            previewPlayer.clearMediaItems()
            basePlayer.seekTo(trimStartMs)
        }
    }

    LaunchedEffect(isPlaying, previewClipUri) {
        basePlayer.playWhenReady = isPlaying
        if (previewClipUri != null) {
            previewPlayer.playWhenReady = isPlaying
        } else {
            previewPlayer.playWhenReady = false
        }
    }

    LaunchedEffect(playheadMs, isPlaying, previewClipUri) {
        if (!isPlaying) {
            if (previewClipUri != null) {
                val localOffset = (playheadMs - previewWindowStartMs)
                    .coerceIn(0L, (previewWindowEndMs - previewWindowStartMs).coerceAtLeast(0L))
                if (abs(previewPlayer.currentPosition - localOffset) > 80L) {
                    previewPlayer.seekTo(localOffset)
                }
            }
            if (abs(basePlayer.currentPosition - playheadMs) > 80L) {
                basePlayer.seekTo(playheadMs)
            }
        }
    }

    LaunchedEffect(isPlaying, trimStartMs, trimEndMs, previewClipUri, previewWindowStartMs, previewWindowEndMs) {
        while (isPlaying) {
            if (previewClipUri != null) {
                val span = (previewWindowEndMs - previewWindowStartMs).coerceAtLeast(200L)
                val pos = basePlayer.currentPosition
                if (pos < previewWindowStartMs || pos >= previewWindowEndMs) {
                    basePlayer.seekTo(previewWindowStartMs)
                    previewPlayer.seekTo(0L)
                } else {
                    val expectedPreview = (pos - previewWindowStartMs).coerceIn(0L, span)
                    if (abs(previewPlayer.currentPosition - expectedPreview) > 100L) {
                        previewPlayer.seekTo(expectedPreview)
                    }
                    onPlayheadTick(pos)
                }
            } else {
                val pos = basePlayer.currentPosition
                if (pos < trimStartMs || pos >= trimEndMs) {
                    basePlayer.seekTo(trimStartMs)
                    onPlayheadTick(trimStartMs)
                } else {
                    onPlayheadTick(pos)
                }
            }
            delay(40L)
        }
    }

    val animatedSplit by animateFloatAsState(
        targetValue = splitFraction,
        animationSpec = spring(stiffness = 450f, dampingRatio = 0.85f),
        label = "split_divider",
    )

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
            PreviewViewMode.SPLIT -> animatedSplit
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

        // Interpolated Overlay Layer (real 2s GPU sample if generated, otherwise synced mirror)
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
                    // When sample is not yet rendered, subtly tint right half to preview split bounds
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
            val dividerX = (animatedSplit * widthPx).roundToInt()
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(48.dp)
                    .offset { IntOffset(dividerX - (24.dp.roundToPx()), 0) }
                    .testTag("split_divider_handle")
                    .pointerInput(widthPx) {
                        detectHorizontalDragGestures { change, dragAmount ->
                            change.consume()
                            val next = splitFraction + (dragAmount / widthPx)
                            onSplitChange(next)
                        }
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

        // Center-bottom Play / Stop button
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
                contentDescription = if (isPlaying) "Stop preview" else "Play preview",
            )
        }
    }
}
