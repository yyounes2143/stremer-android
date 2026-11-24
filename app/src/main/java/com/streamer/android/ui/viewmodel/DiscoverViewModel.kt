package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface DiscoverUiState {
    data object Idle : DiscoverUiState
    data object Searching : DiscoverUiState
    data class Results(val items: List<MediaItem>) : DiscoverUiState
    data class Error(val message: String) : DiscoverUiState
}

class DiscoverViewModel(private val repository: StreamerRepository) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _selectedType = MutableStateFlow<String?>(null)
    val selectedType: StateFlow<String?> = _selectedType.asStateFlow()

    private val _uiState = MutableStateFlow<DiscoverUiState>(DiscoverUiState.Idle)
    val uiState: StateFlow<DiscoverUiState> = _uiState.asStateFlow()

    private val _suggestions = MutableStateFlow<List<MediaItem>>(emptyList())
    val suggestions: StateFlow<List<MediaItem>> = _suggestions.asStateFlow()

    private val _showSuggestions = MutableStateFlow(false)
    val showSuggestions: StateFlow<Boolean> = _showSuggestions.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()

    private var suggestionJob: Job? = null
    private var searchJob: Job? = null

    fun onQueryChange(newQuery: String) {
        _query.value = newQuery
        suggestionJob?.cancel()
        searchJob?.cancel()

        val trimmed = newQuery.trim()
        if (trimmed.isEmpty()) {
            _suggestions.value = emptyList()
            _showSuggestions.value = false
            _isRefreshing.value = false
            _uiState.value = DiscoverUiState.Idle
            return
        }

        // 1) Instant live suggestions (~180ms debounce) while typing
        if (trimmed.length >= 2) {
            _showSuggestions.value = true
            suggestionJob = viewModelScope.launch {
                delay(180)
                val fastSuggestions = repository.fetchSearchSuggestions(trimmed, _selectedType.value)
                if (_query.value.trim() == trimmed) {
                    _suggestions.value = fastSuggestions
                    _showSuggestions.value = fastSuggestions.isNotEmpty()
                }
            }
        } else {
            _suggestions.value = emptyList()
            _showSuggestions.value = false
        }

        // 2) Full multi-source search (~420ms debounce)
        searchJob = viewModelScope.launch {
            delay(420)
            executeSearch(trimmed, _selectedType.value, keepSuggestionsOpen = true)
        }
    }

    fun onTypeFilterSelected(type: String?) {
        _selectedType.value = type
        val currentQuery = _query.value.trim()
        if (currentQuery.isNotBlank()) {
            suggestionJob?.cancel()
            searchJob?.cancel()
            suggestionJob = viewModelScope.launch {
                if (currentQuery.length >= 2 && _showSuggestions.value) {
                    _suggestions.value = repository.fetchSearchSuggestions(currentQuery, type)
                }
            }
            searchJob = viewModelScope.launch {
                executeSearch(currentQuery, type, keepSuggestionsOpen = _showSuggestions.value)
            }
        }
    }

    fun onSuggestionFillQuery(title: String) {
        _query.value = title
        _showSuggestions.value = false
        recordRecentSearch(title)
        suggestionJob?.cancel()
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(title, _selectedType.value, keepSuggestionsOpen = false)
        }
    }

    fun onQuickSearchChipClick(term: String) {
        _query.value = term
        _showSuggestions.value = false
        recordRecentSearch(term)
        suggestionJob?.cancel()
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(term, _selectedType.value, keepSuggestionsOpen = false)
        }
    }

    fun dismissSuggestions() {
        _showSuggestions.value = false
    }

    fun submitSearch() {
        val currentQuery = _query.value.trim()
        if (currentQuery.isBlank()) return
        _showSuggestions.value = false
        recordRecentSearch(currentQuery)
        suggestionJob?.cancel()
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(currentQuery, _selectedType.value, keepSuggestionsOpen = false)
        }
    }

    fun recordRecentSearch(term: String) {
        val clean = term.trim()
        if (clean.length < 2) return
        val updated = (listOf(clean) + _recentSearches.value.filterNot { it.equals(clean, ignoreCase = true) }).take(8)
        _recentSearches.value = updated
    }

    private suspend fun executeSearch(
        queryText: String,
        typeFilter: String?,
        keepSuggestionsOpen: Boolean
    ) {
        val hadResults = _uiState.value is DiscoverUiState.Results
        if (!hadResults) {
            _uiState.value = DiscoverUiState.Searching
        }
        _isRefreshing.value = true

        repository.searchAcrossAddons(queryText, typeFilter).fold(
            onSuccess = { items ->
                if (_query.value.trim() == queryText) {
                    _uiState.value = DiscoverUiState.Results(items)
                    if (!keepSuggestionsOpen) {
                        _showSuggestions.value = false
                    }
                }
            },
            onFailure = { err ->
                if (_query.value.trim() == queryText) {
                    _uiState.value = DiscoverUiState.Error(err.message ?: "Search failed")
                }
            }
        )
        _isRefreshing.value = false
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DiscoverViewModel(repository) as T
        }
    }
}
