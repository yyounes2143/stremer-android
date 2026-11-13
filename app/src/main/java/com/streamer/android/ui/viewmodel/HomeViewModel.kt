package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface HomeCatalogUiState {
    data object Loading : HomeCatalogUiState
    data class Success(
        val featured: MediaItem?,
        val sections: List<CatalogSection>
    ) : HomeCatalogUiState
    data class Error(val message: String) : HomeCatalogUiState
}

class HomeViewModel(private val repository: StreamerRepository) : ViewModel() {

    private val _uiState = MutableStateFlow<HomeCatalogUiState>(HomeCatalogUiState.Loading)
    val uiState: StateFlow<HomeCatalogUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    val watchHistory: StateFlow<List<WatchHistoryEntity>> = repository.watchHistoryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val installedAddons: StateFlow<List<InstalledAddonEntity>> = repository.installedAddonsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        loadHome()
    }

    fun loadHome(isUserRefresh: Boolean = false) {
        viewModelScope.launch {
            if (isUserRefresh) _isRefreshing.value = true
            else _uiState.value = HomeCatalogUiState.Loading

            repository.initializeDefaults()
            val result = repository.loadHomeCatalogSections()
            result.fold(
                onSuccess = { sections ->
                    if (sections.isEmpty()) {
                        _uiState.value = HomeCatalogUiState.Error(
                            "Unable to reach Stremio catalog addons. Check your connection or manage addons in Settings."
                        )
                    } else {
                        val hero = sections.firstOrNull()?.items?.firstOrNull()
                        _uiState.value = HomeCatalogUiState.Success(
                            featured = hero,
                            sections = sections
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.value = HomeCatalogUiState.Error(
                        err.message ?: "Failed to load Stremio catalogs"
                    )
                }
            )
            _isRefreshing.value = false
        }
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return HomeViewModel(repository) as T
        }
    }
}
