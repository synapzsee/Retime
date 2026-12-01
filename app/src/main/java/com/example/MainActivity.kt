package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.local.ExportRecordEntity
import com.example.model.RenderProgressState
import com.example.ui.components.SettingsBottomSheet
import com.example.ui.components.VerboseErrorDialog
import com.example.ui.components.VideoPlaybackDialog
import com.example.ui.screens.ExportsScreen
import com.example.ui.screens.StudioScreen
import com.example.ui.theme.RetimeTheme
import com.example.ui.theme.TabularMonoStyle
import com.example.ui.viewmodel.ExportsViewModel
import com.example.ui.viewmodel.StudioViewModel

private const val ROUTE_STUDIO = "studio"
private const val ROUTE_EXPORTS = "exports"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as RetimeApplication).container

        setContent {
            val studioViewModel: StudioViewModel = viewModel(
                factory = StudioViewModel.Factory(
                    application = application,
                    exportRepository = container.exportRepository,
                    preferencesRepository = container.preferencesRepository,
                    gpuInterpolator = container.gpuInterpolator,
                )
            )
            val exportsViewModel: ExportsViewModel = viewModel(
                factory = ExportsViewModel.Factory(
                    exportRepository = container.exportRepository,
                )
            )

            val themeMode by studioViewModel.themeMode.collectAsStateWithLifecycle()

            RetimeTheme(themeMode = themeMode) {
                RetimeRootApp(
                    studioViewModel = studioViewModel,
                    exportsViewModel = exportsViewModel,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RetimeRootApp(
    studioViewModel: StudioViewModel,
    exportsViewModel: ExportsViewModel,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()
    val navBackStack by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStack?.destination?.route ?: ROUTE_STUDIO

    val studioState by studioViewModel.uiState.collectAsStateWithLifecycle()
    val renderState by studioViewModel.renderState.collectAsStateWithLifecycle()
    val activeError by studioViewModel.activeError.collectAsStateWithLifecycle()
    val themeMode by studioViewModel.themeMode.collectAsStateWithLifecycle()
    val records by exportsViewModel.records.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    var showSettings by remember { mutableStateOf(false) }
    var playbackTarget by remember { mutableStateOf<Pair<String, Uri>?>(null) }
    var playbackRecord by remember { mutableStateOf<ExportRecordEntity?>(null) }
    var pendingRenderAfterPermission by remember { mutableStateOf(false) }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
        onResult = { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                studioViewModel.loadVideo(uri)
            }
        },
    )

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { _ ->
            pendingRenderAfterPermission = true
        },
    )

    LaunchedEffect(pendingRenderAfterPermission, lifecycleOwner) {
        if (pendingRenderAfterPermission) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (pendingRenderAfterPermission) {
                    pendingRenderAfterPermission = false
                    studioViewModel.startBackgroundRender()
                    navController.navigate(ROUTE_EXPORTS) {
                        launchSingleTop = true
                    }
                }
            }
        }
    }

    LaunchedEffect(currentRoute, showSettings) {
        if (currentRoute != ROUTE_STUDIO || showSettings) {
            studioViewModel.pausePreview()
        }
    }

    fun launchPickVideo() {
        studioViewModel.pausePreview()
        videoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
        )
    }

    fun triggerRenderWithPermissionCheck() {
        studioViewModel.pausePreview()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        studioViewModel.startBackgroundRender()
        navController.navigate(ROUTE_EXPORTS) {
            launchSingleTop = true
        }
    }

    fun shareVideoUri(uri: Uri) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, "Share interpolated video"))
        }.onFailure { err ->
            studioViewModel.reportUiError(
                source = "Share Sheet",
                title = "Unable to share video",
                throwable = err,
            )
        }
    }

    LaunchedEffect(renderState) {
        when (val state = renderState) {
            is RenderProgressState.Completed -> {
                val res = snackbarHostState.showSnackbar(
                    message = "Saved ${state.title} to Movies/Retime",
                    actionLabel = "Watch",
                    duration = SnackbarDuration.Long,
                )
                if (res == SnackbarResult.ActionPerformed) {
                    playbackRecord = records.firstOrNull { it.id == state.recordId }
                    playbackTarget = state.title to state.outputUri
                }
                studioViewModel.dismissRenderBanner()
            }
            is RenderProgressState.Cancelled -> {
                snackbarHostState.showSnackbar("Render cancelled")
                studioViewModel.dismissRenderBanner()
            }
            else -> Unit
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { showSettings = true },
                            modifier = Modifier.testTag("settings_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Settings,
                                contentDescription = stringResource(R.string.action_settings),
                            )
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = currentRoute == ROUTE_STUDIO,
                            onClick = {
                                navController.navigate(ROUTE_STUDIO) {
                                    popUpTo(ROUTE_STUDIO) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == ROUTE_STUDIO) {
                                        Icons.Filled.Movie
                                    } else {
                                        Icons.Outlined.Movie
                                    },
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(R.string.nav_studio)) },
                            modifier = Modifier.testTag("nav_studio_tab"),
                        )
                        NavigationBarItem(
                            selected = currentRoute == ROUTE_EXPORTS,
                            onClick = {
                                navController.navigate(ROUTE_EXPORTS) {
                                    popUpTo(ROUTE_STUDIO) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == ROUTE_EXPORTS) {
                                        Icons.Filled.VideoLibrary
                                    } else {
                                        Icons.Outlined.VideoLibrary
                                    },
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(R.string.nav_exports)) },
                            modifier = Modifier.testTag("nav_exports_tab"),
                        )
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useRail) {
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        NavigationRailItem(
                            selected = currentRoute == ROUTE_STUDIO,
                            onClick = {
                                navController.navigate(ROUTE_STUDIO) {
                                    popUpTo(ROUTE_STUDIO) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == ROUTE_STUDIO) {
                                        Icons.Filled.Movie
                                    } else {
                                        Icons.Outlined.Movie
                                    },
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(R.string.nav_studio)) },
                            modifier = Modifier.testTag("rail_studio_tab"),
                        )
                        NavigationRailItem(
                            selected = currentRoute == ROUTE_EXPORTS,
                            onClick = {
                                navController.navigate(ROUTE_EXPORTS) {
                                    popUpTo(ROUTE_STUDIO) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == ROUTE_EXPORTS) {
                                        Icons.Filled.VideoLibrary
                                    } else {
                                        Icons.Outlined.VideoLibrary
                                    },
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(R.string.nav_exports)) },
                            modifier = Modifier.testTag("rail_exports_tab"),
                        )
                    }
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    // Compact active render banner when user is on Studio tab
                    AnimatedVisibility(
                        visible = currentRoute == ROUTE_STUDIO &&
                            renderState is RenderProgressState.Rendering,
                    ) {
                        val active = renderState as? RenderProgressState.Rendering
                        if (active != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        navController.navigate(ROUTE_EXPORTS) { launchSingleTop = true }
                                    }
                                    .testTag("studio_active_render_banner"),
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "Rendering ${active.title}",
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                        Text(
                                            text = "${active.currentFrame}/${active.totalFrames}",
                                            style = TabularMonoStyle,
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { active.progressFraction },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp),
                                    )
                                }
                            }
                        }
                    }

                    NavHost(
                        navController = navController,
                        startDestination = ROUTE_STUDIO,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        composable(ROUTE_STUDIO) {
                            StudioScreen(
                                uiState = studioState,
                                playheadMsFlow = studioViewModel.playheadMs,
                                seekRequests = studioViewModel.seekRequests,
                                renderState = renderState,
                                onPickVideo = ::launchPickVideo,
                                onSplitChange = studioViewModel::setSplitFraction,
                                onViewModeChange = studioViewModel::setViewMode,
                                onTogglePlay = studioViewModel::togglePlay,
                                onPlayheadTick = studioViewModel::onPlayheadTick,
                                onPlayheadScrub = studioViewModel::scrubPlayhead,
                                onTrimChange = studioViewModel::updateTrim,
                                onScanCuts = studioViewModel::scanSceneCuts,
                                onGeneratePreviewSample = studioViewModel::generateTwoSecondPreview,
                                onClearPreviewSample = studioViewModel::clearPreviewSample,
                                onTargetFpsChange = studioViewModel::setTargetFps,
                                onModelProfileChange = studioViewModel::setModelProfile,
                                onHalfResChange = studioViewModel::setHalfResFlow,
                                onSceneCutEnabledChange = studioViewModel::setSceneCutEnabled,
                                onSceneCutThresholdChange = studioViewModel::setSceneCutThreshold,
                                onResolutionPresetChange = studioViewModel::setResolutionPreset,
                                onBitrateChange = studioViewModel::setBitrateMbps,
                                onPreserveAudioChange = studioViewModel::setPreserveAudio,
                                onStartRender = ::triggerRenderWithPermissionCheck,
                            )
                        }

                        composable(ROUTE_EXPORTS) {
                            ExportsScreen(
                                records = records,
                                renderState = renderState,
                                onCancelRender = studioViewModel::cancelRender,
                                onRetryLowerResolution = studioViewModel::retryWithLowerResolution,
                                onViewErrorLog = studioViewModel::showErrorDetails,
                                onDismissRenderStatus = exportsViewModel::dismissCompletedOrError,
                                onWatchRecord = { rec ->
                                    playbackRecord = rec
                                    playbackTarget = rec.title to Uri.parse(rec.outputUriString)
                                },
                                onShareUri = ::shareVideoUri,
                                onDeleteRecord = exportsViewModel::deleteRecord,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsBottomSheet(
            themeMode = themeMode,
            cacheSizeBytes = studioState.cacheSizeBytes,
            onSelectTheme = studioViewModel::setThemeMode,
            onClearCache = studioViewModel::clearCache,
            onDismiss = { showSettings = false },
        )
    }

    val activePlayback = playbackTarget
    if (activePlayback != null) {
        VideoPlaybackDialog(
            title = activePlayback.first,
            videoUri = activePlayback.second,
            record = playbackRecord,
            onShare = ::shareVideoUri,
            onDismiss = {
                playbackTarget = null
                playbackRecord = null
            },
        )
    }

    val currentError = activeError
    if (currentError != null) {
        VerboseErrorDialog(
            error = currentError,
            onDismiss = studioViewModel::dismissErrorDialog,
            onRetryLowerResolution = if (currentError.suggestLowerResolution) {
                studioViewModel::retryWithLowerResolution
            } else {
                null
            },
        )
    }
}
