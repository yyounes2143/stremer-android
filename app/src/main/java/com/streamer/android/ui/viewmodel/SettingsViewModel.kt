package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(private val repository: StreamerRepository) : ViewModel() {

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    val installedAddons: StateFlow<List<InstalledAddonEntity>> = repository.installedAddonsFlow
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

    init {
        viewModelScope.launch {
            repository.initializeDefaults()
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

    fun setPreferExternalPlayer(prefer: Boolean) {
        viewModelScope.launch { repository.setPreferExternalPlayer(prefer) }
    }

    fun setAutoPlayNext(autoPlay: Boolean) {
        viewModelScope.launch { repository.setAutoPlayNext(autoPlay) }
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

    fun clearMessages() {
        _addonMessage.value = null
        _resolverMessage.value = null
        _traktMessage.value = null
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(repository) as T
        }
    }
}
