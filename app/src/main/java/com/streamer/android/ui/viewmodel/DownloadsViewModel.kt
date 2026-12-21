package com.streamer.android.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.download.DownloadTelemetrySnapshot
import com.streamer.android.data.download.LiveDownloadMetrics
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.DownloadedSubtitleEntity
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WatchProgressInfo(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = 0L
) {
    val progressFraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val remainingMs: Long
        get() = (durationMs - positionMs).coerceAtLeast(0L)

    val isStarted: Boolean
        get() = positionMs > 0L && progressPercent > 0

    val isWatched: Boolean
        get() = durationMs > 0L && progressPercent >= 90
}

data class SeriesContinueTarget(
    val item: DownloadItemEntity,
    val season: Int,
    val episode: Int,
    val progress: WatchProgressInfo,
    val isNextEpisodeAfterFinish: Boolean = false,
    val isFirstUnwatched: Boolean = false
)

/**
 * Top-level grouped movie or series card in the "المحمّلة" (Downloaded) tab.
 */
data class DownloadedTitleGroup(
    val mediaId: String,
    val mediaType: String,
    val mediaTitle: String,
    val posterUrl: String,
    val items: List<DownloadItemEntity>,
    val seasonNumbers: List<Int>,
    val distinctEpisodeCount: Int,
    val totalSizeBytes: Long,
    val subtitleCount: Int,
    val movieProgress: WatchProgressInfo = WatchProgressInfo(),
    val watchedEpisodesCount: Int = 0,
    val seriesProgressFraction: Float = 0f
)

/**
 * Grouped episode inside a downloaded season (may contain 1 or multiple source versions).
 */
data class DownloadedEpisodeGroup(
    val season: Int,
    val episode: Int,
    val episodeTitle: String,
    val versions: List<DownloadItemEntity>,
    val subtitleCount: Int,
    val watchProgress: WatchProgressInfo = WatchProgressInfo()
)

/**
 * Active transfer item merged with real-time speed/seeds/progress/segment metrics.
 */
data class ActiveDownloadUiItem(
    val entity: DownloadItemEntity,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val seeds: Int,
    val peers: Int,
    val status: String,
    val isSharedSwarm: Boolean,
    val etaSeconds: Long?,
    val activeSegments: Int = 0,
    val totalSegments: Int = 0,
    val segmentProgress: List<Float> = emptyList(),
    val exportProgressPercent: Int = 0,
    val isWaitingForNetwork: Boolean = false,
    val isBoosted: Boolean = false
) {
    val progressFraction: Float
        get() = when {
            status == DownloadStatus.EXPORTING && exportProgressPercent > 0 ->
                (exportProgressPercent / 100f).coerceIn(0f, 1f)
            totalBytes > 0L ->
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = if (status == DownloadStatus.EXPORTING && exportProgressPercent > 0) {
            exportProgressPercent.coerceIn(0, 100)
        } else {
            (progressFraction * 100f).toInt().coerceIn(0, 100)
        }
}

data class SubtitleManagerSheetState(
    val downloadItem: DownloadItemEntity? = null,
    val isLoadingOnline: Boolean = false,
    val downloadingTrackId: String? = null,
    val onlineTracks: List<SubtitleTrack> = emptyList(),
    val statusMessage: String? = null
)

data class SourcePackInspectorState(
    val isOpen: Boolean = false,
    val sourceItem: DownloadItemEntity? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val files: List<TorrentPackFile> = emptyList()
)

data class DownloadsUiState(
    val downloadedGroups: List<DownloadedTitleGroup> = emptyList(),
    val activeItems: List<ActiveDownloadUiItem> = emptyList(),
    val subtitlesByDownloadId: Map<String, List<DownloadedSubtitleEntity>> = emptyMap(),
    val watchProgressByDownloadId: Map<String, WatchProgressInfo> = emptyMap(),
    val telemetry: DownloadTelemetrySnapshot = DownloadTelemetrySnapshot(),
    val maxConcurrentDownloads: Int = 3,
    val httpDownloadSegments: Int = 8,
    val torrentDownloadEngine: String = "GHOST_LIBTORRENT",
    val storageFolderLabel: String = "Downloads/Streamer",
    val isCustomFolder: Boolean = false,
    val storageAccessStatus: StorageAccessStatus = StorageAccessStatus.READY_DEFAULT_MEDIASTORE,
    val continueWatchingAutoAdvance: Boolean = true,
    val totalDownloadedBytes: Long = 0L
)

class DownloadsViewModel(
    private val repository: StreamerRepository
) : ViewModel() {

    private val _subtitleSheetState = MutableStateFlow(SubtitleManagerSheetState())
    val subtitleSheetState: StateFlow<SubtitleManagerSheetState> = _subtitleSheetState.asStateFlow()

    private val _sourcePackState = MutableStateFlow(SourcePackInspectorState())
    val sourcePackState: StateFlow<SourcePackInspectorState> = _sourcePackState.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    val uiState: StateFlow<DownloadsUiState> = combine(
        repository.phoneDownloadsFlow,
        repository.allDownloadedSubtitlesFlow,
        repository.downloadTelemetryFlow,
        repository.preferencesFlow,
        repository.watchHistoryFlow
    ) { allDownloads, allSubtitles, telemetry, prefs, watchHistory ->
        val subsByDownloadId = allSubtitles.groupBy { it.downloadId }

        val completed = allDownloads.filter { it.status == DownloadStatus.COMPLETED }
        val active = allDownloads.filter { it.status != DownloadStatus.COMPLETED }

        val progressByDownloadId = HashMap<String, WatchProgressInfo>(completed.size)
        for (item in completed) {
            val match: WatchHistoryEntity? = repository.findMatchingWatchHistory(item, watchHistory)
            if (match != null) {
                progressByDownloadId[item.id] = WatchProgressInfo(
                    positionMs = match.positionMs.coerceAtLeast(0L),
                    durationMs = match.durationMs.coerceAtLeast(0L),
                    updatedAt = match.updatedAt
                )
            }
        }

        val groupedTitles = completed
            .groupBy { it.mediaId.ifBlank { it.mediaTitle } }
            .map { (key, list) ->
                val lead = list.first()
                val seasons = list.mapNotNull { it.season }.distinct().sorted()
                val distinctEpMap = if (lead.mediaType == "series") {
                    list.groupBy { "${it.season ?: 0}:${it.episode ?: 0}" }
                } else {
                    emptyMap()
                }
                val distinctEpisodes = if (lead.mediaType == "series") distinctEpMap.size else list.size
                val totalSubCount = list.sumOf { subsByDownloadId[it.id]?.size ?: 0 }

                val movieProg = if (lead.mediaType != "series") {
                    list.mapNotNull { progressByDownloadId[it.id] }
                        .maxByOrNull { it.updatedAt } ?: WatchProgressInfo()
                } else {
                    WatchProgressInfo()
                }

                var watchedEps = 0
                var seriesFraction = 0f
                if (lead.mediaType == "series" && distinctEpMap.isNotEmpty()) {
                    var sumFrac = 0f
                    distinctEpMap.values.forEach { versions ->
                        val epProg = versions.mapNotNull { progressByDownloadId[it.id] }
                            .maxByOrNull { it.updatedAt }
                        if (epProg != null) {
                            if (epProg.isWatched) watchedEps++
                            sumFrac += epProg.progressFraction
                        }
                    }
                    seriesFraction = (sumFrac / distinctEpMap.size.toFloat()).coerceIn(0f, 1f)
                }

                DownloadedTitleGroup(
                    mediaId = key,
                    mediaType = lead.mediaType,
                    mediaTitle = lead.mediaTitle,
                    posterUrl = list.firstOrNull { it.posterUrl.isNotBlank() }?.posterUrl.orEmpty(),
                    items = list.sortedByDescending { it.updatedAt },
                    seasonNumbers = seasons,
                    distinctEpisodeCount = distinctEpisodes,
                    totalSizeBytes = list.sumOf { it.totalBytes.coerceAtLeast(it.downloadedBytes) },
                    subtitleCount = totalSubCount,
                    movieProgress = movieProg,
                    watchedEpisodesCount = watchedEps,
                    seriesProgressFraction = seriesFraction
                )
            }
            .sortedByDescending { group -> group.items.maxOfOrNull { it.updatedAt } ?: 0L }

        val activeUiItems = active.map { entity ->
            val live: LiveDownloadMetrics? = telemetry.liveItems[entity.id]
            val hash = entity.infoHash?.lowercase()
            val isShared = live?.isSharedSwarm == true || (hash != null && hash in telemetry.sharedSwarmHashes)
            ActiveDownloadUiItem(
                entity = entity,
                downloadedBytes = live?.downloadedBytes ?: entity.downloadedBytes,
                totalBytes = (live?.totalBytes ?: entity.totalBytes).coerceAtLeast(entity.totalBytes),
                speedBps = live?.speedBps ?: if (entity.status == DownloadStatus.DOWNLOADING) entity.speedBps else 0L,
                seeds = live?.seeds ?: entity.seeds,
                peers = live?.peers ?: entity.peers,
                status = live?.status ?: entity.status,
                isSharedSwarm = isShared,
                etaSeconds = live?.etaSeconds,
                activeSegments = live?.activeSegments ?: 0,
                totalSegments = live?.totalSegments ?: 0,
                segmentProgress = live?.segmentProgress.orEmpty(),
                exportProgressPercent = live?.exportProgressPercent ?: 0,
                isWaitingForNetwork = live?.isWaitingForNetwork ?: telemetry.isWaitingForNetwork,
                isBoosted = live?.isBoosted == true || telemetry.boostedDownloadId == entity.id
            )
        }.sortedWith(
            compareBy<ActiveDownloadUiItem>(
                { if (it.isBoosted) 0 else 1 },
                { statusSortRank(it.status) },
                { it.entity.createdAt }
            )
        )

        val accessStatus = repository.downloadStorageManager.checkStorageWriteAccess(
            customTreeUri = prefs.customDownloadTreeUri,
            isConfirmed = prefs.downloadStorageConfirmed
        )

        DownloadsUiState(
            downloadedGroups = groupedTitles,
            activeItems = activeUiItems,
            subtitlesByDownloadId = subsByDownloadId,
            watchProgressByDownloadId = progressByDownloadId,
            telemetry = telemetry,
            maxConcurrentDownloads = prefs.maxConcurrentDownloads,
            httpDownloadSegments = prefs.httpDownloadSegments,
            torrentDownloadEngine = prefs.torrentDownloadEngine,
            storageFolderLabel = repository.downloadStorageManager.getFriendlyFolderLabel(
                prefs.customDownloadTreeUri,
                prefs.customDownloadDisplayName
            ),
            isCustomFolder = prefs.customDownloadTreeUri.isNotBlank(),
            storageAccessStatus = accessStatus,
            continueWatchingAutoAdvance = prefs.continueWatchingAutoAdvance,
            totalDownloadedBytes = completed.sumOf { it.totalBytes.coerceAtLeast(it.downloadedBytes) }
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DownloadsUiState()
    )

    fun clearToast() {
        _toastMessage.value = null
    }

    fun buildOfflineSession(item: DownloadItemEntity): PlaybackSession =
        repository.buildOfflinePlaybackSession(item)

    /**
     * Loads the exact saved watch timestamp for this downloaded movie/episode from Room
     * and launches offline playback seamlessly at that point (or from 0:00 if forceFromStart=true).
     */
    fun startOfflinePlayback(
        item: DownloadItemEntity,
        forceFromStart: Boolean = false,
        onReady: (() -> Unit)? = null
    ) {
        viewModelScope.launch {
            val session = repository.buildOfflinePlaybackSessionWithResume(item, forceFromStart = forceFromStart)
            repository.startPlaybackSession(session)
            onReady?.invoke()
        }
    }

    fun markEpisodeWatched(item: DownloadItemEntity) {
        viewModelScope.launch {
            repository.markDownloadedItemWatched(item)
            _toastMessage.value = "تم تحديد الحلقة كمشاهَدة ✓"
        }
    }

    fun resetEpisodeProgress(item: DownloadItemEntity) {
        viewModelScope.launch {
            repository.resetDownloadedItemProgress(item)
            _toastMessage.value = "تم تصفير تقدم المشاهدة"
        }
    }

    fun pauseDownload(id: String) {
        viewModelScope.launch { repository.pauseDownload(id) }
    }

    fun resumeDownload(id: String) {
        viewModelScope.launch { repository.resumeDownload(id) }
    }

    fun retryDownload(id: String) {
        viewModelScope.launch { repository.retryDownload(id) }
    }

    fun pauseAll() {
        viewModelScope.launch { repository.pauseAllDownloads() }
    }

    fun resumeAll() {
        viewModelScope.launch { repository.resumeAllDownloads() }
    }

    fun deleteDownload(id: String) {
        viewModelScope.launch {
            repository.deleteDownload(id)
            _toastMessage.value = "تم حذف التنزيل وملفاته بنجاح"
        }
    }

    fun toggleBoost(id: String) {
        viewModelScope.launch {
            val enabled = repository.toggleBoostDownload(id)
            _toastMessage.value = if (enabled) {
                "تم تفعيل وضع التركيز السريع 🚀 على هذا التنزيل"
            } else {
                "تم إلغاء وضع التركيز السريع"
            }
        }
    }

    fun buildShareableLink(item: DownloadItemEntity): Pair<String, String>? =
        repository.buildShareableDownloadLink(item)

    fun startWatchWhileDownloading(
        item: DownloadItemEntity,
        onReady: () -> Unit
    ) {
        viewModelScope.launch {
            val result = repository.prepareProgressiveWatchSession(item)
            result.fold(
                onSuccess = { session ->
                    repository.startPlaybackSession(session)
                    onReady()
                },
                onFailure = { err ->
                    _toastMessage.value = err.localizedMessage
                        ?: "تعذر فتح المشاهدة أثناء التنزيل حالياً — انتظر ثوانٍ لبدء التحميل."
                }
            )
        }
    }

    fun setMaxConcurrentDownloads(count: Int) {
        viewModelScope.launch { repository.setMaxConcurrentDownloads(count.coerceIn(1, 6)) }
    }

    fun setHttpDownloadSegments(count: Int) {
        viewModelScope.launch { repository.setHttpDownloadSegments(count.coerceIn(2, 16)) }
    }

    fun setTorrentDownloadEngine(engine: String) {
        viewModelScope.launch {
            repository.setTorrentDownloadEngine(engine)
            _toastMessage.value = if (engine.equals("TORRSERVE_HTTP", ignoreCase = true)) {
                "محرك تنزيل التورنت: TorrServer HTTP ⚡"
            } else {
                "محرك تنزيل التورنت: Ghost-Downloader-3 ⚡"
            }
        }
    }

    fun onCustomFolderSelected(treeUri: Uri) {
        viewModelScope.launch {
            val label = repository.downloadStorageManager.extractDisplayNameFromTreeUri(treeUri)
            repository.confirmCustomDownloadFolderAndResumePending(treeUri.toString(), label)
            _toastMessage.value = "تم تعيين مجلد الحفظ ومنح صلاحية الكتابة: $label"
        }
    }

    fun resetFolderToDefault() {
        viewModelScope.launch {
            repository.confirmDefaultDownloadFolderAndResumePending()
            _toastMessage.value = "تم اعتماد المجلد الافتراضي Downloads/Streamer"
        }
    }

    // --- Offline Subtitles Manager ---

    fun openSubtitleManager(item: DownloadItemEntity) {
        _subtitleSheetState.value = SubtitleManagerSheetState(
            downloadItem = item,
            isLoadingOnline = true,
            onlineTracks = emptyList(),
            statusMessage = null
        )
        fetchOnlineSubtitlesFor(item)
    }

    fun dismissSubtitleManager() {
        _subtitleSheetState.value = SubtitleManagerSheetState()
    }

    fun refreshOnlineSubtitles() {
        val item = _subtitleSheetState.value.downloadItem ?: return
        _subtitleSheetState.update { it.copy(isLoadingOnline = true, statusMessage = null) }
        fetchOnlineSubtitlesFor(item)
    }

    private fun fetchOnlineSubtitlesFor(item: DownloadItemEntity) {
        viewModelScope.launch {
            val lookupId = item.episodeId.ifBlank { item.mediaId }
            val result = runCatching { repository.fetchSubtitles(item.mediaType, lookupId) }
            _subtitleSheetState.update { state ->
                if (state.downloadItem?.id != item.id) state
                else state.copy(
                    isLoadingOnline = false,
                    onlineTracks = result.getOrElse { emptyList() },
                    statusMessage = if (result.isFailure) "تعذر جلب الترجمات من الإنترنت (تأكد من الاتصال)." else null
                )
            }
        }
    }

    fun downloadExtraSubtitle(track: SubtitleTrack) {
        val item = _subtitleSheetState.value.downloadItem ?: return
        viewModelScope.launch {
            _subtitleSheetState.update { it.copy(downloadingTrackId = track.id, statusMessage = null) }
            val res = repository.downloadExtraSubtitle(item, track, makeDefault = true)
            _subtitleSheetState.update { state ->
                state.copy(
                    downloadingTrackId = null,
                    statusMessage = if (res.isSuccess) {
                        "تم حفظ الترجمة (${track.languageName}) داخل مجلد الحلقة بنجاح"
                    } else {
                        res.exceptionOrNull()?.localizedMessage ?: "تعذر تنزيل هذه الترجمة، جرّب مصدراً آخر."
                    }
                )
            }
        }
    }

    fun setDefaultSubtitle(downloadId: String, subtitleId: String) {
        viewModelScope.launch {
            repository.setDefaultDownloadedSubtitle(downloadId, subtitleId)
            _subtitleSheetState.update { it.copy(statusMessage = "تم تعيينها كترجمة افتراضية للتشغيل بدون إنترنت") }
        }
    }

    fun deleteSubtitle(sub: DownloadedSubtitleEntity) {
        viewModelScope.launch {
            repository.deleteDownloadedSubtitle(sub)
            _subtitleSheetState.update { it.copy(statusMessage = "تم حذف ملف الترجمة من المجلد") }
        }
    }

    // --- Source Pack Continuity (Open original torrent pack to download more episodes!) ---

    fun openSourcePack(sourceItem: DownloadItemEntity, forceRefresh: Boolean = false) {
        val hash = sourceItem.infoHash?.takeIf { it.isNotBlank() }
        if (hash == null) {
            _toastMessage.value = "هذا التنزيل ليس من حزمة تورنت متعددة الحلقات"
            return
        }
        _sourcePackState.value = SourcePackInspectorState(
            isOpen = true,
            sourceItem = sourceItem,
            isLoading = true,
            errorMessage = null,
            files = emptyList()
        )
        viewModelScope.launch {
            val sources = sourceItem.sourcesJoined.lines().filter { it.isNotBlank() }
            val result = repository.inspectAndCacheTorrentPack(
                infoHash = hash,
                magnetUrl = sourceItem.magnetUrl ?: sourceItem.streamUrl,
                sources = sources,
                displayName = sourceItem.mediaTitle,
                forceRefresh = forceRefresh
            )
            _sourcePackState.update { cur ->
                if (!cur.isOpen) cur
                else result.fold(
                    onSuccess = { files ->
                        cur.copy(isLoading = false, files = files, errorMessage = null)
                    },
                    onFailure = { err ->
                        cur.copy(
                            isLoading = false,
                            errorMessage = err.localizedMessage ?: "تعذر جلب ملفات الحزمة (تأكد من الاتصال بالإنترنت)."
                        )
                    }
                )
            }
        }
    }

    fun dismissSourcePack() {
        _sourcePackState.value = SourcePackInspectorState()
    }

    fun downloadMoreFromSourcePack(files: List<TorrentPackFile>) {
        val source = _sourcePackState.value.sourceItem ?: return
        val hash = source.infoHash?.takeIf { it.isNotBlank() } ?: return
        if (files.isEmpty()) return
        viewModelScope.launch {
            val sources = source.sourcesJoined.lines().filter { it.isNotBlank() }
            repository.enqueuePackFilesDownload(
                mediaType = source.mediaType,
                mediaId = source.mediaId,
                mediaTitle = source.mediaTitle,
                posterUrl = source.posterUrl,
                infoHash = hash,
                magnetUrl = source.magnetUrl ?: source.streamUrl,
                sources = sources,
                addonName = source.addonName,
                qualityBadge = source.qualityBadge,
                codecTag = source.codecTag,
                releaseGroup = source.releaseGroup,
                files = files,
                fallbackSeason = source.season
            )
            _toastMessage.value = if (files.size == 1) {
                "تمت إضافة الحلقة إلى قائمة التنزيلات الجارية"
            } else {
                "تمت إضافة ${files.size} حلقات للتنزيل من نفس الحزمة"
            }
            dismissSourcePack()
        }
    }

    fun playPackFileFromSource(file: TorrentPackFile): Boolean {
        val source = _sourcePackState.value.sourceItem ?: return false
        val hash = source.infoHash?.takeIf { it.isNotBlank() } ?: return false
        val sources = source.sourcesJoined.lines().filter { it.isNotBlank() }
        val season = file.parsedSeason ?: source.season
        val episode = file.parsedEpisode
        val epId = if (source.mediaType == "series" && season != null && episode != null) {
            "${source.mediaId}:$season:$episode"
        } else {
            source.mediaId
        }
        val epLabel = if (season != null && episode != null) {
            "${source.mediaTitle} • S${season}E${episode}"
        } else {
            file.fileName
        }
        repository.startPlaybackSession(
            PlaybackSession(
                streamUrl = source.magnetUrl ?: source.streamUrl,
                infoHash = hash,
                fileIdx = file.fileIdx,
                magnetUrl = source.magnetUrl ?: source.streamUrl,
                sources = sources,
                title = source.mediaTitle,
                mediaId = source.mediaId,
                mediaType = source.mediaType,
                episodeId = epId,
                season = season,
                episode = episode,
                subtitleLabel = epLabel,
                posterUrl = source.posterUrl,
                addonName = source.addonName,
                qualityBadge = source.qualityBadge,
                codecTag = source.codecTag,
                releaseGroup = source.releaseGroup,
                isLocalOffline = false
            )
        )
        dismissSourcePack()
        return true
    }

    fun buildSeasonsForSeries(mediaId: String): List<Pair<Int, List<DownloadedEpisodeGroup>>> {
        val state = uiState.value
        val group = state.downloadedGroups.firstOrNull { it.mediaId == mediaId } ?: return emptyList()
        val subsMap = state.subtitlesByDownloadId
        val progMap = state.watchProgressByDownloadId

        return group.items
            .groupBy { it.season ?: 1 }
            .entries
            .sortedBy { it.key }
            .map { (seasonNum, seasonItems) ->
                val episodes = seasonItems
                    .groupBy { it.episode ?: 1 }
                    .entries
                    .sortedBy { it.key }
                    .map { (epNum, versions) ->
                        val sortedVersions = versions.sortedByDescending { it.updatedAt }
                        val subCount = sortedVersions.sumOf { subsMap[it.id]?.size ?: 0 }
                        val bestProgress = sortedVersions
                            .mapNotNull { progMap[it.id] }
                            .maxByOrNull { it.updatedAt }
                            ?: WatchProgressInfo()
                        DownloadedEpisodeGroup(
                            season = seasonNum,
                            episode = epNum,
                            episodeTitle = sortedVersions.firstOrNull()?.episodeTitle.orEmpty(),
                            versions = sortedVersions,
                            subtitleCount = subCount,
                            watchProgress = bestProgress
                        )
                    }
                seasonNum to episodes
            }
    }

    /**
     * Resolves the smart "Continue Watching" episode for a downloaded series:
     * - Picks the most recently watched downloaded episode.
     * - If it's >= 90% finished AND the user's Settings toggle `continueWatchingAutoAdvance` is ON,
     *   advances automatically to the next downloaded episode if available.
     * - If nothing has been watched yet, returns the very first downloaded episode so the user
     *   can start watching with a single tap.
     */
    fun resolveContinueWatchingTarget(mediaId: String): SeriesContinueTarget? {
        val state = uiState.value
        val seasons = buildSeasonsForSeries(mediaId)
        val orderedEpisodes = seasons.flatMap { it.second }
        if (orderedEpisodes.isEmpty()) return null

        val lastWatched = orderedEpisodes
            .filter { it.watchProgress.updatedAt > 0L && it.watchProgress.positionMs > 0L }
            .maxByOrNull { it.watchProgress.updatedAt }

        if (lastWatched == null) {
            val first = orderedEpisodes.first()
            return SeriesContinueTarget(
                item = first.versions.first(),
                season = first.season,
                episode = first.episode,
                progress = first.watchProgress,
                isNextEpisodeAfterFinish = false,
                isFirstUnwatched = true
            )
        }

        if (state.continueWatchingAutoAdvance && lastWatched.watchProgress.isWatched) {
            val curIndex = orderedEpisodes.indexOfFirst {
                it.season == lastWatched.season && it.episode == lastWatched.episode
            }
            val nextEp = if (curIndex in 0 until orderedEpisodes.lastIndex) {
                orderedEpisodes[curIndex + 1]
            } else null
            if (nextEp != null) {
                return SeriesContinueTarget(
                    item = nextEp.versions.first(),
                    season = nextEp.season,
                    episode = nextEp.episode,
                    progress = nextEp.watchProgress,
                    isNextEpisodeAfterFinish = true,
                    isFirstUnwatched = false
                )
            }
        }

        return SeriesContinueTarget(
            item = lastWatched.versions.first(),
            season = lastWatched.season,
            episode = lastWatched.episode,
            progress = lastWatched.watchProgress,
            isNextEpisodeAfterFinish = false,
            isFirstUnwatched = false
        )
    }

    private fun statusSortRank(status: String): Int = when (status) {
        DownloadStatus.DOWNLOADING -> 0
        DownloadStatus.EXPORTING -> 1
        DownloadStatus.QUEUED -> 2
        DownloadStatus.PAUSED -> 3
        DownloadStatus.FAILED -> 4
        else -> 5
    }

    companion object {
        fun factory(repository: StreamerRepository): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return DownloadsViewModel(repository) as T
                }
            }
    }
}
