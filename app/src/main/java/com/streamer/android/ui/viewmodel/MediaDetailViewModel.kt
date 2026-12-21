package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.PreferredSeriesSourceEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.LocalizedMediaContent
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.PersonCredit
import com.streamer.android.data.remote.MediaEnrichmentClient
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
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
    private val initialPosterUrl: String,
    private val preferredSourceAddonUrl: String = ""
) : ViewModel() {

    private val _detailState = MutableStateFlow<DetailUiState>(DetailUiState.Loading)
    val detailState: StateFlow<DetailUiState> = _detailState.asStateFlow()

    // Arabic-first details by default with one-tap toggle back to original English
    private val _showArabicDetails = MutableStateFlow(true)
    val showArabicDetails: StateFlow<Boolean> = _showArabicDetails.asStateFlow()

    private val _localizedContent = MutableStateFlow<LocalizedMediaContent?>(null)
    val localizedContent: StateFlow<LocalizedMediaContent?> = _localizedContent.asStateFlow()

    private val _isLocalizingArabic = MutableStateFlow(false)
    val isLocalizingArabic: StateFlow<Boolean> = _isLocalizingArabic.asStateFlow()

    private val _peopleCredits = MutableStateFlow<List<PersonCredit>>(emptyList())
    val peopleCredits: StateFlow<List<PersonCredit>> = _peopleCredits.asStateFlow()

    private val _similarItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val similarItems: StateFlow<List<MediaItem>> = _similarItems.asStateFlow()

    private val _isLoadingSimilar = MutableStateFlow(false)
    val isLoadingSimilar: StateFlow<Boolean> = _isLoadingSimilar.asStateFlow()

    private val translatedSeasons = mutableSetOf<Int>()

    private val _activeMediaId = MutableStateFlow(mediaId)

    @OptIn(ExperimentalCoroutinesApi::class)
    val isFavorite: StateFlow<Boolean> = _activeMediaId
        .flatMapLatest { id ->
            if (id.isBlank()) flowOf(false) else repository.observeIsFavorite(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    @OptIn(ExperimentalCoroutinesApi::class)
    val preferredSource: StateFlow<PreferredSeriesSourceEntity?> = _activeMediaId
        .flatMapLatest { id ->
            if ((mediaType.equals("series", ignoreCase = true) || mediaType.equals("anime", ignoreCase = true)) && id.isNotBlank()) {
                repository.observePreferredSource(id)
            } else {
                flowOf(null)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    init {
        loadDetail()
    }

    fun loadDetail() {
        viewModelScope.launch {
            _detailState.value = DetailUiState.Loading
            repository.loadMediaDetail(
                type = mediaType,
                id = mediaId,
                preferredBaseUrl = preferredSourceAddonUrl.takeIf { it.isNotBlank() }
            ).fold(
                onSuccess = { detail ->
                    if (detail.item.id.isNotBlank() && detail.item.id != _activeMediaId.value) {
                        _activeMediaId.value = detail.item.id
                    }
                    if (detail.episodes.isNotEmpty()) {
                        repository.setActiveSeriesEpisodes(detail.episodes)
                    }
                    _detailState.value = DetailUiState.Success(detail)

                    // Populate instant local Arabic genres/runtime & initial person cards immediately
                    _localizedContent.value = LocalizedMediaContent(
                        genresArabic = detail.item.genres.map { MediaEnrichmentClient.localizeGenreToArabic(it) },
                        runtimeArabic = detail.runtime?.let { MediaEnrichmentClient.localizeRuntimeToArabic(it) }
                    )
                    _peopleCredits.value = buildBasePeopleList(detail.directors, detail.cast)

                    // Launch parallel non-blocking enrichments
                    launchArabicLocalization(detail)
                    launchPeoplePortraitsEnrichment(detail)
                    launchSimilarMediaDiscovery(detail)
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

    private fun buildBasePeopleList(directors: List<String>, cast: List<String>): List<PersonCredit> {
        val list = mutableListOf<PersonCredit>()
        val seen = mutableSetOf<String>()
        directors.map { it.trim() }.filter { it.isNotBlank() }.take(3).forEach { name ->
            if (seen.add(name.lowercase())) {
                list.add(PersonCredit(name = name, role = "director"))
            }
        }
        cast.map { it.trim() }.filter { it.isNotBlank() }.take(10).forEach { name ->
            if (seen.add(name.lowercase())) {
                list.add(PersonCredit(name = name, role = "actor"))
            }
        }
        return list
    }

    private fun launchArabicLocalization(detail: MediaDetail) {
        viewModelScope.launch {
            _isLocalizingArabic.value = true
            runCatching {
                val localized = repository.localizeMediaDetailToArabic(detail)
                _localizedContent.value = localized
                val seasonsSorted = detail.episodes.map { it.season }.distinct().sorted()
                val firstSeason = detail.initialSelectedSeason?.takeIf { it in seasonsSorted }
                    ?: seasonsSorted.firstOrNull { it > 0 }
                    ?: seasonsSorted.firstOrNull()
                if (firstSeason != null) {
                    translateSeasonEpisodesIfNeeded(firstSeason)
                }
            }
            _isLocalizingArabic.value = false
        }
    }

    fun translateSeasonEpisodesIfNeeded(season: Int) {
        val detail = (_detailState.value as? DetailUiState.Success)?.detail ?: return
        if (!_showArabicDetails.value) return
        if (!translatedSeasons.add(season)) return
        val seasonEps = detail.episodes.filter { it.season == season }
        if (seasonEps.isEmpty()) return

        viewModelScope.launch {
            val currentMap = _localizedContent.value?.episodeOverviewsArabic.orEmpty()
            val updatedMap = runCatching {
                repository.translateSeasonEpisodesToArabic(seasonEps, currentMap)
            }.getOrElse { currentMap }
            val current = _localizedContent.value ?: LocalizedMediaContent()
            _localizedContent.value = current.copy(episodeOverviewsArabic = updatedMap)
        }
    }

    private fun launchPeoplePortraitsEnrichment(detail: MediaDetail) {
        if (detail.directors.isEmpty() && detail.cast.isEmpty()) return
        viewModelScope.launch {
            runCatching {
                val enriched = repository.enrichPeopleCredits(detail.directors, detail.cast)
                if (enriched.isNotEmpty()) {
                    _peopleCredits.value = enriched
                }
            }
        }
    }

    private fun launchSimilarMediaDiscovery(detail: MediaDetail) {
        viewModelScope.launch {
            _isLoadingSimilar.value = true
            runCatching {
                _similarItems.value = repository.fetchSimilarMedia(detail)
            }
            _isLoadingSimilar.value = false
        }
    }

    fun toggleDetailLanguage() {
        _showArabicDetails.value = !_showArabicDetails.value
    }

    fun toggleFavorite() {
        val current = (_detailState.value as? DetailUiState.Success)?.detail?.item ?: return
        viewModelScope.launch {
            repository.toggleFavorite(current)
        }
    }

    fun clearPreferredSource() {
        val isEpisodic = mediaType.equals("series", ignoreCase = true) || mediaType.equals("anime", ignoreCase = true)
        if (!isEpisodic) return
        viewModelScope.launch {
            repository.clearPreferredSource(_activeMediaId.value)
        }
    }

    class Factory(
        private val repository: StreamerRepository,
        private val mediaType: String,
        private val mediaId: String,
        private val initialTitle: String,
        private val initialPosterUrl: String,
        private val preferredSourceAddonUrl: String = ""
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MediaDetailViewModel(
                repository,
                mediaType,
                mediaId,
                initialTitle,
                initialPosterUrl,
                preferredSourceAddonUrl
            ) as T
        }
    }
}
