package com.streamer.android.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.download.LiveDownloadMetrics
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.nas.RouterConnectionResult
import com.streamer.android.data.nas.RouterDiscoveryResult
import com.streamer.android.data.nas.RouterFileItem
import com.streamer.android.data.nas.RouterNetworkDiscovery
import com.streamer.android.data.nas.RouterPathUtils
import com.streamer.android.data.nas.RouterProtocol
import com.streamer.android.data.nas.RouterStorageClient
import com.streamer.android.data.nas.RouterStorageConfig
import com.streamer.android.data.nas.RouterWriteTestResult
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

enum class RouterScreenTab {
    BROWSER,
    DOWNLOADS,
    SETUP
}

enum class RouterFileFilter {
    ALL,
    VIDEOS,
    FOLDERS
}

enum class RouterFileSort {
    NAME,
    NEWEST,
    LARGEST
}

data class RouterStorageUiState(
    val activeTab: RouterScreenTab = RouterScreenTab.SETUP,
    val protocol: RouterProtocol = RouterProtocol.SMB,
    val host: String = "",
    val portText: String = "445",
    val shareName: String = "",
    val username: String = "",
    val password: String = "",
    val basePath: String = "",
    val bufferSizeMb: Int = 32,
    val turboPrefetch: Boolean = true,
    val isSavedConfigured: Boolean = false,

    // Discovery & testing
    val isDiscoveringRouter: Boolean = false,
    val discoveryResult: RouterDiscoveryResult? = null,
    val isDiscoveringShares: Boolean = false,
    val discoveredShares: List<String> = emptyList(),
    val isTestingConnection: Boolean = false,
    val connectionResult: RouterConnectionResult? = null,
    val statusBanner: String? = null,

    // File Browser
    val currentPath: String = "",
    val items: List<RouterFileItem> = emptyList(),
    val isLoadingDir: Boolean = false,
    val browserError: String? = null,
    val searchQuery: String = "",
    val filterMode: RouterFileFilter = RouterFileFilter.ALL,
    val sortMode: RouterFileSort = RouterFileSort.NAME,
    val openingVideoPath: String? = null,
    val playbackError: String? = null,
    val watchProgressByMediaId: Map<String, Float> = emptyMap(),

    // Direct-to-HDD Downloads (0 MB Phone Storage)
    val downloadEnabled: Boolean = false,
    val downloadFolderPath: String = "",
    val downloadWriteVerified: Boolean = false,
    val isTestingWrite: Boolean = false,
    val writeTestResult: RouterWriteTestResult? = null,
    val routerActiveDownloads: List<ActiveDownloadUiItem> = emptyList(),
    val routerCompletedDownloads: List<DownloadItemEntity> = emptyList(),
    val openingDownloadId: String? = null,
    val actionToast: String? = null
) {
    fun toConfig(enabledOverride: Boolean = true): RouterStorageConfig = RouterStorageConfig(
        enabled = enabledOverride,
        protocol = protocol,
        host = host,
        port = portText.trim().toIntOrNull() ?: protocol.defaultPort,
        shareName = shareName,
        username = username,
        password = password,
        basePath = basePath,
        bufferSizeMb = bufferSizeMb,
        turboPrefetch = turboPrefetch,
        downloadEnabled = downloadEnabled,
        downloadFolderPath = downloadFolderPath,
        downloadWriteVerified = downloadWriteVerified
    )

    val filteredAndSortedItems: List<RouterFileItem>
        get() {
            val q = searchQuery.trim().lowercase()
            val filtered = items.filter { item ->
                val matchesFilter = when (filterMode) {
                    RouterFileFilter.ALL -> true
                    RouterFileFilter.VIDEOS -> item.isVideo || item.isDirectory
                    RouterFileFilter.FOLDERS -> item.isDirectory
                }
                val matchesQuery = q.isEmpty() || item.name.lowercase().contains(q)
                matchesFilter && matchesQuery
            }
            return when (sortMode) {
                RouterFileSort.NAME -> filtered // already dirs-first + natural sorted
                RouterFileSort.NEWEST -> filtered.sortedWith(
                    compareByDescending<RouterFileItem> { it.isDirectory }
                        .thenByDescending { it.lastModifiedMs }
                )
                RouterFileSort.LARGEST -> filtered.sortedWith(
                    compareByDescending<RouterFileItem> { it.isDirectory }
                        .thenByDescending { it.sizeBytes }
                )
            }
        }

    val videoCountInDir: Int
        get() = items.count { it.isVideo }

    val folderCountInDir: Int
        get() = items.count { it.isDirectory }
}

class RouterStorageViewModel(
    private val repository: StreamerRepository,
    openSetupDirectly: Boolean
) : ViewModel() {

    private val _uiState = MutableStateFlow(RouterStorageUiState())
    val uiState: StateFlow<RouterStorageUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            runCatching {
                val config = repository.getRouterStorageConfig()
                val configured = config.isConfigured
                val startTab = if (!openSetupDirectly && configured) {
                    RouterScreenTab.BROWSER
                } else {
                    RouterScreenTab.SETUP
                }
                _uiState.update {
                    it.copy(
                        activeTab = startTab,
                        protocol = config.protocol,
                        host = config.host,
                        portText = config.effectivePort.toString(),
                        shareName = config.shareName,
                        username = config.username,
                        password = config.password,
                        basePath = config.basePath,
                        bufferSizeMb = config.bufferSizeMb,
                        turboPrefetch = config.turboPrefetch,
                        isSavedConfigured = configured,
                        currentPath = config.sanitizedBasePath,
                        downloadEnabled = config.downloadEnabled,
                        downloadFolderPath = config.sanitizedDownloadFolderPath,
                        downloadWriteVerified = config.downloadWriteVerified
                    )
                }
                if (startTab == RouterScreenTab.BROWSER && configured) {
                    loadDirectory(config.sanitizedBasePath)
                }
            }
        }

        // Observe watch history to show resume progress bars on HDD video cards
        viewModelScope.launch {
            repository.watchHistoryFlow
                .catch { emit(emptyList()) }
                .collect { historyList ->
                    val map = buildMap {
                        historyList.forEach { entry ->
                            if (entry.mediaId.startsWith("nas_") && entry.durationMs > 0L) {
                                val ratio = (entry.positionMs.toFloat() / entry.durationMs.toFloat()).coerceIn(0f, 1f)
                                if (ratio > 0.01f) put(entry.mediaId, ratio)
                            }
                        }
                    }
                    _uiState.update { it.copy(watchProgressByMediaId = map) }
                }
        }

        // Observe Router HDD downloads + live transfer metrics
        viewModelScope.launch {
            combine(
                repository.routerDownloadsFlow.catch { emit(emptyList()) },
                repository.downloadTelemetryFlow
            ) { routerItems, telemetry ->
                val completed = routerItems
                    .filter { it.status == DownloadStatus.COMPLETED }
                    .sortedByDescending { it.updatedAt }
                val active = routerItems
                    .filter { it.status != DownloadStatus.COMPLETED }
                    .map { entity ->
                        val live: LiveDownloadMetrics? = telemetry.liveItems[entity.id]
                        ActiveDownloadUiItem(
                            entity = entity,
                            downloadedBytes = live?.downloadedBytes ?: entity.downloadedBytes,
                            totalBytes = (live?.totalBytes ?: entity.totalBytes).coerceAtLeast(entity.totalBytes),
                            speedBps = live?.speedBps ?: if (entity.status == DownloadStatus.DOWNLOADING) entity.speedBps else 0L,
                            seeds = live?.seeds ?: entity.seeds,
                            peers = live?.peers ?: entity.peers,
                            status = live?.status ?: entity.status,
                            isSharedSwarm = false,
                            etaSeconds = live?.etaSeconds,
                            activeSegments = live?.activeSegments ?: 0,
                            totalSegments = live?.totalSegments ?: 0,
                            isWaitingForNetwork = live?.isWaitingForNetwork ?: telemetry.isWaitingForNetwork,
                            isBoosted = live?.isBoosted == true
                        )
                    }
                    .sortedWith(
                        compareBy<ActiveDownloadUiItem>(
                            {
                                when (it.status) {
                                    DownloadStatus.DOWNLOADING -> 0
                                    DownloadStatus.QUEUED -> 1
                                    DownloadStatus.PAUSED -> 2
                                    DownloadStatus.FAILED -> 3
                                    else -> 4
                                }
                            },
                            { it.entity.createdAt }
                        )
                    )
                active to completed
            }.collect { (active, completed) ->
                _uiState.update {
                    it.copy(
                        routerActiveDownloads = active,
                        routerCompletedDownloads = completed
                    )
                }
            }
        }
    }

    fun selectTab(tab: RouterScreenTab) {
        _uiState.update { it.copy(activeTab = tab, playbackError = null) }
        if (tab == RouterScreenTab.BROWSER && _uiState.value.items.isEmpty() && !_uiState.value.isLoadingDir) {
            val cfg = _uiState.value.toConfig()
            if (cfg.isConfigured) {
                loadDirectory(_uiState.value.currentPath)
            }
        }
    }

    fun setProtocol(protocol: RouterProtocol) {
        _uiState.update { state ->
            val currentPort = state.portText.trim().toIntOrNull()
            val shouldSwapPort = currentPort == null ||
                currentPort == RouterProtocol.SMB.defaultPort ||
                currentPort == RouterProtocol.FTP.defaultPort
            state.copy(
                protocol = protocol,
                portText = if (shouldSwapPort) protocol.defaultPort.toString() else state.portText,
                connectionResult = null,
                statusBanner = null
            )
        }
    }

    fun setHost(host: String) {
        _uiState.update { it.copy(host = host, connectionResult = null) }
    }

    fun setPortText(port: String) {
        val digitsOnly = port.filter { it.isDigit() }.take(5)
        _uiState.update { it.copy(portText = digitsOnly, connectionResult = null) }
    }

    fun setShareName(share: String) {
        _uiState.update { it.copy(shareName = share, connectionResult = null) }
    }

    fun setUsername(username: String) {
        _uiState.update { it.copy(username = username, connectionResult = null) }
    }

    fun setPassword(password: String) {
        _uiState.update { it.copy(password = password, connectionResult = null) }
    }

    fun setBasePath(basePath: String) {
        _uiState.update { it.copy(basePath = basePath) }
    }

    fun setBufferSizeMb(mb: Int) {
        _uiState.update { it.copy(bufferSizeMb = mb.coerceIn(16, 64)) }
    }

    fun setTurboPrefetch(enabled: Boolean) {
        _uiState.update { it.copy(turboPrefetch = enabled) }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setFilterMode(mode: RouterFileFilter) {
        _uiState.update { it.copy(filterMode = mode) }
    }

    fun setSortMode(mode: RouterFileSort) {
        _uiState.update { it.copy(sortMode = mode) }
    }

    fun dismissPlaybackError() {
        _uiState.update { it.copy(playbackError = null) }
    }

    fun autoDiscoverRouter(context: Context) {
        if (_uiState.value.isDiscoveringRouter) return
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscoveringRouter = true, statusBanner = null) }
            val result = RouterNetworkDiscovery.discoverRouter(context)
            _uiState.update { state ->
                val detectedIp = result.gatewayIp.orEmpty()
                val recommendedProto = when {
                    result.smbOpen -> RouterProtocol.SMB
                    result.ftpOpen -> RouterProtocol.FTP
                    else -> state.protocol
                }
                val newPort = recommendedProto.defaultPort.toString()
                state.copy(
                    isDiscoveringRouter = false,
                    discoveryResult = result,
                    host = if (detectedIp.isNotBlank()) detectedIp else state.host,
                    protocol = recommendedProto,
                    portText = newPort
                )
            }
            // If SMB is open on discovered ASUS router, try auto-enumerating disk shares right away!
            if (result.smbOpen && !result.gatewayIp.isNullOrBlank()) {
                discoverSmbShares(silentIfEmpty = true)
            }
        }
    }

    fun discoverSmbShares(silentIfEmpty: Boolean = false) {
        if (_uiState.value.isDiscoveringShares) return
        val cfg = _uiState.value.toConfig()
        if (cfg.sanitizedHost.isBlank()) {
            _uiState.update { it.copy(statusBanner = "أدخل عنوان IP الراوتر أولاً") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscoveringShares = true, statusBanner = null) }
            val smbCfg = cfg.copy(protocol = RouterProtocol.SMB, port = cfg.effectivePort.takeIf { cfg.protocol == RouterProtocol.SMB } ?: 445)
            repository.routerStorageClient.discoverSmbShares(smbCfg).fold(
                onSuccess = { shares ->
                    _uiState.update { state ->
                        // Never auto-pin shareName to the first folder! Leave blank so user browses ALL shares
                        // freely and never gets trapped inside a single folder upon reopening the app.
                        val banner = when {
                            shares.isNotEmpty() -> "تم العثور على ${shares.size} مجلد مشاركة على القرص ✓ (اترك اسم المشاركة فارغاً لتصفح الكل)"
                            silentIfEmpty -> null
                            else -> "لم تُكتشف مشاركات تلقائياً — اترك اسم المشاركة فارغاً واضغط حفظ وتصفح أو جرّب FTP"
                        }
                        state.copy(
                            isDiscoveringShares = false,
                            discoveredShares = shares,
                            statusBanner = banner
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isDiscoveringShares = false,
                            statusBanner = if (silentIfEmpty) null else RouterStorageClient.formatFriendlyError(err)
                        )
                    }
                }
            )
        }
    }

    fun testConnection() {
        if (_uiState.value.isTestingConnection) return
        val cfg = _uiState.value.toConfig()
        viewModelScope.launch {
            _uiState.update { it.copy(isTestingConnection = true, connectionResult = null, statusBanner = null) }
            val res = repository.routerStorageClient.testConnection(cfg)
            _uiState.update { state ->
                // Preserve user's explicit shareName (do NOT auto-fill it with the first share!)
                state.copy(
                    isTestingConnection = false,
                    connectionResult = res,
                    discoveredShares = if (res.discoveredShares.isNotEmpty()) res.discoveredShares else state.discoveredShares
                )
            }
        }
    }

    fun saveAndBrowse() {
        val state = _uiState.value
        val cfg = state.toConfig(enabledOverride = true)
        if (!RouterPathUtils.isValidHost(cfg.sanitizedHost)) {
            _uiState.update { it.copy(statusBanner = "يرجى إدخال عنوان IP صحيح للراوتر (مثل 192.168.50.1)") }
            return
        }
        viewModelScope.launch {
            repository.saveRouterStorageConfig(cfg)
            _uiState.update {
                it.copy(
                    isSavedConfigured = true,
                    activeTab = RouterScreenTab.BROWSER,
                    currentPath = cfg.sanitizedBasePath,
                    searchQuery = "",
                    browserError = null,
                    statusBanner = null
                )
            }
            loadDirectory(cfg.sanitizedBasePath)
        }
    }

    fun quickSwitchProtocolAndRefresh(newProtocol: RouterProtocol) {
        val state = _uiState.value
        if (state.protocol == newProtocol) return
        val newCfg = state.toConfig(enabledOverride = true).copy(
            protocol = newProtocol,
            port = newProtocol.defaultPort
        )
        viewModelScope.launch {
            if (newCfg.isConfigured) {
                repository.saveRouterStorageConfig(newCfg)
                _uiState.update {
                    it.copy(
                        protocol = newProtocol,
                        portText = newProtocol.defaultPort.toString(),
                        currentPath = "",
                        items = emptyList(),
                        browserError = null
                    )
                }
                loadDirectory("")
            } else {
                _uiState.update {
                    it.copy(
                        protocol = newProtocol,
                        portText = newProtocol.defaultPort.toString(),
                        activeTab = RouterScreenTab.SETUP
                    )
                }
            }
        }
    }

    fun loadDirectory(relativePath: String) {
        val normalized = RouterPathUtils.normalizeRelativePath(relativePath)
        val cfg = _uiState.value.toConfig(enabledOverride = true)
        if (!cfg.isConfigured) {
            _uiState.update {
                it.copy(
                    activeTab = RouterScreenTab.SETUP,
                    browserError = "قم بضبط إعدادات اتصال الراوتر أولاً"
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    currentPath = normalized,
                    isLoadingDir = true,
                    browserError = null,
                    playbackError = null
                )
            }
            repository.routerStorageClient.listDirectory(cfg, normalized).fold(
                onSuccess = { listed ->
                    _uiState.update {
                        it.copy(
                            items = listed,
                            isLoadingDir = false,
                            browserError = null
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoadingDir = false,
                            browserError = RouterStorageClient.formatFriendlyError(err)
                        )
                    }
                }
            )
        }
    }

    fun openFolder(folder: RouterFileItem) {
        if (!folder.isDirectory) return
        _uiState.update { it.copy(searchQuery = "") }
        loadDirectory(folder.fullPath)
    }

    /**
     * Unpins any saved SMB shareName/basePath and jumps straight to the HDD root listing all shares.
     */
    fun exitToAllShares() {
        val state = _uiState.value
        val updatedCfg = state.toConfig(enabledOverride = true).copy(
            shareName = "",
            basePath = ""
        )
        viewModelScope.launch {
            repository.saveRouterStorageConfig(updatedCfg)
            _uiState.update {
                it.copy(
                    shareName = "",
                    basePath = "",
                    currentPath = "",
                    searchQuery = "",
                    browserError = null,
                    playbackError = null
                )
            }
            loadDirectory("")
        }
    }

    /**
     * Navigates up one folder inside the browser.
     * Even if a shareName or basePath was pinned, stepping up at its root cleanly exits to all HDD shares!
     * Returns `true` if handled, `false` only when already at the absolute HDD root.
     */
    fun navigateUp(): Boolean {
        val state = _uiState.value
        if (state.activeTab != RouterScreenTab.BROWSER) return false
        val current = RouterPathUtils.normalizeRelativePath(state.currentPath)
        if (current.isNotEmpty()) {
            val parent = RouterPathUtils.parentPath(current)
            _uiState.update { it.copy(searchQuery = "") }
            loadDirectory(parent)
            return true
        }
        if (state.protocol == RouterProtocol.SMB && state.shareName.isNotBlank()) {
            exitToAllShares()
            return true
        }
        return false
    }

    fun openVideoFile(item: RouterFileItem, onReadyToPlay: () -> Unit) {
        if (!item.isVideo || _uiState.value.openingVideoPath != null) return
        val state = _uiState.value
        val cfg = state.toConfig(enabledOverride = true)
        viewModelScope.launch {
            _uiState.update { it.copy(openingVideoPath = item.fullPath, playbackError = null) }
            repository.startRouterVideoPlayback(cfg, item, state.items).fold(
                onSuccess = {
                    _uiState.update { it.copy(openingVideoPath = null) }
                    onReadyToPlay()
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            openingVideoPath = null,
                            playbackError = RouterStorageClient.formatFriendlyError(err)
                        )
                    }
                }
            )
        }
    }

    fun clearActionToast() {
        _uiState.update { it.copy(actionToast = null) }
    }

    /**
     * Tests real write/delete permissions inside the currently browsed folder on the Router HDD,
     * saves it as the Direct-to-HDD download destination, and activates HDD downloads in 1 tap!
     */
    fun setCurrentFolderAsDownloadTarget() {
        val state = _uiState.value
        if (state.isTestingWrite) return
        val cfg = state.toConfig(enabledOverride = true)
        val normPath = RouterPathUtils.normalizeRelativePath(state.currentPath)

        if (cfg.protocol == RouterProtocol.SMB && cfg.sanitizedShareName.isBlank() && normPath.isBlank()) {
            _uiState.update {
                it.copy(actionToast = "افتح أحد مجلدات القرص (المشاركة) أولاً ثم اضغط تعيين كمجلد للتنزيل")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isTestingWrite = true, writeTestResult = null, actionToast = null) }
            val testRes = repository.testRouterWriteCapability(cfg, normPath)
            if (testRes.writable) {
                repository.saveRouterStorageConfig(cfg.copy(enabled = true))
                repository.saveRouterDownloadSettings(
                    enabled = true,
                    folderPath = normPath,
                    writeVerified = true
                )
                val freeText = testRes.freeSpaceBytes?.let { bytes ->
                    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
                    String.format(Locale.US, " • مساحة حرة %.1f GB", gb)
                }.orEmpty()
                _uiState.update {
                    it.copy(
                        isTestingWrite = false,
                        downloadEnabled = true,
                        downloadFolderPath = normPath,
                        downloadWriteVerified = true,
                        writeTestResult = testRes,
                        actionToast = "تم تعيين «/${normPath.ifBlank { "HDD" }}» للتنزيل المباشر ✓$freeText"
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isTestingWrite = false,
                        writeTestResult = testRes,
                        actionToast = testRes.message
                    )
                }
            }
        }
    }

    fun toggleRouterDownloadEnabled(enabled: Boolean) {
        val state = _uiState.value
        viewModelScope.launch {
            if (!enabled) {
                repository.saveRouterDownloadSettings(
                    enabled = false,
                    folderPath = state.downloadFolderPath,
                    writeVerified = state.downloadWriteVerified
                )
                _uiState.update {
                    it.copy(
                        downloadEnabled = false,
                        actionToast = "تم إيقاف خيار التنزيل إلى قرص الراوتر"
                    )
                }
                return@launch
            }
            val cfg = state.toConfig(enabledOverride = true)
            if (!cfg.isConfigured) {
                _uiState.update { it.copy(actionToast = "اضبط بيانات اتصال الراوتر أولاً") }
                return@launch
            }
            val targetFolder = state.downloadFolderPath.ifBlank { cfg.sanitizedBasePath }
            if (cfg.protocol == RouterProtocol.SMB && cfg.sanitizedShareName.isBlank() && targetFolder.isBlank()) {
                _uiState.update {
                    it.copy(
                        activeTab = RouterScreenTab.BROWSER,
                        actionToast = "افتح مجلد المشاركة المطلوب واضغط «تعيين هذا المجلد للتنزيل»"
                    )
                }
                return@launch
            }
            _uiState.update { it.copy(isTestingWrite = true, writeTestResult = null) }
            val testRes = repository.testRouterWriteCapability(cfg, targetFolder)
            if (testRes.writable) {
                repository.saveRouterStorageConfig(cfg.copy(enabled = true))
                repository.saveRouterDownloadSettings(
                    enabled = true,
                    folderPath = targetFolder,
                    writeVerified = true
                )
                _uiState.update {
                    it.copy(
                        isTestingWrite = false,
                        downloadEnabled = true,
                        downloadFolderPath = targetFolder,
                        downloadWriteVerified = true,
                        writeTestResult = testRes,
                        actionToast = "تم تفعيل التنزيل المباشر إلى قرص الراوتر HDD ✓"
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isTestingWrite = false,
                        downloadEnabled = false,
                        writeTestResult = testRes,
                        actionToast = testRes.message
                    )
                }
            }
        }
    }

    fun testDownloadFolderWrite() {
        val state = _uiState.value
        if (state.isTestingWrite) return
        val cfg = state.toConfig(enabledOverride = true)
        val targetFolder = state.downloadFolderPath.ifBlank { cfg.sanitizedBasePath }
        viewModelScope.launch {
            _uiState.update { it.copy(isTestingWrite = true, writeTestResult = null) }
            val testRes = repository.testRouterWriteCapability(cfg, targetFolder)
            if (testRes.writable) {
                repository.saveRouterDownloadSettings(
                    enabled = state.downloadEnabled,
                    folderPath = targetFolder,
                    writeVerified = true
                )
            }
            _uiState.update {
                it.copy(
                    isTestingWrite = false,
                    downloadWriteVerified = testRes.writable,
                    writeTestResult = testRes
                )
            }
        }
    }

    fun pauseRouterDownload(id: String) {
        viewModelScope.launch { repository.pauseDownload(id) }
    }

    fun resumeRouterDownload(id: String) {
        viewModelScope.launch { repository.resumeDownload(id) }
    }

    fun retryRouterDownload(id: String) {
        viewModelScope.launch { repository.retryDownload(id) }
    }

    fun deleteRouterDownload(id: String) {
        viewModelScope.launch {
            repository.deleteDownload(id)
            _uiState.update { it.copy(actionToast = "تم حذف الملف من قرص الراوتر HDD ✓") }
        }
    }

    fun playCompletedRouterDownload(item: DownloadItemEntity, onReadyToPlay: () -> Unit) {
        if (_uiState.value.openingDownloadId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(openingDownloadId = item.id, playbackError = null) }
            repository.prepareRouterDownloadPlaybackSession(item).fold(
                onSuccess = {
                    _uiState.update { it.copy(openingDownloadId = null) }
                    onReadyToPlay()
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            openingDownloadId = null,
                            actionToast = RouterStorageClient.formatFriendlyError(err)
                        )
                    }
                }
            )
        }
    }

    class Factory(
        private val repository: StreamerRepository,
        private val openSetupDirectly: Boolean
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return RouterStorageViewModel(repository, openSetupDirectly) as T
        }
    }
}
