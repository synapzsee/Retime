package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.ExportRecordEntity
import com.example.engine.VideoInspector
import com.example.model.RenderProgressState
import com.example.ui.theme.TabularMonoStyle
import java.text.DateFormat
import java.util.Date

@Composable
fun ExportsScreen(
    records: List<ExportRecordEntity>,
    renderState: RenderProgressState,
    onCancelRender: () -> Unit,
    onRetryLowerResolution: () -> Unit,
    onViewErrorLog: (RenderProgressState.Failed) -> Unit,
    onDismissRenderStatus: () -> Unit,
    onWatchRecord: (ExportRecordEntity) -> Unit,
    onShareUri: (Uri) -> Unit,
    onDeleteRecord: (ExportRecordEntity, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var pendingDelete by remember { mutableStateOf<ExportRecordEntity?>(null) }
    var alsoDeleteFromGallery by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (records.isEmpty() && renderState is RenderProgressState.Idle) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 420.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.size(56.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.exports_empty_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.exports_empty_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "active_render_card") {
                    when (renderState) {
                        is RenderProgressState.Preparing -> {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text(
                                        text = "Starting GPU pipeline for ${renderState.title}",
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                        is RenderProgressState.Rendering -> {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("active_render_card"),
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = renderState.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "${(renderState.progressFraction * 100).toInt()}%",
                                            style = TabularMonoStyle,
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    LinearProgressIndicator(
                                        progress = { renderState.progressFraction },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    val etaSec = (renderState.etaMs / 1000L).coerceAtLeast(0L)
                                    Text(
                                        text = "Frame ${renderState.currentFrame}/${renderState.totalFrames} · ${"%.1f".format(renderState.processedFps)} fps · ${etaSec}s left · ${renderState.activeFlowScale.shortLabel}",
                                        style = TabularMonoStyle,
                                    )
                                    if (renderState.staticFramesSkipped > 0 || renderState.sceneCutsDetected > 0) {
                                        val skipSummary = buildList {
                                            if (renderState.staticFramesSkipped > 0) {
                                                add("${renderState.staticFramesSkipped} static skipped")
                                            }
                                            if (renderState.sceneCutsDetected > 0) {
                                                add("${renderState.sceneCutsDetected} cut(s) preserved")
                                            }
                                        }.joinToString(" · ")
                                        Text(
                                            text = skipSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        OutlinedButton(
                                            onClick = onCancelRender,
                                            modifier = Modifier.testTag("cancel_render_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Cancel,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.action_cancel_render))
                                        }
                                    }
                                }
                            }
                        }
                        is RenderProgressState.Failed -> {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text(
                                        text = "Render failed: ${renderState.title}",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = renderState.reason,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilledTonalButton(
                                            onClick = { onViewErrorLog(renderState) },
                                            modifier = Modifier.testTag("view_error_log_button"),
                                        ) {
                                            Text("View & copy log")
                                        }
                                        if (renderState.suggestLowerResolution) {
                                            Button(onClick = onRetryLowerResolution) {
                                                Text("Lower res")
                                            }
                                        }
                                        TextButton(onClick = onDismissRenderStatus) {
                                            Text("Dismiss")
                                        }
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }

                items(records, key = { it.id }) { record ->
                    ExportHistoryCard(
                        record = record,
                        onWatch = { onWatchRecord(record) },
                        onShare = { onShareUri(Uri.parse(record.outputUriString)) },
                        onDelete = {
                            alsoDeleteFromGallery = false
                            pendingDelete = record
                        },
                    )
                }
            }
        }
    }

    val recordToDelete = pendingDelete
    if (recordToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Remove export record?") },
            text = {
                Column {
                    Text(
                        text = recordToDelete.title,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = alsoDeleteFromGallery,
                            onCheckedChange = { alsoDeleteFromGallery = it },
                        )
                        Text(
                            text = "Also delete video file from Movies/Retime",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteRecord(recordToDelete, alsoDeleteFromGallery)
                        pendingDelete = null
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Keep")
                }
            },
        )
    }
}

@Composable
private fun ExportHistoryCard(
    record: ExportRecordEntity,
    onWatch: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val sizeMb = record.fileSizeBytes / (1024f * 1024f)
    val dateText = remember(record.createdAtEpochMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(record.createdAtEpochMs))
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_card_${record.id}"),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = "${VideoInspector.formatFps(record.sourceFps)} -> ${VideoInspector.formatFps(record.targetFps)} fps",
                        style = TabularMonoStyle,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = "${record.width}x${record.height} · ${VideoInspector.formatTimecode(record.durationMs)} · ${"%.1f".format(sizeMb)} MB · ${record.modelProfile}",
                style = TabularMonoStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = buildString {
                    append("Render ${record.renderDurationMs / 1000L}s · ${record.flowScaleLabel}")
                    if (record.staticFramesSkipped > 0) {
                        append(" · Static skipped: ${record.staticFramesSkipped}")
                    }
                    if (record.sceneCutsSkipped > 0) {
                        append(" · Cuts: ${record.sceneCutsSkipped}")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onWatch,
                    modifier = Modifier.testTag("watch_export_${record.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_watch))
                }
                OutlinedButton(
                    onClick = onShare,
                    modifier = Modifier.testTag("share_export_${record.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_share))
                }
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_export_${record.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
