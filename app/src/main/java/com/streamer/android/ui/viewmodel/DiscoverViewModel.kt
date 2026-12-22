package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.model.DiscoverContentType
import com.streamer.android.data.model.DiscoverFilterState
import com.streamer.android.data.model.DiscoverGenre
import com.streamer.android.data.model.DiscoverRegion
import com.streamer.android.data.model.DiscoverSort
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class DiscoverViewModel(private val repository: StreamerRepository) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _filterState = MutableStateFlow(DiscoverFilterState())
    val filterState: StateFlow<DiscoverFilterState> = _filterState.asStateFlow()

    // Discover browse mode state
    private val _discoverItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val discoverItems: StateFlow<List<MediaItem>> = _discoverItems.asStateFlow()

    private val _isDiscoverLoading = MutableStateFlow(false)
    val isDiscoverLoading: StateFlow<Boolean> = _isDiscoverLoading.asStateFlow()

    private val _isDiscoverLoadingMore = MutableStateFlow(false)
    val isDiscoverLoadingMore: StateFlow<Boolean> = _isDiscoverLoadingMore.asStateFlow()

    private val _discoverHasMore = MutableStateFlow(true)
    val discoverHasMore: StateFlow<Boolean> = _discoverHasMore.asStateFlow()

    private val _discoverError = MutableStateFlow<String?>(null)
    val discoverError: StateFlow<String?> = _discoverError.asStateFlow()

    private val _discoverSourceBadge = MutableStateFlow("")
    val discoverSourceBadge: StateFlow<String> = _discoverSourceBadge.asStateFlow()

    // Search mode state (two-wave progressive streaming, strictly cancellation-safe)
    private val _searchResults = MutableStateFlow<List<MediaItem>>(emptyList())
    val searchResults: StateFlow<List<MediaItem>> = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _isSearchRefining = MutableStateFlow(false)
    val isSearchRefining: StateFlow<Boolean> = _isSearchRefining.asStateFlow()

    private val _searchError = MutableStateFlow<String?>(null)
    val searchError: StateFlow<String?> = _searchError.asStateFlow()

    private val _resolvedArabicQueries = MutableStateFlow<List<String>>(emptyList())
    val resolvedArabicQueries: StateFlow<List<String>> = _resolvedArabicQueries.asStateFlow()

    // Instant autocomplete suggestions
    private val _suggestions = MutableStateFlow<List<MediaItem>>(emptyList())
    val suggestions: StateFlow<List<MediaItem>> = _suggestions.asStateFlow()

    private val _showSuggestions = MutableStateFlow(false)
    val showSuggestions: StateFlow<Boolean> = _showSuggestions.asStateFlow()

    // Persisted recent searches
    val recentSearches: StateFlow<List<String>> = repository.recentSearchesFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private var currentDiscoverPage = 1
    private var currentDiscoverCursor: String? = null
    private var discoverJob: Job? = null
    private var discoverLoadMoreJob: Job? = null
    private var suggestionJob: Job? = null
    private var searchJob: Job? = null

    private val discoverGeneration = AtomicInteger(0)
    private val searchGeneration = AtomicInteger(0)

    init {
        loadDiscoverPage(page = 1, reset = true)
    }

    fun onQueryChange(newQuery: String) {
        _query.value = newQuery
        suggestionJob?.cancel()
        searchJob?.cancel()

        val trimmed = newQuery.trim()
        if (trimmed.isEmpty()) {
            searchGeneration.incrementAndGet()
            _suggestions.value = emptyList()
            _showSuggestions.value = false
            _searchResults.value = emptyList()
            _isSearching.value = false
            _isSearchRefining.value = false
            _searchError.value = null
            _resolvedArabicQueries.value = emptyList()
            if (_discoverItems.value.isEmpty() && !_isDiscoverLoading.value) {
                loadDiscoverPage(page = 1, reset = true)
            }
            return
        }

        // Collapse filter drawer automatically while typing so results & suggestions have maximum space
        if (_filterState.value.isFilterExpanded) {
            _filterState.value = _filterState.value.copy(isFilterExpanded = false)
        }

        // 1) Instant autocomplete suggestions (~180ms debounce)
        if (trimmed.length >= 2) {
            suggestionJob = viewModelScope.launch {
                try {
                    delay(180)
                    val fastSuggestions = repository.fetchSearchSuggestions(
                        query = trimmed,
                        typeFilter = activeSearchTypeFilter()
                    )
                    if (_query.value.trim() == trimmed) {
                        _suggestions.value = fastSuggestions
                        _showSuggestions.value = fastSuggestions.isNotEmpty()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Suggestions are opportunistic; never surface an error
                }
            }
        } else {
            _suggestions.value = emptyList()
            _showSuggestions.value = false
        }

        // 2) Progressive two-wave smart search (~280ms debounce)
        val pendingSuggestion = suggestionJob
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            delay(280)
            // Briefly await the 180ms autocomplete call (capped at 220ms) so streamSmartSearch hits
            // the shared 60s JustWatch/IMDb cache instead of firing duplicate parallel HTTP requests!
            if (pendingSuggestion != null && pendingSuggestion.isActive) {
                kotlinx.coroutines.withTimeoutOrNull(220L) { pendingSuggestion.join() }
            }
            executeProgressiveSearch(
                queryText = trimmed,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = true
            )
        }
    }

    fun submitSearch() {
        val trimmed = _query.value.trim()
        if (trimmed.isBlank()) return
        _showSuggestions.value = false
        recordRecentSearch(trimmed)
        suggestionJob?.cancel()
        searchJob?.cancel()
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            executeProgressiveSearch(
                queryText = trimmed,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = false
            )
        }
    }

    fun onSuggestionFillQuery(title: String) {
        _query.value = title
        _showSuggestions.value = false
        recordRecentSearch(title)
        suggestionJob?.cancel()
        searchJob?.cancel()
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            executeProgressiveSearch(
                queryText = title,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = false
            )
        }
    }

    fun onQuickSearchChipClick(term: String) {
        _query.value = term
        _showSuggestions.value = false
        if (_filterState.value.isFilterExpanded) {
            _filterState.value = _filterState.value.copy(isFilterExpanded = false)
        }
        recordRecentSearch(term)
        suggestionJob?.cancel()
        searchJob?.cancel()
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            executeProgressiveSearch(
                queryText = term,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = false
            )
        }
    }

    fun dismissSuggestions() {
        _showSuggestions.value = false
    }

    fun toggleFilterPanel() {
        _filterState.value = _filterState.value.copy(
            isFilterExpanded = !_filterState.value.isFilterExpanded
        )
    }

    fun setFilterExpanded(expanded: Boolean) {
        if (_filterState.value.isFilterExpanded != expanded) {
            _filterState.value = _filterState.value.copy(isFilterExpanded = expanded)
        }
    }

    fun onContentTypeSelected(type: DiscoverContentType) {
        if (_filterState.value.contentType == type) return
        _filterState.value = _filterState.value.copy(contentType = type)
        loadDiscoverPage(page = 1, reset = true)
        rerunActiveSearchIfNeeded()
    }

    fun onRegionSelected(region: DiscoverRegion) {
        if (_filterState.value.region == region) return
        _filterState.value = _filterState.value.copy(region = region)
        loadDiscoverPage(page = 1, reset = true)
    }

    fun onGenreSelected(genre: DiscoverGenre) {
        if (_filterState.value.genre == genre) return
        _filterState.value = _filterState.value.copy(genre = genre)
        loadDiscoverPage(page = 1, reset = true)
    }

    fun onSortSelected(sort: DiscoverSort) {
        if (_filterState.value.sortBy == sort) return
        _filterState.value = _filterState.value.copy(sortBy = sort)
        loadDiscoverPage(page = 1, reset = true)
    }

    fun resetFilters() {
        val expanded = _filterState.value.isFilterExpanded
        _filterState.value = DiscoverFilterState(isFilterExpanded = expanded)
        loadDiscoverPage(page = 1, reset = true)
        rerunActiveSearchIfNeeded()
    }

    fun retryDiscover() {
        loadDiscoverPage(page = 1, reset = true)
    }

    fun retrySearch() {
        val trimmed = _query.value.trim()
        if (trimmed.isBlank()) return
        searchJob?.cancel()
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            executeProgressiveSearch(
                queryText = trimmed,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = false
            )
        }
    }

    fun loadNextDiscoverPage() {
        if (_query.value.isNotBlank()) return
        if (_isDiscoverLoading.value || _isDiscoverLoadingMore.value || !_discoverHasMore.value) return
        loadDiscoverPage(page = currentDiscoverPage + 1, reset = false)
    }

    fun recordRecentSearch(term: String) {
        val clean = term.trim()
        if (clean.length < 2) return
        viewModelScope.launch {
            runCatching { repository.recordRecentSearch(clean) }
        }
    }

    fun clearRecentSearches() {
        viewModelScope.launch {
            runCatching { repository.clearRecentSearches() }
        }
    }

    private fun activeSearchTypeFilter(): String? = when (_filterState.value.contentType) {
        DiscoverContentType.MOVIE -> "movie"
        DiscoverContentType.SERIES, DiscoverContentType.ANIME -> "series"
        DiscoverContentType.ALL, DiscoverContentType.CARTOON -> null
    }

    private fun rerunActiveSearchIfNeeded() {
        val currentQuery = _query.value.trim()
        if (currentQuery.isBlank()) return
        suggestionJob?.cancel()
        searchJob?.cancel()
        val gen = searchGeneration.incrementAndGet()
        searchJob = viewModelScope.launch {
            executeProgressiveSearch(
                queryText = currentQuery,
                typeFilter = activeSearchTypeFilter(),
                generation = gen,
                keepSuggestionsOpen = _showSuggestions.value
            )
        }
    }

    private fun loadDiscoverPage(page: Int, reset: Boolean) {
        val activeFilter = _filterState.value
        if (reset) {
            discoverJob?.cancel()
            discoverLoadMoreJob?.cancel()
            currentDiscoverPage = 1
            currentDiscoverCursor = null
            _isDiscoverLoading.value = true
            _isDiscoverLoadingMore.value = false
            _discoverError.value = null
            _discoverHasMore.value = true
            val gen = discoverGeneration.incrementAndGet()
            discoverJob = viewModelScope.launch {
                try {
                    val result = repository.discoverMedia(activeFilter, page = 1, afterCursor = null)
                    if (discoverGeneration.get() != gen) return@launch
                    result.fold(
                        onSuccess = { pageData ->
                            _discoverItems.value = pageData.items
                            _discoverHasMore.value = pageData.hasMore
                            _discoverSourceBadge.value = pageData.sourceBadge
                            _discoverError.value = null
                            currentDiscoverPage = pageData.page
                            currentDiscoverCursor = pageData.nextCursor
                        },
                        onFailure = { err ->
                            if (_discoverItems.value.isEmpty()) {
                                _discoverError.value = err.message ?: "تعذر تحميل قائمة الاستكشاف"
                            }
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (discoverGeneration.get() == gen && _discoverItems.value.isEmpty()) {
                        _discoverError.value = t.message ?: "تعذر تحميل قائمة الاستكشاف"
                    }
                } finally {
                    if (discoverGeneration.get() == gen) {
                        _isDiscoverLoading.value = false
                    }
                }
            }
        } else {
            val gen = discoverGeneration.get()
            val cursorForNext = currentDiscoverCursor
            _isDiscoverLoadingMore.value = true
            discoverLoadMoreJob?.cancel()
            discoverLoadMoreJob = viewModelScope.launch {
                try {
                    val result = repository.discoverMedia(
                        filter = activeFilter,
                        page = page,
                        afterCursor = cursorForNext
                    )
                    if (discoverGeneration.get() != gen) return@launch
                    result.fold(
                        onSuccess = { pageData ->
                            val merged = (_discoverItems.value + pageData.items).distinctBy {
                                "${it.type}_${it.id.lowercase(Locale.US)}"
                            }
                            val addedAny = merged.size > _discoverItems.value.size
                            _discoverItems.value = merged
                            _discoverHasMore.value = pageData.hasMore && addedAny
                            currentDiscoverPage = pageData.page
                            currentDiscoverCursor = pageData.nextCursor
                        },
                        onFailure = {
                            _discoverHasMore.value = false
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    if (discoverGeneration.get() == gen) {
                        _discoverHasMore.value = false
                    }
                } finally {
                    if (discoverGeneration.get() == gen) {
                        _isDiscoverLoadingMore.value = false
                    }
                }
            }
        }
    }

    private suspend fun executeProgressiveSearch(
        queryText: String,
        typeFilter: String?,
        generation: Int,
        keepSuggestionsOpen: Boolean
    ) {
        if (searchGeneration.get() != generation) return
        _searchError.value = null
        if (_searchResults.value.isEmpty()) {
            _isSearching.value = true
        }
        _isSearchRefining.value = true

        try {
            var receivedAnyUpdate = false
            repository.streamSmartSearch(queryText, typeFilter).collect { update ->
                if (searchGeneration.get() != generation || _query.value.trim() != queryText) {
                    return@collect
                }
                receivedAnyUpdate = true
                _searchResults.value = update.items
                _resolvedArabicQueries.value = update.resolvedArabicQueries
                if (update.items.isNotEmpty() || update.isComplete) {
                    _isSearching.value = false
                }
                if (update.isComplete) {
                    _isSearchRefining.value = false
                    if (!keepSuggestionsOpen) {
                        _showSuggestions.value = false
                    }
                }
            }
            if (searchGeneration.get() == generation && !receivedAnyUpdate) {
                _searchResults.value = emptyList()
            }
        } catch (ce: CancellationException) {
            // Strictly propagate coroutine cancellation — NEVER render it as a UI error!
            throw ce
        } catch (t: Throwable) {
            if (searchGeneration.get() == generation && _query.value.trim() == queryText) {
                if (_searchResults.value.isEmpty()) {
                    _searchError.value = t.message?.takeIf { it.isNotBlank() }
                        ?: "حدث خطأ أثناء البحث، حاول مرة أخرى"
                }
            }
        } finally {
            if (searchGeneration.get() == generation) {
                _isSearching.value = false
                _isSearchRefining.value = false
            }
        }
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DiscoverViewModel(repository) as T
        }
    }
}
