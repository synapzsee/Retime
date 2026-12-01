package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ExportRecordDao {
    @Query("SELECT * FROM export_records ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<ExportRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: ExportRecordEntity): Long

    @Query("DELETE FROM export_records WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM export_records")
    suspend fun deleteAll()
}
