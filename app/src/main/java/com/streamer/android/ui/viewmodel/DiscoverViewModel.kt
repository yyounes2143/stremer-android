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

    private var searchJob: Job? = null

    fun onQueryChange(newQuery: String) {
        _query.value = newQuery
        searchJob?.cancel()
        if (newQuery.isBlank()) {
            _uiState.value = DiscoverUiState.Idle
            return
        }
        searchJob = viewModelScope.launch {
            delay(400)
            executeSearch(newQuery, _selectedType.value)
        }
    }

    fun onTypeFilterSelected(type: String?) {
        _selectedType.value = type
        val currentQuery = _query.value
        if (currentQuery.isNotBlank()) {
            searchJob?.cancel()
            searchJob = viewModelScope.launch {
                executeSearch(currentQuery, type)
            }
        }
    }

    fun submitSearch() {
        val currentQuery = _query.value
        if (currentQuery.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(currentQuery, _selectedType.value)
        }
    }

    private suspend fun executeSearch(queryText: String, typeFilter: String?) {
        _uiState.value = DiscoverUiState.Searching
        repository.searchAcrossAddons(queryText, typeFilter).fold(
            onSuccess = { items ->
                _uiState.value = DiscoverUiState.Results(items)
            },
            onFailure = { err ->
                _uiState.value = DiscoverUiState.Error(err.message ?: "Search failed")
            }
        )
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DiscoverViewModel(repository) as T
        }
    }
}
