package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.PreferredSeriesSourceEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.BatchSpeedTestProgress
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.torrent.EpisodeFilenameParser
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

enum class StreamsSortMode {
    FASTEST,
    SEEDERS,
    QUALITY,
    SMALLEST,
    LARGEST
}

sealed interface PackInspectorUiState {
    data object Hidden : PackInspectorUiState
    data class Loading(val stream: ResolvedStream) : PackInspectorUiState
    data class Loaded(val stream: ResolvedStream, val files: List<TorrentPackFile>) : PackInspectorUiState
    data class Error(val stream: ResolvedStream, val message: String) : PackInspectorUiState
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StreamsViewModel(
    private val repository: StreamerRepository,
    val mediaType: String,
    val mediaId: String,
    val targetId: String,
    val mediaTitle: String,
    val targetTitle: String,
    val episodeId: String,
    val season: Int?,
    val episode: Int?,
    val posterUrl: String,
    val seasonPackMode: Boolean = false,
    val seasonSampleEpisodeIds: List<String> = emptyList()
) : ViewModel() {

    val preferences: StateFlow<UserPreferences> = repository.preferencesFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UserPreferences()
    )

    val mediaDownloads: StateFlow<List<DownloadItemEntity>> =
        if (mediaId.isNotBlank()) {
            repository.observeDownloadsForMedia(mediaId).stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )
        } else {
            MutableStateFlow(emptyList())
        }

    val preferredSource: StateFlow<PreferredSeriesSourceEntity?> =
        if (mediaType == "series" && mediaId.isNotBlank()) {
            repository.observePreferredSource(mediaId).stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = null
            )
        } else {
            MutableStateFlow(null)
        }

    private val preferredPackFiles: StateFlow<List<TorrentPackFile>> = preferredSource
        .flatMapLatest { pref ->
            val hash = pref?.infoHash?.takeIf { it.isNotBlank() }
            if (hash != null) repository.observePackVideoFiles(hash) else flowOf(emptyList())
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _streams = MutableStateFlow<List<ResolvedStream>>(emptyList())
    val streams: StateFlow<List<ResolvedStream>> = _streams.asStateFlow()

    private val _subtitles = MutableStateFlow<List<SubtitleTrack>>(emptyList())
    val subtitles: StateFlow<List<SubtitleTrack>> = _subtitles.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // Preserved filter & search state across Player navigation!
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedQuality = MutableStateFlow<String?>(null)
    val selectedQuality: StateFlow<String?> = _selectedQuality.asStateFlow()

    private val _selectedCodec = MutableStateFlow<String?>(null)
    val selectedCodec: StateFlow<String?> = _selectedCodec.asStateFlow()

    private val _selectedRange = MutableStateFlow<String?>(null)
    val selectedRange: StateFlow<String?> = _selectedRange.asStateFlow()

    private val _onlyDebrid = MutableStateFlow(false)
    val onlyDebrid: StateFlow<Boolean> = _onlyDebrid.asStateFlow()

    private val _onlySeasonPacks = MutableStateFlow(false)
    val onlySeasonPacks: StateFlow<Boolean> = _onlySeasonPacks.asStateFlow()

    private val _onlyArabicEmbedded = MutableStateFlow(false)
    val onlyArabicEmbedded: StateFlow<Boolean> = _onlyArabicEmbedded.asStateFlow()

    private val _selectedAddon = MutableStateFlow<String?>(null)
    val selectedAddon: StateFlow<String?> = _selectedAddon.asStateFlow()

    // Default to Speed-First TOPSIS ranking!
    private val _sortMode = MutableStateFlow(StreamsSortMode.FASTEST)
    val sortMode: StateFlow<StreamsSortMode> = _sortMode.asStateFlow()

    private val _packInspectorState = MutableStateFlow<PackInspectorUiState>(PackInspectorUiState.Hidden)
    val packInspectorState: StateFlow<PackInspectorUiState> = _packInspectorState.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    // --- Batch Speed & Connectivity Probing State ---
    private val _speedResults = MutableStateFlow<Map<String, StreamSpeedProbeResult>>(emptyMap())
    val speedResults: StateFlow<Map<String, StreamSpeedProbeResult>> = _speedResults.asStateFlow()

    private val _speedTestProgress = MutableStateFlow(BatchSpeedTestProgress())
    val speedTestProgress: StateFlow<BatchSpeedTestProgress> = _speedTestProgress.asStateFlow()

    private var speedTestJob: Job? = null
    private var neighborPacksVerified: Boolean = false

    // --- Embedded Subtitle / Audio Header Inspection State ---
    private val _embeddedTracksMap = MutableStateFlow<Map<String, EmbeddedMediaTracks>>(emptyMap())
    val embeddedTracksMap: StateFlow<Map<String, EmbeddedMediaTracks>> = _embeddedTracksMap.asStateFlow()

    private val _inspectingTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val inspectingTrackIds: StateFlow<Set<String>> = _inspectingTrackIds.asStateFlow()

    private val _trackInspectErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val trackInspectErrors: StateFlow<Map<String, String>> = _trackInspectErrors.asStateFlow()

    /**
     * Automatically computes the top "Same Preferred Source" match from either:
     * 1) Cached Season Pack files (instant, even before addons finish loading!)
     * 2) Exact bingeGroup / infoHash / releaseGroup match from fetched streams
     */
    val preferredMatch: StateFlow<Pair<ResolvedStream, String>?> = combine(
        preferredSource,
        _streams,
        preferredPackFiles
    ) { pref, streamList, packFiles ->
        if (pref == null || seasonPackMode) return@combine null
        repository.findBestPreferredStream(
            preferred = pref,
            streams = streamList,
            targetSeason = season,
            targetEpisode = episode,
            cachedPackFiles = packFiles
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    init {
        loadStreams()
    }

    fun loadStreams() {
        speedTestJob?.cancel()
        neighborPacksVerified = false
        _speedTestProgress.value = BatchSpeedTestProgress()
        viewModelScope.launch {
            _isLoading.value = true
            val resolved = if (seasonPackMode && mediaType == "series" && season != null) {
                repository.resolveFullSeasonPackStreams(
                    mediaId = mediaId,
                    season = season,
                    sampleEpisodeIds = seasonSampleEpisodeIds.ifEmpty { listOf(targetId) }
                )
            } else {
                repository.resolveStreams(mediaType, targetId)
            }
            _streams.value = resolved
            _isLoading.value = false

            // Instant 0ms preload of any previously inspected embedded subtitle headers from Room!
            val cachedByKey = HashMap<String, EmbeddedMediaTracks>()
            if (resolved.isNotEmpty()) {
                val cachedTracks = repository.getCachedEmbeddedTracksForStreams(resolved)
                if (cachedTracks.isNotEmpty()) {
                    _embeddedTracksMap.update { it + cachedTracks }
                    for (st in resolved) {
                        cachedTracks[st.id]?.let { cachedByKey[st.trackCacheKey] = it }
                    }
                }

                // Auto Smart-Inspect top 3-5 links right on episode open (user preference: enabled by default)
                val prefs = preferences.value
                if (prefs.autoSmartInspectTopLinks && !seasonPackMode) {
                    startBatchSpeedTest(
                        targetStreams = resolved,
                        isAuto = true,
                        preloadedTracksByKey = cachedByKey
                    )
                }
            }
        }
        viewModelScope.launch {
            _subtitles.value = repository.fetchSubtitles(mediaType, targetId)
        }
    }

    /**
     * 2-Stage Smart Speed & Subtitle Prober (works in BOTH Episode Mode and Full Season Packs Mode):
     * - Stage 1 (< 2.2s): BEP-15 UDP + BEP-48 HTTP scrape + Qiu-Srikant Headroom + Quick HTTP TTFB + Fixed-Ideal TOPSIS.
     * - Stage 2: Deep live verification of top 3-5 streams (Piece-0 + connected peers + MKV/MP4/Sidecar subs + warm handoff).
     */
    fun startBatchSpeedTest(
        targetStreams: List<ResolvedStream> = _streams.value,
        isAuto: Boolean = false,
        preloadedTracksByKey: Map<String, EmbeddedMediaTracks> = emptyMap()
    ) {
        if (targetStreams.isEmpty()) return
        speedTestJob?.cancel()
        val startedAt = System.currentTimeMillis()
        val total = targetStreams.size

        speedTestJob = viewModelScope.launch {
            val profile = repository.getCurrentNetworkProfile()
            val expectedDeepTotal = minOf(profile.autoProbeTopCount, total)
            _speedTestProgress.value = BatchSpeedTestProgress(
                isRunning = true,
                isAutoRunning = isAuto,
                testedCount = 0,
                totalCount = total,
                deepProbedCount = 0,
                deepTotalCount = expectedDeepTotal,
                isMeteredNetwork = profile.isMetered,
                isTurboActive = profile.isTurboActive,
                elapsedMs = 0L
            )
            if (!isAuto) {
                _sortMode.value = StreamsSortMode.FASTEST
            }

            val tracksByKey = HashMap<String, EmbeddedMediaTracks>(preloadedTracksByKey)
            val currentMap = _embeddedTracksMap.value
            for (st in targetStreams) {
                currentMap[st.id]?.let { tracksByKey[st.trackCacheKey] = it }
            }

            val seenStage1Ids = HashSet<String>()
            var deepDone = 0
            var deepTotal = expectedDeepTotal

            val allResults = repository.runSmartProgressiveProbe(
                streams = targetStreams,
                isMovie = mediaType == "movie",
                cachedTracksByKey = tracksByKey,
                runDeepTopProbe = !seasonPackMode,
                onStreamProbed = { singleResult ->
                    _speedResults.update { it + (singleResult.streamId to singleResult) }
                    if (seenStage1Ids.add(singleResult.streamId)) {
                        _speedTestProgress.update { cur ->
                            cur.copy(
                                isRunning = true,
                                testedCount = seenStage1Ids.size.coerceAtMost(total),
                                totalCount = total,
                                elapsedMs = System.currentTimeMillis() - startedAt
                            )
                        }
                    }
                    singleResult.discoveredTracks?.let { discovered ->
                        if (discovered.isVerifiedFromHeader) {
                            _embeddedTracksMap.update { it + (singleResult.streamId to discovered) }
                        }
                    }
                },
                onDeepTracksDiscovered = { stream, tracks ->
                    if (tracks.isVerifiedFromHeader) {
                        _embeddedTracksMap.update { it + (stream.id to tracks) }
                    }
                },
                onDeepProgress = { done, dTotal ->
                    deepDone = done
                    deepTotal = dTotal
                    _speedTestProgress.update { cur ->
                        cur.copy(
                            isRunning = true,
                            deepProbedCount = done,
                            deepTotalCount = dTotal,
                            elapsedMs = System.currentTimeMillis() - startedAt
                        )
                    }
                }
            )

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(100L)
            val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
            val healthyCount = allResults.values.count { it.tier.rank >= 3 }
            val warmCount = allResults.values.count { it.isWarmReady }
            val arabicCount = _embeddedTracksMap.value.values.count { it.hasFullArabicSubtitle }
            val summaryParts = buildList {
                add("فُحص ${allResults.size} مصدراً (${secs}ث)")
                if (healthyCount > 0) add("$healthyCount سريع")
                if (warmCount > 0) add("$warmCount جاهز فوراً ⚡")
                if (arabicCount > 0) add("$arabicCount بترجمة عربية")
            }
            val arSummary = summaryParts.joinToString(" • ")

            _speedTestProgress.value = BatchSpeedTestProgress(
                isRunning = false,
                isAutoRunning = false,
                testedCount = allResults.size,
                totalCount = total,
                deepProbedCount = deepDone,
                deepTotalCount = deepTotal,
                isMeteredNetwork = profile.isMetered,
                isTurboActive = profile.isTurboActive,
                elapsedMs = elapsed,
                summaryMessage = arSummary
            )
            if (!isAuto) {
                _statusBanner.value = arSummary
            }
        }
    }

    fun cancelBatchSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        _speedTestProgress.update { it.copy(isRunning = false, isAutoRunning = false) }
    }

    /**
     * On-demand TRUE binary container header inspection (MKV EBML / MP4 moov)
     * to reveal every embedded subtitle & audio language BEFORE opening the player!
     */
    fun inspectEmbeddedTracks(stream: ResolvedStream, forceRefresh: Boolean = false) {
        if (stream.id in _inspectingTrackIds.value) return
        viewModelScope.launch {
            _inspectingTrackIds.update { it + stream.id }
            _trackInspectErrors.update { it - stream.id }
            repository.inspectStreamEmbeddedTracks(stream, forceRefresh = forceRefresh).fold(
                onSuccess = { tracks ->
                    _embeddedTracksMap.update { it + (stream.id to tracks) }
                    val subCount = tracks.distinctSubtitleLanguages.size
                    _statusBanner.value = when {
                        tracks.hasArabicSubtitle -> "✓ تم كشف $subCount لغة مدمجة بينها العربية!"
                        subCount > 0 -> "✓ تم كشف $subCount لغة ترجمة مدمجة داخل الملف"
                        else -> "تم فحص الملف (${tracks.containerFormat}): لا توجد ترجمات مدمجة داخله"
                    }
                },
                onFailure = { err ->
                    val msg = err.localizedMessage ?: "تعذر قراءة رأس الملف حالياً"
                    _trackInspectErrors.update { it + (stream.id to msg) }
                    _statusBanner.value = msg
                }
            )
            _inspectingTrackIds.update { it - stream.id }
        }
    }

    fun setSearchQuery(value: String) { _searchQuery.value = value }
    fun toggleQuality(q: String) { _selectedQuality.value = if (_selectedQuality.value == q) null else q }
    fun toggleCodec(c: String) { _selectedCodec.value = if (_selectedCodec.value == c) null else c }
    fun toggleRange(r: String) { _selectedRange.value = if (_selectedRange.value == r) null else r }
    fun toggleOnlyDebrid() { _onlyDebrid.value = !_onlyDebrid.value }
    fun toggleOnlySeasonPacks() {
        val next = !_onlySeasonPacks.value
        _onlySeasonPacks.value = next
        if (next && !seasonPackMode && !neighborPacksVerified && mediaType == "series" && season != null && episode != null) {
            neighborPacksVerified = true
            viewModelScope.launch {
                val current = _streams.value
                if (current.isEmpty()) return@launch
                val verified = repository.verifySeasonPackStreamsAgainstNeighbor(
                    mediaId = mediaId,
                    season = season,
                    currentEpisode = episode,
                    currentStreams = current
                )
                _streams.value = verified
            }
        }
    }
    fun toggleOnlyArabicEmbedded() { _onlyArabicEmbedded.value = !_onlyArabicEmbedded.value }
    fun toggleAddon(name: String) { _selectedAddon.value = if (_selectedAddon.value == name) null else name }
    fun setSortMode(mode: StreamsSortMode) { _sortMode.value = mode }

    fun resetFilters() {
        _searchQuery.value = ""
        _selectedQuality.value = null
        _selectedCodec.value = null
        _selectedRange.value = null
        _onlyDebrid.value = false
        _onlySeasonPacks.value = false
        _onlyArabicEmbedded.value = false
        _selectedAddon.value = null
    }

    fun clearStatusBanner() { _statusBanner.value = null }

    fun pinPreferredSource(stream: ResolvedStream) {
        if (mediaType != "series") return
        viewModelScope.launch {
            repository.savePreferredSourceFromStream(mediaId, stream, isManualPin = true)
            _statusBanner.value = "تم تثبيت «${stream.releaseGroup ?: stream.addonName}» كمصدر مفضّل لهذا المسلسل ★"
        }
    }

    fun clearPreferredSource() {
        viewModelScope.launch {
            repository.clearPreferredSource(mediaId)
            _statusBanner.value = "تم إلغاء تثبيت المصدر المفضّل"
        }
    }

    fun recordPlayedStream(stream: ResolvedStream) {
        if (mediaType != "series") return
        viewModelScope.launch {
            repository.savePreferredSourceFromStream(mediaId, stream, isManualPin = false)
        }
    }

    fun inspectPack(stream: ResolvedStream, forceRefresh: Boolean = false) {
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return
        viewModelScope.launch {
            _packInspectorState.value = PackInspectorUiState.Loading(stream)
            repository.inspectAndCacheTorrentPack(
                infoHash = hash,
                magnetUrl = stream.magnetUrl,
                sources = stream.sources,
                displayName = stream.filename ?: stream.title.lineSequence().firstOrNull() ?: mediaTitle,
                forceRefresh = forceRefresh
            ).fold(
                onSuccess = { files ->
                    if (files.isEmpty()) {
                        _packInspectorState.value = PackInspectorUiState.Error(
                            stream = stream,
                            message = "لم يتم العثور على ملفات فيديو داخل هذا التورنت."
                        )
                    } else {
                        _packInspectorState.value = PackInspectorUiState.Loaded(stream, files)
                    }
                },
                onFailure = { err ->
                    _packInspectorState.value = PackInspectorUiState.Error(
                        stream = stream,
                        message = err.localizedMessage ?: "تعذر فحص ملفات التورنت. جرّب رابطاً آخر."
                    )
                }
            )
        }
    }

    fun dismissPackInspector() {
        _packInspectorState.value = PackInspectorUiState.Hidden
    }

    fun enqueueStreamDownload(stream: ResolvedStream) {
        viewModelScope.launch {
            repository.enqueueStreamDownload(
                mediaType = mediaType,
                mediaId = mediaId,
                mediaTitle = mediaTitle,
                posterUrl = posterUrl,
                episodeId = episodeId,
                season = season,
                episode = episode,
                episodeTitle = targetTitle,
                stream = stream
            )
            _statusBanner.value = "بدأ تنزيل «$targetTitle» — تابعه من تبويب التنزيلات ⬇"
        }
    }

    fun enqueuePackFileDownload(stream: ResolvedStream, packFile: TorrentPackFile) {
        val hash = packFile.infoHash.ifBlank { stream.infoHash.orEmpty() }
        if (hash.isBlank()) return
        viewModelScope.launch {
            repository.enqueuePackFilesDownload(
                mediaType = mediaType,
                mediaId = mediaId,
                mediaTitle = mediaTitle,
                posterUrl = posterUrl,
                infoHash = hash,
                magnetUrl = stream.magnetUrl,
                sources = stream.sources,
                addonName = stream.addonName,
                qualityBadge = stream.qualityBadge,
                codecTag = stream.codecTag,
                releaseGroup = stream.releaseGroup,
                files = listOf(packFile),
                fallbackSeason = season
            )
            val code = EpisodeFilenameParser.formatEpisodeCode(packFile.parsedSeason, packFile.parsedEpisode)
                ?: packFile.fileName.take(28)
            _statusBanner.value = "تمت إضافة ($code) لقائمة التنزيلات ⬇"
        }
    }

    fun enqueuePackBatchDownload(stream: ResolvedStream, files: List<TorrentPackFile>) {
        if (files.isEmpty()) return
        val hash = files.first().infoHash.ifBlank { stream.infoHash.orEmpty() }
        if (hash.isBlank()) return
        viewModelScope.launch {
            repository.enqueuePackFilesDownload(
                mediaType = mediaType,
                mediaId = mediaId,
                mediaTitle = mediaTitle,
                posterUrl = posterUrl,
                infoHash = hash,
                magnetUrl = stream.magnetUrl,
                sources = stream.sources,
                addonName = stream.addonName,
                qualityBadge = stream.qualityBadge,
                codecTag = stream.codecTag,
                releaseGroup = stream.releaseGroup,
                files = files,
                fallbackSeason = season
            )
            _statusBanner.value = "تمت إضافة ${files.size} حلقات للتنزيل المشترك السريع ⬇"
        }
    }

    fun buildSessionForStream(stream: ResolvedStream): PlaybackSession {
        // Reuse cached post-302 direct CDN URL when already probed to shave 200-500ms off startup!
        val resolvedUri = stream.url?.let { repository.getCachedFinalCdnUrl(it) } ?: stream.primaryUri
        return PlaybackSession(
            streamUrl = resolvedUri,
            infoHash = stream.infoHash,
            fileIdx = stream.fileIdx,
            magnetUrl = stream.magnetUrl,
            sources = stream.sources,
            proxyHeaders = stream.proxyHeaders,
            isWebEmbed = stream.isWebEmbed,
            title = mediaTitle,
            mediaId = mediaId,
            mediaType = mediaType,
            episodeId = episodeId,
            season = season,
            episode = episode,
            subtitleLabel = if (episodeId.isNotBlank()) targetTitle else stream.addonName,
            posterUrl = posterUrl,
            bingeGroup = stream.bingeGroup,
            releaseGroup = stream.releaseGroup,
            addonName = stream.addonName,
            qualityBadge = stream.qualityBadge,
            codecTag = stream.codecTag,
            dynamicRangeTag = stream.dynamicRangeTag
        )
    }

    fun buildSessionForPackFile(stream: ResolvedStream, packFile: TorrentPackFile): PlaybackSession {
        val chosenSeason = packFile.parsedSeason ?: season
        val chosenEpisode = packFile.parsedEpisode ?: episode
        val matchingMetaEp = repository.activeSeriesEpisodes.value.firstOrNull { ep ->
            (chosenSeason == null || ep.season == chosenSeason) && chosenEpisode != null && ep.episode == chosenEpisode
        }
        val resolvedEpId = matchingMetaEp?.id
            ?: if (mediaType == "series" && chosenSeason != null && chosenEpisode != null) {
                "$mediaId:$chosenSeason:$chosenEpisode"
            } else {
                episodeId
            }
        val epCode = EpisodeFilenameParser.formatEpisodeCode(chosenSeason, chosenEpisode)
        val label = if (epCode != null) "$mediaTitle • $epCode" else packFile.fileName

        return PlaybackSession(
            streamUrl = stream.primaryUri,
            infoHash = packFile.infoHash,
            fileIdx = packFile.fileIdx,
            magnetUrl = stream.magnetUrl,
            sources = stream.sources,
            proxyHeaders = stream.proxyHeaders,
            isWebEmbed = false,
            title = mediaTitle,
            mediaId = mediaId,
            mediaType = mediaType,
            episodeId = resolvedEpId,
            season = chosenSeason,
            episode = chosenEpisode,
            subtitleLabel = label,
            posterUrl = posterUrl,
            bingeGroup = stream.bingeGroup,
            releaseGroup = stream.releaseGroup,
            addonName = stream.addonName,
            qualityBadge = stream.qualityBadge,
            codecTag = stream.codecTag,
            dynamicRangeTag = stream.dynamicRangeTag
        )
    }

    class Factory(
        private val repository: StreamerRepository,
        private val mediaType: String,
        private val mediaId: String,
        private val targetId: String,
        private val mediaTitle: String,
        private val targetTitle: String,
        private val episodeId: String,
        private val season: Int?,
        private val episode: Int?,
        private val posterUrl: String,
        private val seasonPackMode: Boolean = false,
        private val seasonSampleEpisodeIds: List<String> = emptyList()
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return StreamsViewModel(
                repository = repository,
                mediaType = mediaType,
                mediaId = mediaId,
                targetId = targetId,
                mediaTitle = mediaTitle,
                targetTitle = targetTitle,
                episodeId = episodeId,
                season = season,
                episode = episode,
                posterUrl = posterUrl,
                seasonPackMode = seasonPackMode,
                seasonSampleEpisodeIds = seasonSampleEpisodeIds
            ) as T
        }
    }
}
