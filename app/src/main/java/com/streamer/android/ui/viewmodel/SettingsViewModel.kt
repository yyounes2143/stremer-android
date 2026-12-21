package com.streamer.android.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel(private val repository: StreamerRepository) : ViewModel() {

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow
        .catch { emit(UserPreferences()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    val installedAddons: StateFlow<List<InstalledAddonEntity>> = repository.installedAddonsFlow
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _addonMessage = MutableStateFlow<String?>(null)
    val addonMessage: StateFlow<String?> = _addonMessage.asStateFlow()

    private val _isInstallingAddon = MutableStateFlow(false)
    val isInstallingAddon: StateFlow<Boolean> = _isInstallingAddon.asStateFlow()

    private val _verifyingProvider = MutableStateFlow<ResolverProvider?>(null)
    val verifyingProvider: StateFlow<ResolverProvider?> = _verifyingProvider.asStateFlow()

    private val _resolverMessage = MutableStateFlow<String?>(null)
    val resolverMessage: StateFlow<String?> = _resolverMessage.asStateFlow()

    private val _traktMessage = MutableStateFlow<String?>(null)
    val traktMessage: StateFlow<String?> = _traktMessage.asStateFlow()

    private val _subsourceMessage = MutableStateFlow<String?>(null)
    val subsourceMessage: StateFlow<String?> = _subsourceMessage.asStateFlow()

    private val _isVerifyingSubsource = MutableStateFlow(false)
    val isVerifyingSubsource: StateFlow<Boolean> = _isVerifyingSubsource.asStateFlow()

    val torrServerStatus = repository.torrServerStatusFlow

    private val _isTestingTorrServer = MutableStateFlow(false)
    val isTestingTorrServer: StateFlow<Boolean> = _isTestingTorrServer.asStateFlow()

    private val _torrServerMessage = MutableStateFlow<String?>(null)
    val torrServerMessage: StateFlow<String?> = _torrServerMessage.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.initializeDefaults() }
        }
    }

    fun installAddon(url: String) {
        if (url.isBlank()) {
            _addonMessage.value = "Paste a valid Stremio addon manifest URL."
            return
        }
        viewModelScope.launch {
            _isInstallingAddon.value = true
            _addonMessage.value = null
            repository.installAddonByUrl(url).fold(
                onSuccess = { addon ->
                    _addonMessage.value = "Installed ${addon.name} v${addon.version}"
                },
                onFailure = { err ->
                    _addonMessage.value = "Install failed: ${err.message}"
                }
            )
            _isInstallingAddon.value = false
        }
    }

    fun toggleAddon(manifestUrl: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.toggleAddon(manifestUrl, enabled)
        }
    }

    fun removeAddon(manifestUrl: String) {
        viewModelScope.launch {
            repository.removeAddon(manifestUrl)
            _addonMessage.value = "Addon removed"
        }
    }

    fun verifyAndSaveResolver(provider: ResolverProvider, apiKey: String) {
        viewModelScope.launch {
            _verifyingProvider.value = provider
            _resolverMessage.value = null
            repository.saveAndVerifyResolver(provider, apiKey).fold(
                onSuccess = { summary ->
                    _resolverMessage.value = "${provider.displayName}: $summary"
                },
                onFailure = { err ->
                    _resolverMessage.value = "${provider.displayName}: ${err.message}"
                }
            )
            _verifyingProvider.value = null
        }
    }

    fun clearResolver(provider: ResolverProvider) {
        viewModelScope.launch {
            repository.clearResolverKey(provider)
            _resolverMessage.value = "${provider.displayName} key cleared"
        }
    }

    fun setAppLanguage(langCode: String) {
        viewModelScope.launch { repository.setAppLanguage(langCode) }
    }

    fun setSubtitleLanguage(langCode: String) {
        viewModelScope.launch { repository.setSubtitleLanguage(langCode) }
    }

    fun setSubtitleScale(scale: Float) {
        viewModelScope.launch { repository.setSubtitleScale(scale) }
    }

    fun setSubtitleFontId(fontId: Int) {
        viewModelScope.launch { repository.setSubtitleFontId(fontId) }
    }

    fun setDownloadSubtitleMaxCount(count: Int) {
        viewModelScope.launch { repository.setDownloadSubtitleMaxCount(count) }
    }

    fun setPreferExternalPlayer(prefer: Boolean) {
        viewModelScope.launch { repository.setPreferExternalPlayer(prefer) }
    }

    fun setAutoPlayNext(autoPlay: Boolean) {
        viewModelScope.launch { repository.setAutoPlayNext(autoPlay) }
    }

    fun setContinueWatchingAutoAdvance(autoAdvance: Boolean) {
        viewModelScope.launch { repository.setContinueWatchingAutoAdvance(autoAdvance) }
    }

    fun setSeasonZeroMode(mode: String) {
        viewModelScope.launch { repository.setSeasonZeroMode(mode) }
    }

    fun setHttpDownloadSegments(count: Int) {
        viewModelScope.launch { repository.setHttpDownloadSegments(count.coerceIn(2, 16)) }
    }

    fun setTorrentDownloadEngine(engine: String) {
        viewModelScope.launch { repository.setTorrentDownloadEngine(engine) }
    }

    fun setMaxConcurrentDownloads(count: Int) {
        viewModelScope.launch { repository.setMaxConcurrentDownloads(count.coerceIn(1, 6)) }
    }

    fun setTurboNetworkMode(mode: String) {
        viewModelScope.launch { repository.setTurboNetworkMode(mode) }
    }

    fun setWarmDhtOnStartup(enabled: Boolean) {
        viewModelScope.launch { repository.setWarmDhtOnStartup(enabled) }
    }

    fun setTorrentEngineMode(mode: String) {
        viewModelScope.launch { repository.setTorrentEngineMode(mode) }
    }

    fun setTorrServeUrl(url: String) {
        viewModelScope.launch { repository.setTorrServeUrl(url) }
    }

    fun setTorrServeAutoTune(enabled: Boolean) {
        viewModelScope.launch { repository.setTorrServeAutoTune(enabled) }
    }

    fun testAndTuneTorrServer(url: String?, applyAutoTune: Boolean) {
        viewModelScope.launch {
            _isTestingTorrServer.value = true
            _torrServerMessage.value = null
            val status = repository.testAndTuneTorrServer(url, applyAutoTune)
            _torrServerMessage.value = if (status.isAvailable) {
                val tunedSuffix = if (status.tunedForInstantStart) " • مضبوط للبث الفوري ✓" else ""
                "متصل بـ Webtor-Core المدمج (${status.version}) خلال ${status.latencyMs}ms$tunedSuffix"
            } else {
                status.errorMessage?.takeIf { it.isNotBlank() }
                    ?: "تعذّر تشغيل محرك Webtor-Core المدمج حالياً."
            }
            _isTestingTorrServer.value = false
        }
    }

    fun onCustomDownloadFolderSelected(treeUri: Uri) {
        viewModelScope.launch {
            val label = repository.downloadStorageManager.extractDisplayNameFromTreeUri(treeUri)
            repository.confirmCustomDownloadFolderAndResumePending(treeUri.toString(), label)
        }
    }

    fun resetDownloadFolderToDefault() {
        viewModelScope.launch {
            repository.confirmDefaultDownloadFolderAndResumePending()
        }
    }

    fun getFriendlyFolderLabel(prefs: UserPreferences): String =
        runCatching {
            repository.downloadStorageManager.getFriendlyFolderLabel(
                prefs.customDownloadTreeUri,
                prefs.customDownloadDisplayName
            )
        }.getOrDefault("Downloads/Streamer")

    fun checkStorageStatus(prefs: UserPreferences): StorageAccessStatus =
        runCatching {
            repository.downloadStorageManager.checkStorageWriteAccess(
                prefs.customDownloadTreeUri,
                prefs.downloadStorageConfirmed
            )
        }.getOrDefault(StorageAccessStatus.NEEDS_SETUP)

    suspend fun checkStorageStatusAsync(prefs: UserPreferences): StorageAccessStatus =
        withContext(Dispatchers.IO) {
            checkStorageStatus(prefs)
        }

    fun saveTrakt(username: String, clientId: String, accessToken: String) {
        viewModelScope.launch {
            _traktMessage.value = null
            repository.saveAndSyncTrakt(username, clientId, accessToken).fold(
                onSuccess = { items ->
                    _traktMessage.value = "Trakt connected! Synced ${items.size} watchlist items."
                },
                onFailure = { err ->
                    _traktMessage.value = "Saved credentials. Sync note: ${err.message}"
                }
            )
        }
    }

    fun saveSubsourceApiKey(apiKey: String) {
        viewModelScope.launch {
            _isVerifyingSubsource.value = true
            _subsourceMessage.value = null
            repository.saveAndVerifySubsourceApiKey(apiKey).fold(
                onSuccess = { msg -> _subsourceMessage.value = msg },
                onFailure = { err -> _subsourceMessage.value = err.message ?: "تعذر التحقق من مفتاح SubSource" }
            )
            _isVerifyingSubsource.value = false
        }
    }

    fun clearSubsourceApiKey() {
        viewModelScope.launch {
            repository.clearSubsourceApiKey()
            _subsourceMessage.value = "تم مسح مفتاح SubSource API"
        }
    }

    fun clearMessages() {
        _addonMessage.value = null
        _resolverMessage.value = null
        _traktMessage.value = null
        _subsourceMessage.value = null
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(repository) as T
        }
    }
}
