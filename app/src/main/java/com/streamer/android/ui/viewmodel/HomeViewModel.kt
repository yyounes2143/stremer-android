package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
                "S%02dE%02d".format(dl.season, dl.episode)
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
                // Check if any completed download matches this URI directly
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
                // Deleted local file — don't show a broken offline card on Home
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
        //    (when timestamps tie, prioritize the offline local file!)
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
