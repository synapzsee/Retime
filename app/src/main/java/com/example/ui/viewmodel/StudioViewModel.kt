package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.repository.ExportRepository
import com.example.engine.AdpfBoostSessionHelper
import com.example.engine.DiagnosticFormatter
import com.example.engine.GpuFrameInterpolator
import com.example.engine.VideoInspector
import com.example.model.AppErrorEvent
import com.example.model.FlowScale
import com.example.model.InterpolationConfig
import com.example.model.ModelProfile
import com.example.model.PreviewViewMode
import com.example.model.RenderProgressState
import com.example.model.ResolutionPreset
import com.example.model.ThemeMode
import com.example.model.VideoMetadata
import com.example.service.InterpolationForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

data class StudioUiState(
    val isLoadingMetadata: Boolean = false,
    val loadError: String? = null,
    val metadata: VideoMetadata? = null,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = 0L,
    val isPlaying: Boolean = false,
    val splitFraction: Float = 0.5f,
    val viewMode: PreviewViewMode = PreviewViewMode.SPLIT,
    val targetFps: Float = 60f,
    val modelProfile: ModelProfile = ModelProfile.V4_25_STUDIO,
    val flowScale: FlowScale = FlowScale.HALF,
    val staticSkipEnabled: Boolean = true,
    val staticSkipThreshold: Float = 0.008f,
    val sceneCutEnabled: Boolean = true,
    val sceneCutThreshold: Float = 0.28f,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.SOURCE,
    val bitrateMbps: Int = 16,
    val preserveAudio: Boolean = true,
    val isScanningCuts: Boolean = false,
    val scanProgress: Float = 0f,
    val detectedCutsMs: List<Long> = emptyList(),
    val hasScannedCuts: Boolean = false,
    val isGeneratingPreview: Boolean = false,
    val previewClipUri: Uri? = null,
    val previewWindowStartMs: Long = 0L,
    val previewWindowEndMs: Long = 0L,
    val previewError: String? = null,
    val cacheSizeBytes: Long = 0L,
) {
    val activeConfig: InterpolationConfig?
        get() {
            val meta = metadata ?: return null
            return InterpolationConfig(
                sourceUri = meta.uri,
                title = meta.displayName,
                sourceWidth = meta.width,
                sourceHeight = meta.height,
                rotationDegrees = meta.rotationDegrees,
                sourceFps = meta.sourceFps,
                hasAudio = meta.hasAudio,
                trimStartMs = trimStartMs,
                trimEndMs = trimEndMs,
                targetFps = targetFps,
                modelProfile = modelProfile,
                flowScale = flowScale,
                staticSkipEnabled = staticSkipEnabled,
                staticSkipThreshold = staticSkipThreshold,
                sceneCutEnabled = sceneCutEnabled,
                sceneCutThreshold = sceneCutThreshold,
                resolutionPreset = resolutionPreset,
                bitrateMbps = bitrateMbps,
                preserveAudio = preserveAudio,
            )
        }
}

class StudioViewModel(
    private val application: Application,
    private val exportRepository: ExportRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val gpuInterpolator: GpuFrameInterpolator,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        StudioUiState(cacheSizeBytes = exportRepository.previewCacheSizeBytes())
    )
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    private val _playheadMs = MutableStateFlow(0L)
    val playheadMs: StateFlow<Long> = _playheadMs.asStateFlow()

    private val _seekRequests = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    val seekRequests: SharedFlow<Long> = _seekRequests.asSharedFlow()

    val renderState: StateFlow<RenderProgressState> = exportRepository.renderState
    val activeError: StateFlow<AppErrorEvent?> = exportRepository.activeError

    val themeMode: StateFlow<ThemeMode> = preferencesRepository.themeMode.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ThemeMode.SYSTEM,
    )

    private var scanJob: Job? = null
    private var previewJob: Job? = null
    private var adpfBoostSession: AdpfBoostSessionHelper? = null

    init {
        viewModelScope.launch {
            exportRepository.renderState.collect { state ->
                when (state) {
                    is RenderProgressState.Preparing,
                    is RenderProgressState.Rendering -> {
                        val session = adpfBoostSession ?: AdpfBoostSessionHelper(
                            context = application,
                            targetWorkDurationNanos = AdpfBoostSessionHelper.DEFAULT_TARGET_WORK_DURATION_NS,
                        ).also { created ->
                            adpfBoostSession = created
                            created.notifyWorkloadIncrease("retime_viewmodel_export")
                        }
                        if (state is RenderProgressState.Rendering) {
                            session.reportWorkDuration(AdpfBoostSessionHelper.DEFAULT_TARGET_WORK_DURATION_NS)
                        }
                    }
                    RenderProgressState.Idle,
                    is RenderProgressState.Completed,
                    RenderProgressState.Cancelled,
                    is RenderProgressState.Failed -> {
                        closeAdpfBoostSession()
                    }
                }
            }
        }
    }

    private fun closeAdpfBoostSession() {
        adpfBoostSession?.close()
        adpfBoostSession = null
    }

    override fun onCleared() {
        closeAdpfBoostSession()
        super.onCleared()
    }

    fun loadVideo(uri: Uri) {
        scanJob?.cancel()
        previewJob?.cancel()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingMetadata = true,
                    loadError = null,
                    isPlaying = false,
                    previewClipUri = null,
                    previewError = null,
                    detectedCutsMs = emptyList(),
                    hasScannedCuts = false,
                )
            }
            _playheadMs.value = 0L
            runCatching {
                VideoInspector.extractMetadata(application, uri)
            }.onSuccess { meta ->
                val defaultTarget = when {
                    meta.sourceFps < 31f -> 60f
                    meta.sourceFps < 61f -> 120f
                    else -> (meta.sourceFps * 2f).coerceAtMost(240f)
                }
                val defaultScale = if (min(meta.width, meta.height) >= 1080) {
                    FlowScale.HALF
                } else {
                    FlowScale.FULL
                }
                _playheadMs.value = 0L
                _uiState.update {
                    it.copy(
                        isLoadingMetadata = false,
                        metadata = meta,
                        trimStartMs = 0L,
                        trimEndMs = meta.durationMs,
                        targetFps = defaultTarget.roundToInt().toFloat(),
                        flowScale = defaultScale,
                        preserveAudio = meta.hasAudio,
                        isPlaying = true,
                    )
                }
            }.onFailure { err ->
                val summary = err.message ?: "Could not read this video file."
                _uiState.update {
                    it.copy(
                        isLoadingMetadata = false,
                        loadError = summary,
                    )
                }
                exportRepository.reportError(
                    AppErrorEvent(
                        source = "Video Inspector",
                        title = "Unable to open video",
                        summary = summary,
                        verboseLog = DiagnosticFormatter.formatException(
                            source = "VideoInspector.extractMetadata",
                            throwable = err,
                            extra = mapOf("uri" to uri.toString()),
                        ),
                    )
                )
            }
        }
    }

    fun updateTrim(startMs: Long, endMs: Long) {
        val state = _uiState.value
        val duration = state.metadata?.durationMs ?: return
        val clampedStart = startMs.coerceIn(0L, (duration - 250L).coerceAtLeast(0L))
        val clampedEnd = endMs.coerceIn((clampedStart + 250L).coerceAtMost(duration), duration)
        val currentPlayhead = _playheadMs.value
        val nextPlayhead = currentPlayhead.coerceIn(clampedStart, clampedEnd)
        if (nextPlayhead != currentPlayhead) {
            _playheadMs.value = nextPlayhead
            _seekRequests.tryEmit(nextPlayhead)
        }
        _uiState.update {
            it.copy(
                trimStartMs = clampedStart,
                trimEndMs = clampedEnd,
                previewClipUri = null,
            )
        }
    }

    fun onPlayheadTick(ms: Long) {
        val state = _uiState.value
        val clamped = ms.coerceIn(state.trimStartMs, state.trimEndMs.coerceAtLeast(state.trimStartMs))
        if (_playheadMs.value != clamped) {
            _playheadMs.value = clamped
        }
    }

    fun scrubPlayhead(ms: Long) {
        val state = _uiState.value
        val clamped = ms.coerceIn(state.trimStartMs, state.trimEndMs.coerceAtLeast(state.trimStartMs))
        _playheadMs.value = clamped
        _seekRequests.tryEmit(clamped)
    }

    fun togglePlay() {
        _uiState.update { it.copy(isPlaying = !it.isPlaying) }
    }

    fun pausePreview() {
        if (_uiState.value.isPlaying) {
            _uiState.update { it.copy(isPlaying = false) }
        }
    }

    fun setPlaying(playing: Boolean) {
        _uiState.update { it.copy(isPlaying = playing) }
    }

    fun setSplitFraction(fraction: Float) {
        _uiState.update { it.copy(splitFraction = fraction.coerceIn(0.05f, 0.95f)) }
    }

    fun setViewMode(mode: PreviewViewMode) {
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun setTargetFps(fps: Float) {
        _uiState.update {
            it.copy(
                targetFps = fps.coerceIn(12f, 240f),
                previewClipUri = null,
            )
        }
    }

    fun setModelProfile(profile: ModelProfile) {
        _uiState.update {
            it.copy(
                modelProfile = profile,
                previewClipUri = null,
            )
        }
    }

    fun setFlowScale(scale: FlowScale) {
        _uiState.update {
            it.copy(
                flowScale = scale,
                previewClipUri = null,
            )
        }
    }

    fun setStaticSkipEnabled(enabled: Boolean) {
        _uiState.update {
            it.copy(
                staticSkipEnabled = enabled,
                previewClipUri = null,
            )
        }
    }

    fun setStaticSkipThreshold(threshold: Float) {
        _uiState.update {
            it.copy(
                staticSkipThreshold = threshold.coerceIn(0.002f, 0.030f),
                previewClipUri = null,
            )
        }
    }

    fun setSceneCutEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sceneCutEnabled = enabled) }
    }

    fun setSceneCutThreshold(threshold: Float) {
        _uiState.update { it.copy(sceneCutThreshold = threshold.coerceIn(0.10f, 0.60f)) }
    }

    fun setResolutionPreset(preset: ResolutionPreset) {
        _uiState.update {
            it.copy(
                resolutionPreset = preset,
                previewClipUri = null,
            )
        }
    }

    fun setBitrateMbps(mbps: Int) {
        _uiState.update { it.copy(bitrateMbps = mbps.coerceIn(4, 60)) }
    }

    fun setPreserveAudio(preserve: Boolean) {
        _uiState.update { it.copy(preserveAudio = preserve) }
    }

    fun scanSceneCuts() {
        val state = _uiState.value
        val meta = state.metadata ?: return
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            _uiState.update {
                it.copy(isScanningCuts = true, scanProgress = 0f, detectedCutsMs = emptyList())
            }
            runCatching {
                VideoInspector.scanSceneCuts(
                    context = application,
                    uri = meta.uri,
                    startMs = state.trimStartMs,
                    endMs = state.trimEndMs,
                    threshold = state.sceneCutThreshold,
                    onProgress = { prog ->
                        _uiState.update { it.copy(scanProgress = prog) }
                    },
                )
            }.onSuccess { cuts ->
                _uiState.update {
                    it.copy(
                        isScanningCuts = false,
                        scanProgress = 1f,
                        detectedCutsMs = cuts,
                        hasScannedCuts = true,
                    )
                }
            }.onFailure { err ->
                if (err !is CancellationException) {
                    _uiState.update {
                        it.copy(isScanningCuts = false, scanProgress = 0f)
                    }
                    exportRepository.reportError(
                        AppErrorEvent(
                            source = "Scene Cut Scan",
                            title = "Scene scan failed",
                            summary = err.message ?: "Could not scan frames for scene cuts.",
                            verboseLog = DiagnosticFormatter.formatException(
                                source = "VideoInspector.scanSceneCuts",
                                throwable = err,
                                config = state.activeConfig,
                            ),
                        )
                    )
                }
            }
        }
    }

    fun generateTwoSecondPreview() {
        val config = _uiState.value.activeConfig ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            val state = _uiState.value
            val start = _playheadMs.value.coerceIn(
                state.trimStartMs,
                (state.trimEndMs - 500L).coerceAtLeast(state.trimStartMs),
            )
            val end = (start + 2000L).coerceAtMost(state.trimEndMs)
            val previewDir = File(application.cacheDir, "retime_previews").apply { mkdirs() }
            val previewFile = File(previewDir, "preview_${System.currentTimeMillis()}.mp4")

            _uiState.update {
                it.copy(
                    isGeneratingPreview = true,
                    previewError = null,
                    isPlaying = false,
                )
            }

            val sampleConfig = config.copy(
                trimStartMs = start,
                trimEndMs = end,
                resolutionPreset = if (config.resolutionPreset == ResolutionPreset.SOURCE &&
                    min(config.sourceWidth, config.sourceHeight) > 720
                ) {
                    ResolutionPreset.P720
                } else {
                    config.resolutionPreset
                },
                preserveAudio = false,
            )

            runCatching {
                gpuInterpolator.interpolate(
                    config = sampleConfig,
                    outputFile = previewFile,
                    isCancelled = { previewJob?.isActive == false },
                    onProgress = {},
                )
            }.onSuccess {
                _playheadMs.value = start
                _seekRequests.tryEmit(start)
                _uiState.update {
                    it.copy(
                        isGeneratingPreview = false,
                        previewClipUri = previewFile.toUri(),
                        previewWindowStartMs = start,
                        previewWindowEndMs = end,
                        viewMode = PreviewViewMode.SPLIT,
                        isPlaying = true,
                        cacheSizeBytes = exportRepository.previewCacheSizeBytes(),
                    )
                }
            }.onFailure { err ->
                runCatching { previewFile.delete() }
                if (err !is CancellationException) {
                    val summary = err.message ?: "Could not render preview clip."
                    _uiState.update {
                        it.copy(
                            isGeneratingPreview = false,
                            previewError = summary,
                        )
                    }
                    exportRepository.reportError(
                        AppErrorEvent(
                            source = "2s Preview Render",
                            title = "Preview render failed",
                            summary = summary,
                            verboseLog = DiagnosticFormatter.formatException(
                                source = "GpuFrameInterpolator.preview",
                                throwable = err,
                                config = sampleConfig,
                            ),
                        )
                    )
                }
            }
        }
    }

    fun clearPreviewSample() {
        _uiState.update { it.copy(previewClipUri = null, previewError = null) }
    }

    fun startBackgroundRender() {
        pausePreview()
        val config = _uiState.value.activeConfig ?: return
        val intent = InterpolationForegroundService.startIntent(application, config)
        runCatching {
            ContextCompat.startForegroundService(application, intent)
        }.onFailure { err ->
            val summary = err.message ?: "Unable to launch background render service."
            val verbose = DiagnosticFormatter.formatException(
                source = "ContextCompat.startForegroundService",
                throwable = err,
                config = config,
            )
            exportRepository.updateRenderState(
                RenderProgressState.Failed(
                    title = config.title,
                    reason = summary,
                    verboseLog = verbose,
                    suggestLowerResolution = false,
                )
            )
            exportRepository.reportError(
                AppErrorEvent(
                    source = "Service Launch",
                    title = "Render start failed: ${config.title}",
                    summary = summary,
                    verboseLog = verbose,
                    suggestLowerResolution = false,
                )
            )
        }
    }

    fun cancelRender() {
        exportRepository.requestCancel()
        runCatching {
            application.startService(InterpolationForegroundService.cancelIntent(application))
        }
    }

    fun retryWithLowerResolution() {
        val current = _uiState.value.resolutionPreset
        val next = when (current) {
            ResolutionPreset.SOURCE -> ResolutionPreset.P1080
            ResolutionPreset.P1080 -> ResolutionPreset.P720
            ResolutionPreset.P720 -> ResolutionPreset.P480
            ResolutionPreset.P480 -> ResolutionPreset.P480
        }
        setResolutionPreset(next)
        exportRepository.dismissActiveError()
        exportRepository.dismissCompletedOrErrorState()
        startBackgroundRender()
    }

    fun dismissRenderBanner() {
        exportRepository.dismissCompletedOrErrorState()
    }

    fun dismissErrorDialog() {
        exportRepository.dismissActiveError()
    }

    fun showErrorDetails(failed: RenderProgressState.Failed) {
        val logText = failed.verboseLog.ifBlank {
            DiagnosticFormatter.formatMessage(
                source = "Render Failure",
                summary = failed.reason,
                extra = mapOf("title" to failed.title),
            )
        }
        exportRepository.reportError(
            AppErrorEvent(
                source = "Background Render",
                title = "Render failed: ${failed.title}",
                summary = failed.reason,
                verboseLog = logText,
                suggestLowerResolution = failed.suggestLowerResolution,
            )
        )
    }

    fun reportUiError(source: String, title: String, throwable: Throwable) {
        val summary = throwable.message ?: "Unexpected error."
        exportRepository.reportError(
            AppErrorEvent(
                source = source,
                title = title,
                summary = summary,
                verboseLog = DiagnosticFormatter.formatException(
                    source = source,
                    throwable = throwable,
                    config = _uiState.value.activeConfig,
                ),
            )
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun clearCache() {
        exportRepository.clearPreviewCache()
        _uiState.update {
            it.copy(
                previewClipUri = null,
                cacheSizeBytes = exportRepository.previewCacheSizeBytes(),
            )
        }
    }

    class Factory(
        private val application: Application,
        private val exportRepository: ExportRepository,
        private val preferencesRepository: UserPreferencesRepository,
        private val gpuInterpolator: GpuFrameInterpolator,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return StudioViewModel(
                application = application,
                exportRepository = exportRepository,
                preferencesRepository = preferencesRepository,
                gpuInterpolator = gpuInterpolator,
            ) as T
        }
    }
}
