package com.example.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.RetimeApplication
import com.example.data.local.ExportRecordEntity
import com.example.engine.DiagnosticFormatter
import com.example.engine.VideoInspector
import com.example.model.AppErrorEvent
import com.example.model.FlowScale
import com.example.model.InterpolationConfig
import com.example.model.ModelProfile
import com.example.model.RenderProgressState
import com.example.model.ResolutionPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class InterpolationForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var exportWakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_RENDER -> {
                val repo = (application as RetimeApplication).container.exportRepository
                repo.requestCancel()
                return START_NOT_STICKY
            }
            ACTION_START_RENDER -> {
                val config = extractConfig(intent)
                if (config == null) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startRenderJob(config)
                return START_NOT_STICKY
            }
            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun startRenderJob(config: InterpolationConfig) {
        val container = (application as RetimeApplication).container
        val repo = container.exportRepository
        val interpolator = container.gpuInterpolator

        activeJob?.cancel()
        repo.resetCancelFlag()

        val initialNotification = buildProgressNotification(
            title = config.title,
            text = "Preparing GPU pipeline...",
            progress = 0,
            max = 100,
            indeterminate = true,
        )

        val fgsType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }

        val foregroundStarted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, initialNotification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, initialNotification)
            }
            true
        } catch (t: Throwable) {
            val summary = t.message ?: "Android blocked foreground render start."
            val verbose = DiagnosticFormatter.formatException(
                source = "ForegroundService.startForeground",
                throwable = t,
                config = config,
                extra = mapOf("fgsType" to "0x${Integer.toHexString(fgsType)}"),
            )
            repo.updateRenderState(
                RenderProgressState.Failed(
                    title = config.title,
                    reason = summary,
                    verboseLog = verbose,
                    suggestLowerResolution = false,
                )
            )
            repo.reportError(
                AppErrorEvent(
                    source = "Foreground Service",
                    title = "Render failed: ${config.title}",
                    summary = summary,
                    verboseLog = verbose,
                    suggestLowerResolution = false,
                )
            )
            stopSelf()
            false
        }
        if (!foregroundStarted) return

        val jobId = UUID.randomUUID().toString()
        val tempDir = File(cacheDir, "retime_render_tmp").apply { mkdirs() }
        val tempFile = File(tempDir, "render_${jobId}.mp4")
        acquireExportWakeLock()

        activeJob = serviceScope.launch {
            repo.updateRenderState(RenderProgressState.Preparing(config.title))
            try {
                var lastNotifTimeMs = 0L
                val result = interpolator.interpolate(
                    config = config,
                    outputFile = tempFile,
                    isCancelled = { repo.isCancelRequested() },
                    onProgress = { progress ->
                        repo.updateRenderState(
                            RenderProgressState.Rendering(
                                jobId = jobId,
                                title = config.title,
                                currentFrame = progress.currentFrame,
                                totalFrames = progress.totalFrames,
                                processedFps = progress.processedFps,
                                elapsedMs = progress.elapsedMs,
                                etaMs = progress.etaMs,
                                sceneCutsDetected = progress.sceneCutsDetected,
                                staticFramesSkipped = progress.staticFramesSkipped,
                                activeFlowScale = progress.activeFlowScale,
                            )
                        )
                        val now = System.currentTimeMillis()
                        if (now - lastNotifTimeMs >= 500L || progress.currentFrame == progress.totalFrames) {
                            lastNotifTimeMs = now
                            val pct = ((progress.currentFrame * 100f) / progress.totalFrames.coerceAtLeast(1)).toInt()
                            val etaSec = (progress.etaMs / 1000L).coerceAtLeast(0L)
                            val notif = buildProgressNotification(
                                title = "Rendering ${config.title}",
                                text = "Frame ${progress.currentFrame}/${progress.totalFrames} · ${"%.1f".format(progress.processedFps)} fps · ${etaSec}s left",
                                progress = pct,
                                max = 100,
                                indeterminate = false,
                            )
                            runCatching {
                                val mgr = getSystemService(android.app.NotificationManager::class.java)
                                mgr?.notify(NOTIFICATION_ID, notif)
                            }
                        }
                    },
                )

                val galleryUri = repo.publishVideoToGallery(result.outputFile, config.title)
                val fileSizeBytes = result.outputFile.length()
                val recordId = repo.saveRecord(
                    ExportRecordEntity(
                        title = config.title,
                        outputUriString = galleryUri.toString(),
                        sourceFps = config.sourceFps,
                        targetFps = config.targetFps,
                        width = result.outWidth,
                        height = result.outHeight,
                        durationMs = config.trimmedDurationMs,
                        fileSizeBytes = fileSizeBytes,
                        modelProfile = config.modelProfile.displayName,
                        halfResFlow = result.effectiveFlowScale != FlowScale.FULL,
                        flowScaleLabel = result.effectiveFlowScale.label,
                        sceneCutsSkipped = result.sceneCutsSkipped,
                        staticFramesSkipped = result.staticFramesSkipped,
                        renderDurationMs = result.renderDurationMs,
                    )
                )

                repo.updateRenderState(
                    RenderProgressState.Completed(
                        recordId = recordId,
                        title = config.title,
                        outputUri = galleryUri,
                    )
                )
                postCompletionNotification(
                    title = "Saved ${config.title}",
                    text = "${VideoInspector.formatFps(config.targetFps)} fps · Movies/Retime",
                )
            } catch (_: CancellationException) {
                repo.updateRenderState(RenderProgressState.Cancelled)
            } catch (t: Throwable) {
                val msg = t.message ?: "Hardware encoder could not process this configuration."
                val suggestLower = msg.contains("configure", ignoreCase = true) ||
                    msg.contains("encoder", ignoreCase = true) ||
                    config.resolutionPreset == ResolutionPreset.SOURCE
                val verbose = DiagnosticFormatter.formatException(
                    source = "Background Render",
                    throwable = t,
                    config = config,
                    extra = mapOf("fgsType" to "0x${Integer.toHexString(fgsType)}"),
                )
                repo.updateRenderState(
                    RenderProgressState.Failed(
                        title = config.title,
                        reason = msg,
                        verboseLog = verbose,
                        suggestLowerResolution = suggestLower,
                    )
                )
                repo.reportError(
                    AppErrorEvent(
                        source = "Background Render",
                        title = "Render failed: ${config.title}",
                        summary = msg,
                        verboseLog = verbose,
                        suggestLowerResolution = suggestLower,
                    )
                )
            } finally {
                releaseExportWakeLock()
                runCatching { tempFile.delete() }
                runCatching {
                    ServiceCompat.stopForeground(
                        this@InterpolationForegroundService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                }
                stopSelf()
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val repo = (application as RetimeApplication).container.exportRepository
        repo.requestCancel()
        activeJob?.cancel()
        releaseExportWakeLock()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        releaseExportWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireExportWakeLock() {
        releaseExportWakeLock()
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            exportWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseExportWakeLock() {
        val lock = exportWakeLock ?: return
        exportWakeLock = null
        runCatching {
            if (lock.isHeld) {
                lock.release()
            }
        }
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, InterpolationForegroundService::class.java).apply {
                action = ACTION_CANCEL_RENDER
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, RetimeApplication.RENDER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_retime)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, indeterminate)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel_render),
                cancelIntent,
            )
            .build()
    }

    private fun postCompletionNotification(title: String, text: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, RetimeApplication.RENDER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_retime)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching {
            val mgr = getSystemService(android.app.NotificationManager::class.java)
            mgr?.notify(COMPLETION_NOTIFICATION_ID, notification)
        }
    }

    private fun extractConfig(intent: Intent): InterpolationConfig? {
        val uriString = intent.getStringExtra(EXTRA_SOURCE_URI) ?: return null
        return InterpolationConfig(
            sourceUri = Uri.parse(uriString),
            title = intent.getStringExtra(EXTRA_TITLE) ?: "clip.mp4",
            sourceWidth = intent.getIntExtra(EXTRA_WIDTH, 1280),
            sourceHeight = intent.getIntExtra(EXTRA_HEIGHT, 720),
            rotationDegrees = intent.getIntExtra(EXTRA_ROTATION, 0),
            sourceFps = intent.getFloatExtra(EXTRA_SOURCE_FPS, 30f),
            hasAudio = intent.getBooleanExtra(EXTRA_HAS_AUDIO, false),
            trimStartMs = intent.getLongExtra(EXTRA_TRIM_START, 0L),
            trimEndMs = intent.getLongExtra(EXTRA_TRIM_END, 1000L),
            targetFps = intent.getFloatExtra(EXTRA_TARGET_FPS, 60f),
            modelProfile = ModelProfile.entries.getOrElse(
                intent.getIntExtra(EXTRA_PROFILE_ORD, ModelProfile.V4_25_STUDIO.ordinal)
            ) { ModelProfile.V4_25_STUDIO },
            flowScale = FlowScale.entries.getOrElse(
                intent.getIntExtra(EXTRA_FLOW_SCALE_ORD, FlowScale.HALF.ordinal)
            ) { FlowScale.HALF },
            staticSkipEnabled = intent.getBooleanExtra(EXTRA_STATIC_SKIP_ENABLED, true),
            staticSkipThreshold = intent.getFloatExtra(EXTRA_STATIC_SKIP_THRESHOLD, 0.008f),
            sceneCutEnabled = intent.getBooleanExtra(EXTRA_SCENE_CUT_ENABLED, true),
            sceneCutThreshold = intent.getFloatExtra(EXTRA_SCENE_CUT_THRESHOLD, 0.28f),
            resolutionPreset = ResolutionPreset.entries.getOrElse(
                intent.getIntExtra(EXTRA_RES_PRESET_ORD, ResolutionPreset.SOURCE.ordinal)
            ) { ResolutionPreset.SOURCE },
            bitrateMbps = intent.getIntExtra(EXTRA_BITRATE_MBPS, 16),
            preserveAudio = intent.getBooleanExtra(EXTRA_PRESERVE_AUDIO, true),
        )
    }

    companion object {
        const val ACTION_START_RENDER = "com.example.action.START_RENDER"
        const val ACTION_CANCEL_RENDER = "com.example.action.CANCEL_RENDER"

        private const val EXTRA_SOURCE_URI = "extra_source_uri"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_WIDTH = "extra_width"
        private const val EXTRA_HEIGHT = "extra_height"
        private const val EXTRA_ROTATION = "extra_rotation"
        private const val EXTRA_SOURCE_FPS = "extra_source_fps"
        private const val EXTRA_HAS_AUDIO = "extra_has_audio"
        private const val EXTRA_TRIM_START = "extra_trim_start"
        private const val EXTRA_TRIM_END = "extra_trim_end"
        private const val EXTRA_TARGET_FPS = "extra_target_fps"
        private const val EXTRA_PROFILE_ORD = "extra_profile_ord"
        private const val EXTRA_FLOW_SCALE_ORD = "extra_flow_scale_ord"
        private const val EXTRA_STATIC_SKIP_ENABLED = "extra_static_skip_enabled"
        private const val EXTRA_STATIC_SKIP_THRESHOLD = "extra_static_skip_threshold"
        private const val EXTRA_SCENE_CUT_ENABLED = "extra_scene_cut_enabled"
        private const val EXTRA_SCENE_CUT_THRESHOLD = "extra_scene_cut_threshold"
        private const val EXTRA_RES_PRESET_ORD = "extra_res_preset_ord"
        private const val EXTRA_BITRATE_MBPS = "extra_bitrate_mbps"
        private const val EXTRA_PRESERVE_AUDIO = "extra_preserve_audio"

        private const val NOTIFICATION_ID = 4101
        private const val COMPLETION_NOTIFICATION_ID = 4102
        private const val WAKE_LOCK_TAG = "Retime:ExportWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L

        fun startIntent(context: Context, config: InterpolationConfig): Intent =
            Intent(context, InterpolationForegroundService::class.java).apply {
                action = ACTION_START_RENDER
                putExtra(EXTRA_SOURCE_URI, config.sourceUri.toString())
                putExtra(EXTRA_TITLE, config.title)
                putExtra(EXTRA_WIDTH, config.sourceWidth)
                putExtra(EXTRA_HEIGHT, config.sourceHeight)
                putExtra(EXTRA_ROTATION, config.rotationDegrees)
                putExtra(EXTRA_SOURCE_FPS, config.sourceFps)
                putExtra(EXTRA_HAS_AUDIO, config.hasAudio)
                putExtra(EXTRA_TRIM_START, config.trimStartMs)
                putExtra(EXTRA_TRIM_END, config.trimEndMs)
                putExtra(EXTRA_TARGET_FPS, config.targetFps)
                putExtra(EXTRA_PROFILE_ORD, config.modelProfile.ordinal)
                putExtra(EXTRA_FLOW_SCALE_ORD, config.flowScale.ordinal)
                putExtra(EXTRA_STATIC_SKIP_ENABLED, config.staticSkipEnabled)
                putExtra(EXTRA_STATIC_SKIP_THRESHOLD, config.staticSkipThreshold)
                putExtra(EXTRA_SCENE_CUT_ENABLED, config.sceneCutEnabled)
                putExtra(EXTRA_SCENE_CUT_THRESHOLD, config.sceneCutThreshold)
                putExtra(EXTRA_RES_PRESET_ORD, config.resolutionPreset.ordinal)
                putExtra(EXTRA_BITRATE_MBPS, config.bitrateMbps)
                putExtra(EXTRA_PRESERVE_AUDIO, config.preserveAudio)
            }

        fun cancelIntent(context: Context): Intent =
            Intent(context, InterpolationForegroundService::class.java).apply {
                action = ACTION_CANCEL_RENDER
            }
    }
}
