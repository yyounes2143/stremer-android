package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.FavoriteEntity
import com.streamer.android.data.local.FollowedPersonEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class LibraryViewModel(private val repository: StreamerRepository) : ViewModel() {

    val favorites: StateFlow<List<FavoriteEntity>> = repository.favoritesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val followedPeople: StateFlow<List<FollowedPersonEntity>> = repository.followedPeopleFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val watchHistory: StateFlow<List<WatchHistoryEntity>> = repository.watchHistoryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    private val _traktItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val traktItems: StateFlow<List<MediaItem>> = _traktItems.asStateFlow()

    private val _traktStatus = MutableStateFlow<String?>(null)
    val traktStatus: StateFlow<String?> = _traktStatus.asStateFlow()

    private val _isSyncingTrakt = MutableStateFlow(false)
    val isSyncingTrakt: StateFlow<Boolean> = _isSyncingTrakt.asStateFlow()

    fun removeFavorite(id: String) {
        viewModelScope.launch {
            repository.removeFavorite(id)
        }
    }

    fun unfollowPerson(personKey: String) {
        viewModelScope.launch {
            repository.unfollowPerson(personKey)
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.clearWatchHistory()
        }
    }

    fun syncTraktWatchlist() {
        val prefs = preferences.value
        if (prefs.traktUsername.isBlank() || prefs.traktClientId.isBlank()) {
            _traktStatus.value = "Configure your Trakt username & Client ID in Settings first."
            return
        }
        viewModelScope.launch {
            _isSyncingTrakt.value = true
            _traktStatus.value = null
            repository.saveAndSyncTrakt(
                username = prefs.traktUsername,
                clientId = prefs.traktClientId,
                accessToken = prefs.traktAccessToken
            ).fold(
                onSuccess = { items ->
                    _traktItems.value = items
                    _traktStatus.value = if (items.isEmpty()) {
                        "Connected to @${prefs.traktUsername} • Watchlist is empty"
                    } else {
                        "Synced ${items.size} items from @${prefs.traktUsername}"
                    }
                },
                onFailure = { err ->
                    _traktStatus.value = err.message ?: "Trakt sync failed"
                }
            )
            _isSyncingTrakt.value = false
        }
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return LibraryViewModel(repository) as T
        }
    }
}
