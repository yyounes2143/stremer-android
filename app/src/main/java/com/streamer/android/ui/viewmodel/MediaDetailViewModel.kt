package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface DetailUiState {
    data object Loading : DetailUiState
    data class Success(val detail: MediaDetail) : DetailUiState
    data class Error(val message: String) : DetailUiState
}

class MediaDetailViewModel(
    private val repository: StreamerRepository,
    private val mediaType: String,
    private val mediaId: String,
    private val initialTitle: String,
    private val initialPosterUrl: String
) : ViewModel() {

    private val _detailState = MutableStateFlow<DetailUiState>(DetailUiState.Loading)
    val detailState: StateFlow<DetailUiState> = _detailState.asStateFlow()

    val isFavorite: StateFlow<Boolean> = repository.observeIsFavorite(mediaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    private val _streams = MutableStateFlow<List<ResolvedStream>>(emptyList())
    val streams: StateFlow<List<ResolvedStream>> = _streams.asStateFlow()

    private val _isLoadingStreams = MutableStateFlow(false)
    val isLoadingStreams: StateFlow<Boolean> = _isLoadingStreams.asStateFlow()

    private val _activeStreamTargetTitle = MutableStateFlow<String?>(null)
    val activeStreamTargetTitle: StateFlow<String?> = _activeStreamTargetTitle.asStateFlow()

    private val _activeEpisodeId = MutableStateFlow("")
    val activeEpisodeId: StateFlow<String> = _activeEpisodeId.asStateFlow()

    private val _subtitles = MutableStateFlow<List<SubtitleTrack>>(emptyList())
    val subtitles: StateFlow<List<SubtitleTrack>> = _subtitles.asStateFlow()

    init {
        loadDetail()
    }

    fun loadDetail() {
        viewModelScope.launch {
            _detailState.value = DetailUiState.Loading
            repository.loadMediaDetail(mediaType, mediaId).fold(
                onSuccess = { detail ->
                    _detailState.value = DetailUiState.Success(detail)
                },
                onFailure = {
                    val fallback = MediaDetail(
                        item = MediaItem(
                            id = mediaId,
                            type = mediaType,
                            title = initialTitle,
                            posterUrl = initialPosterUrl.ifBlank { null },
                            backgroundUrl = initialPosterUrl.ifBlank { null },
                            year = null,
                            rating = null,
                            description = "Metadata unavailable offline. You can still resolve streams from installed Stremio addons."
                        ),
                        runtime = null,
                        cast = emptyList(),
                        directors = emptyList(),
                        episodes = emptyList()
                    )
                    _detailState.value = DetailUiState.Success(fallback)
                }
            )
        }
    }

    fun toggleFavorite() {
        val current = (_detailState.value as? DetailUiState.Success)?.detail?.item ?: return
        viewModelScope.launch {
            repository.toggleFavorite(current)
        }
    }

    fun resolveStreamsFor(targetId: String, targetTitle: String, episodeId: String = "") {
        viewModelScope.launch {
            _activeStreamTargetTitle.value = targetTitle
            _activeEpisodeId.value = episodeId
            _isLoadingStreams.value = true
            _streams.value = emptyList()
            _subtitles.value = emptyList()

            val resolved = repository.resolveStreams(mediaType, targetId)
            val subs = repository.fetchSubtitles(mediaType, targetId)
            _streams.value = resolved
            _subtitles.value = subs
            _isLoadingStreams.value = false
        }
    }

    class Factory(
        private val repository: StreamerRepository,
        private val mediaType: String,
        private val mediaId: String,
        private val initialTitle: String,
        private val initialPosterUrl: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MediaDetailViewModel(
                repository,
                mediaType,
                mediaId,
                initialTitle,
                initialPosterUrl
            ) as T
        }
    }
}
