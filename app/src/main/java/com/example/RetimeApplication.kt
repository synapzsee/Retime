package com.example

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.example.data.local.AppDatabase
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.repository.ExportRepository
import com.example.engine.GpuFrameInterpolator

class AppContainer(application: Application) {
    private val database: AppDatabase by lazy { AppDatabase.getInstance(application) }

    val preferencesRepository: UserPreferencesRepository by lazy {
        UserPreferencesRepository(application)
    }

    val exportRepository: ExportRepository by lazy {
        ExportRepository(application, database.exportRecordDao())
    }

    val gpuInterpolator: GpuFrameInterpolator by lazy {
        GpuFrameInterpolator(application)
    }
}

class RetimeApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        createRenderNotificationChannel()
    }

    private fun createRenderNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                RENDER_CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val RENDER_CHANNEL_ID = "retime_render_channel"
    }
}
