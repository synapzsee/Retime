package com.example

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.engine.DiagnosticFormatter
import com.example.model.FlowScale
import com.example.model.InterpolationConfig
import com.example.model.ModelProfile
import com.example.model.ResolutionPreset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun readAppNameFromContext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Retime", appName)
    }

    @Test
    fun interpolationConfigEstimatesTrimmedFrames() {
        val config = InterpolationConfig(
            sourceUri = Uri.EMPTY,
            title = "sample.mp4",
            sourceWidth = 1920,
            sourceHeight = 1080,
            rotationDegrees = 0,
            sourceFps = 30f,
            hasAudio = true,
            trimStartMs = 1000L,
            trimEndMs = 3500L,
            targetFps = 72f,
            modelProfile = ModelProfile.V4_25_STUDIO,
            flowScale = FlowScale.TURBO_QUARTER,
            staticSkipEnabled = true,
            staticSkipThreshold = 0.010f,
            sceneCutEnabled = true,
            sceneCutThreshold = 0.28f,
            resolutionPreset = ResolutionPreset.SOURCE,
            bitrateMbps = 16,
            preserveAudio = true,
        )
        assertEquals(2500L, config.trimmedDurationMs)
        assertEquals(180, config.estimatedOutputFrames)
        assertTrue(config.halfResFlow)
    }

    @Test
    fun diagnosticFormatterIncludesStacktraceAndContext() {
        val err = IllegalStateException("MediaCodec encoder configure failed")
        val log = DiagnosticFormatter.formatException(
            source = "Background Render",
            throwable = err,
            extra = mapOf("fgsType" to "0x2000"),
        )
        assertTrue(log.contains("Source: Background Render"))
        assertTrue(log.contains("IllegalStateException"))
        assertTrue(log.contains("MediaCodec encoder configure failed"))
        assertTrue(log.contains("fgsType: 0x2000"))
        assertTrue(log.contains("--- Stacktrace ---"))
    }

    @Test
    fun mediaProcessingServiceTypeIsNonZeroOnAndroid15Plus() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        assertTrue(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING != 0)
    }

    @Test
    fun roomMigration1To2PreservesRecords() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_migration_1_2.db"
        context.deleteDatabase(dbName)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `export_records` (
                                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `title` TEXT NOT NULL,
                                `outputUriString` TEXT NOT NULL,
                                `sourceFps` REAL NOT NULL,
                                `targetFps` REAL NOT NULL,
                                `width` INTEGER NOT NULL,
                                `height` INTEGER NOT NULL,
                                `durationMs` INTEGER NOT NULL,
                                `fileSizeBytes` INTEGER NOT NULL,
                                `modelProfile` TEXT NOT NULL,
                                `halfResFlow` INTEGER NOT NULL,
                                `sceneCutsSkipped` INTEGER NOT NULL,
                                `renderDurationMs` INTEGER NOT NULL,
                                `createdAtEpochMs` INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            INSERT INTO export_records
                            (title, outputUriString, sourceFps, targetFps, width, height, durationMs, fileSizeBytes, modelProfile, halfResFlow, sceneCutsSkipped, renderDurationMs, createdAtEpochMs)
                            VALUES ('clip.mp4', 'content://test/1', 30.0, 60.0, 1920, 1080, 4000, 1024000, 'v4.25', 1, 2, 12000, 1700000000000)
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val rows = roomDb.exportRecordDao().observeAll().first()
            assertEquals(1, rows.size)
            assertEquals("Half 0.5x", rows.first().flowScaleLabel)
            assertEquals(0, rows.first().staticFramesSkipped)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun adpfBoostHelperAndWakeLockPermissionWorkSafely() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = com.example.engine.AdpfBoostSessionHelper(
            context = context,
            targetWorkDurationNanos = com.example.engine.AdpfBoostSessionHelper.targetDurationForFps(120f),
        )
        helper.notifyWorkloadIncrease("test_run")
        helper.reportWorkDuration(8_000_000L)
        helper.close()

        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS,
        )
        assertTrue(
            packageInfo.requestedPermissions?.contains(android.Manifest.permission.WAKE_LOCK) == true
        )
    }
}
