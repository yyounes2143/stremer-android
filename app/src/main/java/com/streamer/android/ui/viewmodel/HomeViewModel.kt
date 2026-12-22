package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.EpisodeReleaseCardItem
import com.streamer.android.data.model.LibraryUpdateFilter
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.TodayAnimeScheduleResult
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

sealed interface HomeCatalogUiState {
    data object Loading : HomeCatalogUiState
    data class Success(
        val featured: MediaItem?,
        val featuredItems: List<MediaItem> = listOfNotNull(featured),
        val sections: List<CatalogSection>
    ) : HomeCatalogUiState
    data class Error(val message: String) : HomeCatalogUiState
}

/**
 * Unified Continue Watching item for the Home Screen.
 * Seamlessly merges online streaming watch history with started offline downloads so users
 * can immediately resume local downloaded movies & episodes right from Home!
 */
data class ContinueWatchingUiItem(
    val key: String,
    val mediaId: String,
    val type: String,
    val title: String,
    val subtitle: String?,
    val posterUrl: String?,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val isOfflineDownload: Boolean = false,
    val offlineDownload: DownloadItemEntity? = null,
    val historyEntry: WatchHistoryEntity? = null
) {
    fun toWatchHistoryPreview(): WatchHistoryEntity = historyEntry ?: WatchHistoryEntity(
        mediaKey = key,
        mediaId = mediaId,
        episodeId = offlineDownload?.episodeId?.takeIf { it.isNotBlank() },
        type = type,
        title = title,
        subtitle = subtitle,
        posterUrl = posterUrl,
        streamUrl = offlineDownload?.savedUri.orEmpty(),
        positionMs = positionMs,
        durationMs = durationMs,
        updatedAt = updatedAt
    )
}

class HomeViewModel(private val repository: StreamerRepository) : ViewModel() {

    private val _uiState = MutableStateFlow<HomeCatalogUiState>(HomeCatalogUiState.Loading)
    val uiState: StateFlow<HomeCatalogUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _todayAnimeSchedule = MutableStateFlow(TodayAnimeScheduleResult())
    val todayAnimeSchedule: StateFlow<TodayAnimeScheduleResult> = _todayAnimeSchedule.asStateFlow()

    private val _todayAnimeEpisodes = MutableStateFlow<List<EpisodeReleaseCardItem>>(emptyList())
    val todayAnimeEpisodes: StateFlow<List<EpisodeReleaseCardItem>> = _todayAnimeEpisodes.asStateFlow()

    private val _isLoadingTodayAnime = MutableStateFlow(false)
    val isLoadingTodayAnime: StateFlow<Boolean> = _isLoadingTodayAnime.asStateFlow()

    private val _libraryUpdates = MutableStateFlow<List<EpisodeReleaseCardItem>>(emptyList())
    val libraryUpdates: StateFlow<List<EpisodeReleaseCardItem>> = _libraryUpdates.asStateFlow()

    private val _isLoadingLibraryUpdates = MutableStateFlow(false)
    val isLoadingLibraryUpdates: StateFlow<Boolean> = _isLoadingLibraryUpdates.asStateFlow()

    private val _libraryUpdateFilter = MutableStateFlow(LibraryUpdateFilter.ALL)
    val libraryUpdateFilter: StateFlow<LibraryUpdateFilter> = _libraryUpdateFilter.asStateFlow()

    val librarySeriesCount: StateFlow<Int> = repository.favoritesFlow
        .map { favs -> favs.count { !it.type.equals("movie", ignoreCase = true) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val watchHistory: StateFlow<List<WatchHistoryEntity>> = repository.watchHistoryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val continueWatchingItems: StateFlow<List<ContinueWatchingUiItem>> = combine(
        repository.watchHistoryFlow,
        repository.completedDownloadsFlow
    ) { history, completedDownloads ->
        val validDownloads = completedDownloads.filter { !it.savedUri.isNullOrBlank() }
        val consumedHistoryKeys = mutableSetOf<String>()

        // 1) Match completed offline downloads that the user has ACTUALLY started watching
        val startedOfflineItems = validDownloads.mapNotNull { dl ->
            val match = repository.findMatchingWatchHistory(dl, history) ?: return@mapNotNull null
            if (match.positionMs <= 0L) return@mapNotNull null
            consumedHistoryKeys.add(match.mediaKey)

            val epTag = if (dl.season != null && dl.episode != null) {
                String.format(Locale.US, "S%02dE%02d", dl.season, dl.episode)
            } else null
            val subtitleText = listOfNotNull(
                epTag,
                dl.episodeTitle.takeIf { it.isNotBlank() && it != dl.mediaTitle },
                dl.qualityBadge.takeIf { it.isNotBlank() }
            ).joinToString(" • ").ifBlank { match.subtitle }

            ContinueWatchingUiItem(
                key = "offline_${dl.id}",
                mediaId = dl.mediaId,
                type = dl.mediaType,
                title = dl.mediaTitle.ifBlank { match.title },
                subtitle = subtitleText,
                posterUrl = dl.posterUrl.ifBlank { match.posterUrl.orEmpty() }.ifBlank { null },
                positionMs = match.positionMs,
                durationMs = match.durationMs,
                updatedAt = match.updatedAt,
                isOfflineDownload = true,
                offlineDownload = dl,
                historyEntry = match
            )
        }

        // 2) Remaining online history entries (skip broken/orphan local URIs if download was deleted)
        val onlineItems = history.mapNotNull { entry ->
            if (entry.mediaKey in consumedHistoryKeys) return@mapNotNull null
            if (entry.positionMs <= 0L) return@mapNotNull null

            val isLocalUri = entry.streamUrl.startsWith("content://") || entry.streamUrl.startsWith("file://")
            if (isLocalUri) {
                val directDl = validDownloads.firstOrNull { it.savedUri == entry.streamUrl }
                if (directDl != null) {
                    return@mapNotNull ContinueWatchingUiItem(
                        key = "offline_${directDl.id}",
                        mediaId = directDl.mediaId,
                        type = directDl.mediaType,
                        title = directDl.mediaTitle.ifBlank { entry.title },
                        subtitle = entry.subtitle,
                        posterUrl = directDl.posterUrl.ifBlank { entry.posterUrl.orEmpty() }.ifBlank { null },
                        positionMs = entry.positionMs,
                        durationMs = entry.durationMs,
                        updatedAt = entry.updatedAt,
                        isOfflineDownload = true,
                        offlineDownload = directDl,
                        historyEntry = entry
                    )
                }
                return@mapNotNull null
            }

            ContinueWatchingUiItem(
                key = entry.mediaKey,
                mediaId = entry.mediaId,
                type = entry.type,
                title = entry.title,
                subtitle = entry.subtitle,
                posterUrl = entry.posterUrl,
                positionMs = entry.positionMs,
                durationMs = entry.durationMs,
                updatedAt = entry.updatedAt,
                isOfflineDownload = false,
                offlineDownload = null,
                historyEntry = entry
            )
        }

        // 3) Merge, sort by most recently watched, and keep 1 freshest card per movie/series
        (startedOfflineItems + onlineItems)
            .sortedWith(
                compareByDescending<ContinueWatchingUiItem> { it.updatedAt }
                    .thenByDescending { it.isOfflineDownload }
            )
            .distinctBy { it.mediaId.ifBlank { it.key } }
            .take(20)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val installedAddons: StateFlow<List<InstalledAddonEntity>> = repository.installedAddonsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var libraryUpdatesJob: Job? = null
    @Volatile private var lastTodayAnimeStartedAtMs: Long = 0L
    @Volatile private var todayAnimeInFlight: Boolean = false

    init {
        loadHome()
        observeLibraryUpdates()
    }

    private fun observeLibraryUpdates() {
        viewModelScope.launch {
            combine(
                repository.favoritesFlow,
                repository.watchHistoryFlow
            ) { favorites, history ->
                val showKeys = favorites
                    .filter { !it.type.equals("movie", ignoreCase = true) }
                    .map { "${it.id}:${it.type}" }
                // Track both episode IDs and >=85% completion transitions so finished episodes disappear immediately
                val historyKeys = history.take(40).map { h ->
                    val completed = h.durationMs > 0L && (h.positionMs * 100L >= h.durationMs * 85L)
                    "${h.mediaId}:${h.episodeId.orEmpty()}:$completed"
                }
                Triple(showKeys to historyKeys, favorites, history)
            }
                .distinctUntilChanged { old, new -> old.first == new.first }
                .collect { (_, favorites, history) ->
                    val hasShows = favorites.any { !it.type.equals("movie", ignoreCase = true) }
                    if (!hasShows) {
                        _libraryUpdates.value = emptyList()
                        _isLoadingLibraryUpdates.value = false
                    } else {
                        fetchLibraryUpdates(favorites, history, forceRefresh = false)
                    }
                    // Also refresh today's anime badges / completed-episode filter when library or history changes
                    launch {
                        loadTodayAnime(favorites, history, force = false)
                    }
                }
        }
    }

    private fun fetchLibraryUpdates(
        favorites: List<com.streamer.android.data.local.FavoriteEntity>,
        history: List<WatchHistoryEntity>,
        forceRefresh: Boolean
    ) {
        libraryUpdatesJob?.cancel()
        libraryUpdatesJob = viewModelScope.launch {
            _isLoadingLibraryUpdates.value = true
            val updates = repository.loadLibraryNewEpisodes(
                favorites = favorites,
                history = history,
                forceRefresh = forceRefresh
            )
            _libraryUpdates.value = updates
            _isLoadingLibraryUpdates.value = false
        }
    }

    private suspend fun loadTodayAnime(
        favorites: List<com.streamer.android.data.local.FavoriteEntity>,
        history: List<WatchHistoryEntity>,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && (todayAnimeInFlight || (now - lastTodayAnimeStartedAtMs) < 5_000L)) {
            return
        }
        todayAnimeInFlight = true
        lastTodayAnimeStartedAtMs = now
        _isLoadingTodayAnime.value = true
        try {
            val schedule = repository.loadTodayAnimeSchedule(favorites = favorites, history = history)
            _todayAnimeSchedule.value = schedule
            _todayAnimeEpisodes.value = schedule.airedToday
        } finally {
            todayAnimeInFlight = false
            _isLoadingTodayAnime.value = false
        }
    }

    fun setLibraryUpdateFilter(filter: LibraryUpdateFilter) {
        _libraryUpdateFilter.value = filter
    }

    fun refreshLibraryUpdates() {
        viewModelScope.launch {
            val favs = repository.favoritesFlow.first()
            val hist = repository.watchHistoryFlow.first()
            fetchLibraryUpdates(favs, hist, forceRefresh = true)
        }
    }

    fun refreshTodayAnime() {
        viewModelScope.launch {
            val favs = repository.favoritesFlow.first()
            val hist = repository.watchHistoryFlow.first()
            loadTodayAnime(favs, hist, force = true)
        }
    }

    fun loadHome(isUserRefresh: Boolean = false) {
        viewModelScope.launch {
            if (isUserRefresh) _isRefreshing.value = true
            else _uiState.value = HomeCatalogUiState.Loading

            // Refresh Today's Anime & Library Updates in parallel so they never block main catalogs
            launch {
                val favs = repository.favoritesFlow.first()
                val hist = repository.watchHistoryFlow.first()
                loadTodayAnime(favs, hist, force = isUserRefresh)
            }
            if (isUserRefresh) {
                refreshLibraryUpdates()
            }

            repository.initializeDefaults()
            val result = repository.loadHomeCatalogSections()
            result.fold(
                onSuccess = { sections ->
                    if (sections.isEmpty()) {
                        _uiState.value = HomeCatalogUiState.Error(
                            "Unable to reach Stremio catalog addons. Check your connection or manage addons in Settings."
                        )
                    } else {
                        val heroPool = buildList {
                            // Interleave top items across first sections (movies + series) for a rich carousel
                            val maxPerSec = 4
                            for (i in 0 until maxPerSec) {
                                sections.take(3).forEach { sec ->
                                    sec.items.getOrNull(i)?.let { add(it) }
                                }
                            }
                        }
                            .distinctBy { "${it.type}:${it.id}" }
                            .sortedByDescending { !it.backgroundUrl.isNullOrBlank() }
                            .take(8)
                        _uiState.value = HomeCatalogUiState.Success(
                            featured = heroPool.firstOrNull(),
                            featuredItems = heroPool,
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

    fun prepareOfflineResume(download: DownloadItemEntity, onReady: () -> Unit) {
        viewModelScope.launch {
            val session = repository.buildOfflinePlaybackSessionWithResume(download)
            repository.startPlaybackSession(session)
            onReady()
        }
    }

    fun removeFromContinueWatching(item: ContinueWatchingUiItem) {
        viewModelScope.launch {
            item.historyEntry?.let { repository.removeWatchHistoryItem(it.mediaKey) }
            if (item.offlineDownload != null) {
                repository.resetDownloadedItemProgress(item.offlineDownload)
            }
        }
    }

    fun removeFromContinueWatching(mediaKey: String) {
        viewModelScope.launch {
            repository.removeWatchHistoryItem(mediaKey)
        }
    }

    class Factory(private val repository: StreamerRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return HomeViewModel(repository) as T
        }
    }
}
