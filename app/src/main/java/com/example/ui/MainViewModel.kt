package com.example.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.core.AvailableFormat
import com.example.core.DiagnosticLogger
import com.example.core.EngineErrorMapper
import com.example.core.EngineStatus
import com.example.core.EngineUpdateResult
import com.example.core.FetchedMedia
import com.example.core.LogEntry
import com.example.core.MediaFormatters
import com.example.core.MediaPrefetchCoordinator
import com.example.core.PrefetchStatus
import com.example.core.UiText
import com.example.core.YoutubeDlCoreEngine
import com.example.data.AppPreferences
import com.example.data.DefaultQualityPref
import com.example.data.DownloadEntity
import com.example.data.DownloadRepository
import com.example.data.DownloadStatus
import com.example.data.UserSettings
import com.example.service.DownloadService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

enum class AppTab {
    HOME, BROWSER, DOWNLOADS, ME
}

sealed interface EngineUpdateState {
    data object Idle : EngineUpdateState
    data object Checking : EngineUpdateState
    data class Done(val text: UiText, val isError: Boolean = false) : EngineUpdateState
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val engine = YoutubeDlCoreEngine.getInstance(appContext)
    private val repository = DownloadRepository(appContext)
    private val preferences = AppPreferences(appContext)
    private val prefetchCoordinator = MediaPrefetchCoordinator(engine, viewModelScope)

    // UI navigation states hoisted here so they survive Activity.recreate() on language switch.
    private val _activeTab = MutableStateFlow(AppTab.HOME)
    val activeTab: StateFlow<AppTab> = _activeTab.asStateFlow()

    private val _isSettingsOpen = MutableStateFlow(false)
    val isSettingsOpen: StateFlow<Boolean> = _isSettingsOpen.asStateFlow()

    private val _downloadsSubTab = MutableStateFlow(0)
    val downloadsSubTab: StateFlow<Int> = _downloadsSubTab.asStateFlow()

    private val _meLibrarySubTab = MutableStateFlow(0)
    val meLibrarySubTab: StateFlow<Int> = _meLibrarySubTab.asStateFlow()

    private val _lastBrowserUrl = MutableStateFlow("https://m.youtube.com")
    val lastBrowserUrl: StateFlow<String> = _lastBrowserUrl.asStateFlow()

    private val _engineStatus = MutableStateFlow<EngineStatus>(EngineStatus.Initializing)
    val engineStatus: StateFlow<EngineStatus> = _engineStatus.asStateFlow()

    private val _engineUpdateState = MutableStateFlow<EngineUpdateState>(EngineUpdateState.Idle)
    val engineUpdateState: StateFlow<EngineUpdateState> = _engineUpdateState.asStateFlow()

    private val _homeUrlInput = MutableStateFlow("")
    val homeUrlInput: StateFlow<String> = _homeUrlInput.asStateFlow()

    private val _browserTargetUrl = MutableStateFlow<String?>(null)
    val browserTargetUrl: StateFlow<String?> = _browserTargetUrl.asStateFlow()

    private val _sheetState = MutableStateFlow<SheetFetchState>(SheetFetchState.Hidden)
    val sheetState: StateFlow<SheetFetchState> = _sheetState.asStateFlow()

    val settings: StateFlow<UserSettings> = preferences.settings
    val logs: StateFlow<List<LogEntry>> = DiagnosticLogger.entries
    val prefetchStatuses: StateFlow<Map<String, PrefetchStatus>> = prefetchCoordinator.statuses

    val runningDownloads: StateFlow<List<DownloadEntity>> = repository.runningDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val completedDownloads: StateFlow<List<DownloadEntity>> = repository.completedDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _snackbarEvents = MutableSharedFlow<UiText>(extraBufferCapacity = 4)
    val snackbarEvents: SharedFlow<UiText> = _snackbarEvents.asSharedFlow()

    private var fetchJob: Job? = null
    private var activeSheetCanonicalKey: String? = null
    private var activeSheetRawUrl: String? = null
    private var browserPrefetchJob: Job? = null
    private var homePrefetchJob: Job? = null
    private var pendingSharedUrl: String? = null

    init {
        viewModelScope.launch {
            repository.pauseActiveOnRestart()
        }
        initializeEngine()
    }

    fun selectTab(tab: AppTab) {
        _activeTab.value = tab
    }

    fun openSettings() {
        _isSettingsOpen.value = true
    }

    fun closeSettings() {
        _isSettingsOpen.value = false
    }

    fun selectDownloadsSubTab(index: Int) {
        _downloadsSubTab.value = index
    }

    fun selectMeLibrarySubTab(index: Int) {
        _meLibrarySubTab.value = index
    }

    fun updateLastBrowserUrl(url: String) {
        if (url.isNotBlank()) {
            _lastBrowserUrl.value = url
            if (MediaFormatters.isLikelyVideoPage(url)) {
                scheduleBrowserPrefetch(url, debounceMs = 600L)
            }
        }
    }

    fun onBrowserVideoPlayDetected(url: String) {
        if (url.isNotBlank() && MediaFormatters.isValidHttpUrl(url)) {
            _lastBrowserUrl.value = url
            scheduleBrowserPrefetch(url, debounceMs = 200L)
        }
    }

    fun openSiteInBrowser(url: String) {
        _lastBrowserUrl.value = url
        _browserTargetUrl.value = url
        _isSettingsOpen.value = false
        _activeTab.value = AppTab.BROWSER
    }

    fun consumeBrowserTargetUrl() {
        _browserTargetUrl.value = null
    }

    fun onHomeUrlChanged(value: String) {
        _homeUrlInput.value = value
        homePrefetchJob?.cancel()
        val extracted = MediaFormatters.extractFirstUrl(value) ?: return
        if (!MediaFormatters.isValidHttpUrl(extracted)) return
        homePrefetchJob = viewModelScope.launch {
            delay(450L)
            if (canAutoPrefetch()) {
                prefetchCoordinator.startBackgroundPrefetch(extracted)
            }
        }
    }

    fun onHomePaste(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return false
        val extracted = MediaFormatters.extractFirstUrl(rawText) ?: rawText.trim()
        _homeUrlInput.value = extracted
        homePrefetchJob?.cancel()
        if (MediaFormatters.isValidHttpUrl(extracted) && canAutoPrefetch()) {
            prefetchCoordinator.startBackgroundPrefetch(extracted)
        }
        return true
    }

    private fun scheduleBrowserPrefetch(url: String, debounceMs: Long) {
        browserPrefetchJob?.cancel()
        browserPrefetchJob = viewModelScope.launch {
            delay(debounceMs)
            if (canAutoPrefetch()) {
                prefetchCoordinator.startBackgroundPrefetch(url)
            }
        }
    }

    private fun canAutoPrefetch(): Boolean {
        if (_engineStatus.value !is EngineStatus.Ready) return false
        if (_engineUpdateState.value is EngineUpdateState.Checking) return false
        if (!isNetworkAvailable()) return false
        if (preferences.settings.value.wifiOnly && !isWifiConnected()) return false
        return true
    }

    fun setAppLanguage(languageTag: String) {
        val currentTag = AppCompatDelegate.getApplicationLocales().get(0)?.language ?: "bn"
        if (currentTag == languageTag) return
        preferences.markLanguageInitialized()
        DiagnosticLogger.info("Locale", "Switching app language from $currentTag to $languageTag")
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(languageTag))
        DownloadService.refreshLocaleIfRunning(appContext)
    }

    fun initializeEngine() {
        _engineStatus.value = EngineStatus.Initializing
        viewModelScope.launch {
            val result = engine.initialize()
            result.fold(
                onSuccess = { version ->
                    _engineStatus.value = EngineStatus.Ready(version)
                    pendingSharedUrl?.let { shared ->
                        pendingSharedUrl = null
                        openFetchSheet(shared)
                    }
                    if (!preferences.settings.value.autoUpdatedOnce && isNetworkAvailable()) {
                        preferences.markAutoUpdatedOnce()
                        updateEngine(silent = true)
                    }
                },
                onFailure = { error ->
                    _engineStatus.value = EngineStatus.Failed(EngineErrorMapper.toUiText(error))
                }
            )
        }
    }

    fun updateEngine(silent: Boolean = false) {
        if (_engineUpdateState.value is EngineUpdateState.Checking) return
        if (!isNetworkAvailable()) {
            if (!silent) {
                _engineUpdateState.value = EngineUpdateState.Done(
                    text = UiText(R.string.err_no_internet),
                    isError = true
                )
            }
            return
        }
        _engineUpdateState.value = EngineUpdateState.Checking
        browserPrefetchJob?.cancel()
        homePrefetchJob?.cancel()
        prefetchCoordinator.cancelAll()
        viewModelScope.launch {
            val result = engine.updateEngine()
            result.fold(
                onSuccess = { status ->
                    when (status) {
                        is EngineUpdateResult.Updated -> {
                            prefetchCoordinator.clearCache()
                            _engineStatus.value = EngineStatus.Ready(status.version)
                            _engineUpdateState.value = EngineUpdateState.Done(
                                text = UiText(
                                    R.string.engine_update_done,
                                    listOf(status.version ?: "latest")
                                )
                            )
                        }
                        is EngineUpdateResult.AlreadyUpToDate -> {
                            _engineStatus.value = EngineStatus.Ready(status.version)
                            _engineUpdateState.value = EngineUpdateState.Done(
                                text = UiText(
                                    R.string.engine_update_latest,
                                    listOf(status.version ?: "—")
                                )
                            )
                        }
                    }
                },
                onFailure = { error ->
                    _engineUpdateState.value = EngineUpdateState.Done(
                        text = EngineErrorMapper.toUiText(error),
                        isError = true
                    )
                }
            )
        }
    }

    fun handleSharedText(rawText: String?) {
        val url = rawText?.let { MediaFormatters.extractFirstUrl(it) } ?: return
        _homeUrlInput.value = url
        _isSettingsOpen.value = false
        _activeTab.value = AppTab.HOME
        if (_engineStatus.value is EngineStatus.Ready) {
            openFetchSheet(url)
        } else {
            pendingSharedUrl = url
            DiagnosticLogger.info("Share", "Queued shared URL until engine ready: $url")
        }
    }

    fun openFetchSheet(rawUrl: String) {
        val url = MediaFormatters.extractFirstUrl(rawUrl) ?: rawUrl.trim()
        if (!MediaFormatters.isValidHttpUrl(url)) {
            emitSnackbar(UiText(R.string.invalid_url_error))
            return
        }
        if (_engineStatus.value !is EngineStatus.Ready) {
            emitSnackbar(UiText(R.string.engine_not_ready_wait))
            return
        }
        if (!isNetworkAvailable()) {
            emitSnackbar(UiText(R.string.err_no_internet))
            return
        }

        val canonicalKey = MediaPrefetchCoordinator.canonicalizeUrl(url)
        activeSheetCanonicalKey = canonicalKey
        activeSheetRawUrl = url
        fetchJob?.cancel()

        // Instant cache hit (0ms) — open sheet directly in Ready state without a loading flash.
        val cachedMedia = prefetchCoordinator.getCached(url)
        if (cachedMedia != null) {
            val preferredId = pickDefaultFormatId(cachedMedia, preferences.settings.value.defaultQuality)
            _sheetState.value = SheetFetchState.Ready(cachedMedia, preferredId)
            return
        }

        _sheetState.value = SheetFetchState.Loading(url)

        fetchJob = viewModelScope.launch {
            val result = prefetchCoordinator.fetchOrJoin(url)
            if (activeSheetCanonicalKey != canonicalKey) return@launch
            result.fold(
                onSuccess = { media ->
                    val preferredId = pickDefaultFormatId(media, preferences.settings.value.defaultQuality)
                    _sheetState.value = SheetFetchState.Ready(media, preferredId)
                },
                onFailure = { error ->
                    if (error !is kotlinx.coroutines.CancellationException) {
                        _sheetState.value = SheetFetchState.Error(url, EngineErrorMapper.toUiText(error))
                    }
                }
            )
        }
    }

    fun selectSheetFormat(formatId: String) {
        val current = _sheetState.value
        if (current is SheetFetchState.Ready) {
            _sheetState.value = current.copy(selectedFormatId = formatId)
        }
    }

    fun dismissSheet() {
        fetchJob?.cancel()
        activeSheetRawUrl?.let { prefetchCoordinator.demoteForegroundIfMatches(it) }
        activeSheetCanonicalKey = null
        activeSheetRawUrl = null
        _sheetState.value = SheetFetchState.Hidden
    }

    fun enqueueDownload(media: FetchedMedia, format: AvailableFormat) {
        if (preferences.settings.value.wifiOnly && !isWifiConnected()) {
            emitSnackbar(UiText(R.string.wifi_only_blocked))
            return
        }

        val entity = DownloadEntity(
            id = UUID.randomUUID().toString(),
            url = media.url,
            title = media.title,
            thumbnailUrl = media.thumbnailUrl,
            durationSeconds = media.durationSeconds,
            formatId = format.id,
            formatLabel = format.storageLabelKey(),
            formatSelector = format.formatSelector,
            extension = format.extension,
            mimeType = format.mimeType,
            isAudioOnly = format.isAudioOnly,
            expectedSizeBytes = format.fileSizeBytes,
            status = DownloadStatus.QUEUED
        )

        viewModelScope.launch {
            repository.upsert(entity)
            DownloadService.sendCommand(appContext, DownloadService.ACTION_ENQUEUE, entity.id)
            _sheetState.value = SheetFetchState.Hidden
            _isSettingsOpen.value = false
            _activeTab.value = AppTab.DOWNLOADS
            emitSnackbar(UiText(R.string.queued_snackbar))
        }
    }

    fun pauseDownload(taskId: String) {
        DownloadService.sendCommand(appContext, DownloadService.ACTION_PAUSE, taskId)
    }

    fun resumeDownload(taskId: String) {
        if (preferences.settings.value.wifiOnly && !isWifiConnected()) {
            emitSnackbar(UiText(R.string.wifi_only_blocked))
            return
        }
        DownloadService.sendCommand(appContext, DownloadService.ACTION_RESUME, taskId)
    }

    fun cancelDownload(taskId: String) {
        DownloadService.sendCommand(appContext, DownloadService.ACTION_CANCEL, taskId)
    }

    fun retryDownload(taskId: String) {
        if (preferences.settings.value.wifiOnly && !isWifiConnected()) {
            emitSnackbar(UiText(R.string.wifi_only_blocked))
            return
        }
        DownloadService.sendCommand(appContext, DownloadService.ACTION_RETRY, taskId)
    }

    fun deleteDownloadRecord(task: DownloadEntity) {
        viewModelScope.launch {
            if (task.status != DownloadStatus.COMPLETED) {
                engine.cancelDownloadAndDeletePartials(task.id)
            }
            repository.deleteById(task.id)
        }
    }

    fun setDarkMode(enabled: Boolean) = preferences.setDarkMode(enabled)
    fun setWifiOnly(enabled: Boolean) = preferences.setWifiOnly(enabled)
    fun setDefaultQuality(pref: DefaultQualityPref) = preferences.setDefaultQuality(pref)

    fun clearLogs() = DiagnosticLogger.clear()
    fun getLogsForCopy(): String = DiagnosticLogger.formatForClipboard()

    fun emitSnackbar(text: UiText) {
        _snackbarEvents.tryEmit(text)
    }

    private fun pickDefaultFormatId(media: FetchedMedia, pref: DefaultQualityPref): String {
        val formats = media.formats
        val targetHeight = when (pref) {
            DefaultQualityPref.Q_1080 -> 1080
            DefaultQualityPref.Q_720 -> 720
            DefaultQualityPref.Q_480 -> 480
            else -> null
        }
        return when {
            pref == DefaultQualityPref.AUDIO_M4A ->
                formats.firstOrNull { it.isAudioOnly }?.id
            targetHeight != null ->
                formats.firstOrNull { !it.isAudioOnly && it.height == targetHeight }?.id
                    ?: formats.filter { !it.isAudioOnly && (it.height ?: Int.MAX_VALUE) <= targetHeight }
                        .maxByOrNull { it.height ?: 0 }?.id
            else -> null
        } ?: formats.firstOrNull()?.id.orEmpty()
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isWifiConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    override fun onCleared() {
        browserPrefetchJob?.cancel()
        homePrefetchJob?.cancel()
        prefetchCoordinator.cancelAll()
        super.onCleared()
    }
}
