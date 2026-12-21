package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.model.EpisodeReleaseCardItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AnimeReleasesUiState(
    val items: List<EpisodeReleaseCardItem> = emptyList(),
    val isInitialLoading: Boolean = true,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = true,
    val selectedDaysRange: Int = 60,
    val searchQuery: String = "",
    val onlyInLibrary: Boolean = false,
    val errorMessage: String? = null
)

class AnimeReleasesViewModel(
    private val repository: StreamerRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(AnimeReleasesUiState())
    val uiState: StateFlow<AnimeReleasesUiState> = _uiState.asStateFlow()

    private var nextAniListPage: Int = 1
    private var anchorNowEpochSec: Long = java.time.Instant.now().epochSecond
    private var loadJob: Job? = null

    init {
        loadInitial(daysRange = 60)
    }

    fun selectDaysRange(days: Int) {
        val clamped = days.coerceIn(1, 90)
        if (_uiState.value.selectedDaysRange == clamped && _uiState.value.items.isNotEmpty()) return
        loadInitial(daysRange = clamped)
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun toggleOnlyInLibrary() {
        _uiState.update { it.copy(onlyInLibrary = !it.onlyInLibrary) }
    }

    fun refresh() {
        loadInitial(daysRange = _uiState.value.selectedDaysRange)
    }

    private fun loadInitial(daysRange: Int) {
        loadJob?.cancel()
        nextAniListPage = 1
        anchorNowEpochSec = java.time.Instant.now().epochSecond
        _uiState.update {
            it.copy(
                selectedDaysRange = daysRange,
                items = emptyList(),
                isInitialLoading = true,
                isLoadingMore = false,
                hasMore = true,
                errorMessage = null
            )
        }
        loadJob = viewModelScope.launch {
            val favs = repository.favoritesFlow.first()
            val hist = repository.watchHistoryFlow.first()
            val pageResult = repository.loadRecentAnimeReleasesPage(
                startPage = 1,
                daysBack = daysRange,
                favorites = favs,
                history = hist,
                anchorNowEpochSec = anchorNowEpochSec,
                minItemsPerBatch = 24
            )
            nextAniListPage = pageResult.nextPage
            _uiState.update {
                it.copy(
                    items = pageResult.items,
                    isInitialLoading = false,
                    hasMore = pageResult.hasNextPage,
                    errorMessage = if (pageResult.items.isEmpty() && !pageResult.hasNextPage) null else null
                )
            }
        }
    }

    fun loadNextPage() {
        val current = _uiState.value
        if (current.isInitialLoading || current.isLoadingMore || !current.hasMore) return

        _uiState.update { it.copy(isLoadingMore = true) }
        viewModelScope.launch {
            val favs = repository.favoritesFlow.first()
            val hist = repository.watchHistoryFlow.first()
            val pageResult = repository.loadRecentAnimeReleasesPage(
                startPage = nextAniListPage,
                daysBack = current.selectedDaysRange,
                favorites = favs,
                history = hist,
                anchorNowEpochSec = anchorNowEpochSec,
                minItemsPerBatch = 24
            )
            nextAniListPage = pageResult.nextPage
            _uiState.update { state ->
                val merged = (state.items + pageResult.items)
                    .distinctBy { "${it.mediaId}:${it.episode}" }
                    .sortedByDescending { it.airingAtEpochSec ?: 0L }
                state.copy(
                    items = merged,
                    isLoadingMore = false,
                    hasMore = pageResult.hasNextPage
                )
            }
        }
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AnimeReleasesViewModel(repository) as T
        }
    }
}
