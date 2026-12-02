package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ExportRecordEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun exportRecordDao(): ExportRecordDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE export_records ADD COLUMN flowScaleLabel TEXT NOT NULL DEFAULT 'Half 0.5x'"
                )
                db.execSQL(
                    "ALTER TABLE export_records ADD COLUMN staticFramesSkipped INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE export_records SET flowScaleLabel = CASE WHEN halfResFlow != 0 THEN 'Half 0.5x' ELSE 'Full 1.0x' END"
                )
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "retime_exports.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
