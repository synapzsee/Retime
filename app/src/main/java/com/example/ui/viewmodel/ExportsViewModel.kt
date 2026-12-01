package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.ExportRecordEntity
import com.example.data.repository.ExportRepository
import com.example.model.RenderProgressState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ExportsViewModel(
    private val exportRepository: ExportRepository,
) : ViewModel() {

    val records: StateFlow<List<ExportRecordEntity>> = exportRepository.exportRecords.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = emptyList(),
    )

    val renderState: StateFlow<RenderProgressState> = exportRepository.renderState

    fun cancelActiveRender() {
        exportRepository.requestCancel()
    }

    fun dismissCompletedOrError() {
        exportRepository.dismissCompletedOrErrorState()
    }

    fun deleteRecord(record: ExportRecordEntity, deleteGalleryFile: Boolean) {
        viewModelScope.launch {
            exportRepository.deleteRecord(record, deleteGalleryFile)
        }
    }

    class Factory(
        private val exportRepository: ExportRepository,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ExportsViewModel(exportRepository) as T
        }
    }
}
