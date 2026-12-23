package com.example.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.AvailableFormat
import com.example.core.EngineStatus
import com.example.core.FetchedMedia
import com.example.core.UiText
import com.example.data.DownloadEntity
import com.example.data.DownloadStatus

private data class NavTabItem(
    val tab: AppTab,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val navItems = listOf(
    NavTabItem(AppTab.HOME, R.string.nav_home, Icons.Rounded.Home, Icons.Outlined.Home, "nav_home"),
    NavTabItem(AppTab.BROWSER, R.string.nav_browser, Icons.Rounded.Public, Icons.Outlined.Public, "nav_browser"),
    NavTabItem(AppTab.DOWNLOADS, R.string.nav_downloads, Icons.Rounded.Download, Icons.Outlined.Download, "nav_downloads"),
    NavTabItem(AppTab.ME, R.string.nav_me, Icons.Rounded.Person, Icons.Outlined.Person, "nav_me")
)

@Composable
fun AppShell(viewModel: MainViewModel) {
    val activeTab by viewModel.activeTab.collectAsStateWithLifecycle()
    val isSettingsOpen by viewModel.isSettingsOpen.collectAsStateWithLifecycle()
    val downloadsSubTab by viewModel.downloadsSubTab.collectAsStateWithLifecycle()
    val meLibrarySubTab by viewModel.meLibrarySubTab.collectAsStateWithLifecycle()
    val lastBrowserUrl by viewModel.lastBrowserUrl.collectAsStateWithLifecycle()
    val engineStatus by viewModel.engineStatus.collectAsStateWithLifecycle()
    val engineUpdateState by viewModel.engineUpdateState.collectAsStateWithLifecycle()
    val homeUrlInput by viewModel.homeUrlInput.collectAsStateWithLifecycle()
    val browserTargetUrl by viewModel.browserTargetUrl.collectAsStateWithLifecycle()
    val sheetState by viewModel.sheetState.collectAsStateWithLifecycle()
    val runningDownloads by viewModel.runningDownloads.collectAsStateWithLifecycle()
    val completedDownloads by viewModel.completedDownloads.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val prefetchStatuses by viewModel.prefetchStatuses.collectAsStateWithLifecycle()
    val directStreamKeys by viewModel.directStreamKeys.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingEnqueuePair by remember { mutableStateOf<Pair<FetchedMedia, AvailableFormat>?>(null) }

    val legacyStorageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pair = pendingEnqueuePair
        pendingEnqueuePair = null
        if (granted && pair != null) {
            viewModel.enqueueDownload(pair.first, pair.second)
        } else if (!granted) {
            viewModel.emitSnackbar(UiText(R.string.storage_permission_denied))
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ -> }

    val activeDownloadBadgeCount = remember(runningDownloads) {
        runningDownloads.count {
            it.status == DownloadStatus.RUNNING ||
                it.status == DownloadStatus.MERGING ||
                it.status == DownloadStatus.EXPORTING ||
                it.status == DownloadStatus.QUEUED
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { uiText ->
            snackbarHostState.showSnackbar(uiText.resolve(context))
        }
    }

    BackHandler(enabled = isSettingsOpen) {
        viewModel.closeSettings()
    }
    BackHandler(enabled = !isSettingsOpen && activeTab != AppTab.HOME) {
        viewModel.selectTab(AppTab.HOME)
    }

    val triggerEnqueue: (FetchedMedia, AvailableFormat) -> Unit = { media, format ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val writeGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (writeGranted) {
                viewModel.enqueueDownload(media, format)
            } else {
                pendingEnqueuePair = media to format
                legacyStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        } else {
            viewModel.enqueueDownload(media, format)
        }
    }

    val onOpenDownload: (DownloadEntity) -> Unit = { item ->
        val uri = item.contentUri
        if (uri.isNullOrBlank() || !MediaIntentHelper.openContentUri(context, uri, item.mimeType)) {
            viewModel.emitSnackbar(UiText(R.string.open_file_error))
        }
    }

    val onShareDownload: (DownloadEntity) -> Unit = { item ->
        val uri = item.contentUri
        if (uri.isNullOrBlank() || !MediaIntentHelper.shareContentUri(context, uri, item.mimeType, item.title)) {
            viewModel.emitSnackbar(UiText(R.string.share_file_error))
        }
    }

    if (isSettingsOpen) {
        SettingsScreen(
            settings = settings,
            engineStatus = engineStatus,
            engineUpdateState = engineUpdateState,
            logs = logs,
            onBack = viewModel::closeSettings,
            onLanguageSelected = viewModel::setAppLanguage,
            onDefaultQualityChanged = viewModel::setDefaultQuality,
            onWifiOnlyChanged = viewModel::setWifiOnly,
            onDarkModeChanged = viewModel::setDarkMode,
            onUpdateEngine = { viewModel.updateEngine(silent = false) },
            onCopyLog = {
                val text = viewModel.getLogsForCopy()
                if (text.isNotEmpty()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("downloader_log", text))
                    viewModel.emitSnackbar(UiText(R.string.log_copied))
                }
            },
            onClearLog = viewModel::clearLogs
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 840.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 3.dp
                    ) {
                        navItems.forEach { item ->
                            val selected = activeTab == item.tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(item.tab) },
                                modifier = Modifier.testTag(item.testTag),
                                icon = {
                                    if (item.tab == AppTab.DOWNLOADS && activeDownloadBadgeCount > 0) {
                                        BadgedBox(badge = { Badge { Text("$activeDownloadBadgeCount") } }) {
                                            Icon(
                                                imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                                contentDescription = stringResource(item.labelRes)
                                            )
                                        }
                                    } else {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = stringResource(item.labelRes)
                                        )
                                    }
                                },
                                label = {
                                    Text(
                                        text = stringResource(item.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        navItems.forEach { item ->
                            val selected = activeTab == item.tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(item.tab) },
                                modifier = Modifier.testTag(item.testTag),
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = stringResource(item.labelRes)
                                    )
                                },
                                label = { Text(stringResource(item.labelRes)) }
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    when (activeTab) {
                        AppTab.HOME -> HomeScreen(
                            engineStatus = engineStatus,
                            urlInput = homeUrlInput,
                            recentDownloads = completedDownloads,
                            onUrlChanged = viewModel::onHomeUrlChanged,
                            onPasteRaw = viewModel::onHomePaste,
                            onFetchUrl = viewModel::openFetchSheet,
                            onRetryEngine = viewModel::initializeEngine,
                            onOpenShortcut = viewModel::openSiteInBrowser,
                            onOpenSettings = viewModel::openSettings,
                            onSeeAllDownloads = { viewModel.selectTab(AppTab.DOWNLOADS) },
                            onOpenFile = onOpenDownload,
                            onShareFile = onShareDownload,
                            onShowMessage = viewModel::emitSnackbar
                        )

                        AppTab.BROWSER -> BrowserScreen(
                            initialUrl = lastBrowserUrl,
                            pendingTargetUrl = browserTargetUrl,
                            onUrlChanged = viewModel::updateLastBrowserUrl,
                            onVideoPlayDetected = viewModel::onBrowserVideoPlayDetected,
                            onPageMetaDetected = viewModel::onBrowserPageMeta,
                            onDirectStreamDetected = viewModel::onDirectStreamDetected,
                            onTargetUrlConsumed = viewModel::consumeBrowserTargetUrl,
                            isEngineReady = engineStatus is EngineStatus.Ready,
                            prefetchStatuses = prefetchStatuses,
                            directStreamKeys = directStreamKeys,
                            onDownloadCurrentUrl = viewModel::openFetchSheet
                        )

                        AppTab.DOWNLOADS -> DownloadsScreen(
                            selectedSubTab = downloadsSubTab,
                            onSubTabSelected = viewModel::selectDownloadsSubTab,
                            runningItems = runningDownloads,
                            completedItems = completedDownloads,
                            onPause = viewModel::pauseDownload,
                            onResume = viewModel::resumeDownload,
                            onCancel = viewModel::cancelDownload,
                            onRetry = viewModel::retryDownload,
                            onOpenFile = onOpenDownload,
                            onShareFile = onShareDownload,
                            onDeleteRecord = viewModel::deleteDownloadRecord
                        )

                        AppTab.ME -> MeScreen(
                            selectedLibraryTab = meLibrarySubTab,
                            onLibraryTabSelected = viewModel::selectMeLibrarySubTab,
                            completedDownloads = completedDownloads,
                            onOpenSettings = viewModel::openSettings,
                            onOpenFile = onOpenDownload,
                            onShareFile = onShareDownload
                        )
                    }
                }
            }
        }
    }

    FormatBottomSheet(
        state = sheetState,
        canDownload = engineStatus is EngineStatus.Ready,
        onSelectFormat = viewModel::selectSheetFormat,
        onConfirmDownload = triggerEnqueue,
        onDismiss = viewModel::dismissSheet
    )
}
