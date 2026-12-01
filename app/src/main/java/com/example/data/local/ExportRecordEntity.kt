package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "export_records")
data class ExportRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val outputUriString: String,
    val sourceFps: Float,
    val targetFps: Float,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val modelProfile: String,
    val halfResFlow: Boolean,
    val sceneCutsSkipped: Int,
    val renderDurationMs: Long,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)
