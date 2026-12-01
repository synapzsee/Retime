package com.example.data.repository

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.data.local.ExportRecordDao
import com.example.data.local.ExportRecordEntity
import com.example.model.AppErrorEvent
import com.example.model.RenderProgressState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

class ExportRepository(
    private val context: Context,
    private val dao: ExportRecordDao,
) {
    val exportRecords: Flow<List<ExportRecordEntity>> = dao.observeAll()

    private val _renderState = MutableStateFlow<RenderProgressState>(RenderProgressState.Idle)
    val renderState: StateFlow<RenderProgressState> = _renderState.asStateFlow()

    private val _activeError = MutableStateFlow<AppErrorEvent?>(null)
    val activeError: StateFlow<AppErrorEvent?> = _activeError.asStateFlow()

    private val cancelRequested = AtomicBoolean(false)

    fun updateRenderState(state: RenderProgressState) {
        _renderState.value = state
    }

    fun reportError(event: AppErrorEvent) {
        _activeError.value = event
    }

    fun dismissActiveError() {
        _activeError.value = null
    }

    fun resetCancelFlag() {
        cancelRequested.set(false)
    }

    fun requestCancel() {
        cancelRequested.set(true)
    }

    fun isCancelRequested(): Boolean = cancelRequested.get()

    fun dismissCompletedOrErrorState() {
        val current = _renderState.value
        if (current !is RenderProgressState.Preparing && current !is RenderProgressState.Rendering) {
            _renderState.value = RenderProgressState.Idle
        }
    }

    suspend fun saveRecord(record: ExportRecordEntity): Long = dao.insert(record)

    suspend fun deleteRecord(record: ExportRecordEntity, deleteGalleryFile: Boolean) {
        if (deleteGalleryFile) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val uri = Uri.parse(record.outputUriString)
                    context.contentResolver.delete(uri, null, null)
                }
            }
        }
        dao.deleteById(record.id)
    }

    suspend fun publishVideoToGallery(sourceFile: File, displayTitle: String): Uri =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val safeName = displayTitle
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .trim('_')
                .ifBlank { "retime_export" }
            val fileName = "${safeName}_${System.currentTimeMillis()}.mp4"

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/Retime",
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }

            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }

            val itemUri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create MediaStore video entry.")

            try {
                resolver.openOutputStream(itemUri)?.use { outStream ->
                    FileInputStream(sourceFile).use { inStream ->
                        inStream.copyTo(outStream, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("Could not open MediaStore output stream.")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val readyValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, readyValues, null, null)
                }
                itemUri
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        }

    fun clearPreviewCache(): Long {
        var bytesFreed = 0L
        val previewDir = File(context.cacheDir, "retime_previews")
        if (previewDir.exists()) {
            previewDir.listFiles()?.forEach { file ->
                bytesFreed += file.length()
                file.delete()
            }
        }
        val tempDir = File(context.cacheDir, "retime_render_tmp")
        if (tempDir.exists()) {
            tempDir.listFiles()?.forEach { file ->
                bytesFreed += file.length()
                file.delete()
            }
        }
        return bytesFreed
    }

    fun previewCacheSizeBytes(): Long {
        var total = 0L
        File(context.cacheDir, "retime_previews").listFiles()?.forEach { total += it.length() }
        File(context.cacheDir, "retime_render_tmp").listFiles()?.forEach { total += it.length() }
        return total
    }
}
