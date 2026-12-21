package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.PreferredSeriesSourceEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.model.BatchArabicScanState
import com.streamer.android.data.model.BatchSpeedTestProgress
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.nas.DownloadStorageTarget
import com.streamer.android.data.probe.subtitle.IsolatedSubtitleProber
import com.streamer.android.data.probe.subtitle.SubtitleProbeUiState
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.torrent.CachedTorrentRecord
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentFetchStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

sealed interface TorrentFileUiState {
    data object Idle : TorrentFileUiState
    data class Fetching(val stage: TorrentFetchStage = TorrentFetchStage.RACING_MIRRORS) : TorrentFileUiState
    data class Ready(val record: CachedTorrentRecord, val elapsedMs: Long = 0L) : TorrentFileUiState
    data class Unavailable(
        val reasonAr: String = "تعذر الجلب",
        val reasonEn: String = "Unavailable"
    ) : TorrentFileUiState
}

data class BatchTorrentFetchState(
    val isRunning: Boolean = false,
    val totalCandidates: Int = 0,
    val completedCount: Int = 0,
    val readyCount: Int = 0,
    val wasCancelled: Boolean = false,
    val hasCompletedOnce: Boolean = false,
    val elapsedMs: Long = 0L
)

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

    val torrServerStatus = repository.torrServerStatusFlow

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

    // Progressive multi-addon loading indicator so fast addons appear immediately while slower ones stream in
    private val _isLoadingMoreSources = MutableStateFlow(false)
    val isLoadingMoreSources: StateFlow<Boolean> = _isLoadingMoreSources.asStateFlow()

    private val _pendingAddonCount = MutableStateFlow(0)
    val pendingAddonCount: StateFlow<Int> = _pendingAddonCount.asStateFlow()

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

    private val _onlyCachedTorrent = MutableStateFlow(false)
    val onlyCachedTorrent: StateFlow<Boolean> = _onlyCachedTorrent.asStateFlow()

    private val _onlySeasonPacks = MutableStateFlow(false)
    val onlySeasonPacks: StateFlow<Boolean> = _onlySeasonPacks.asStateFlow()

    private val _onlyArabicEmbeddedSubs = MutableStateFlow(false)
    val onlyArabicEmbeddedSubs: StateFlow<Boolean> = _onlyArabicEmbeddedSubs.asStateFlow()

    private val _selectedAddon = MutableStateFlow<String?>(null)
    val selectedAddon: StateFlow<String?> = _selectedAddon.asStateFlow()

    // Default to Seeders/Cached ranking; user can tap "فحص الأسرع ⚡" anytime to probe & rank by speed
    private val _sortMode = MutableStateFlow(StreamsSortMode.SEEDERS)
    val sortMode: StateFlow<StreamsSortMode> = _sortMode.asStateFlow()

    private val _packInspectorState = MutableStateFlow<PackInspectorUiState>(PackInspectorUiState.Hidden)
    val packInspectorState: StateFlow<PackInspectorUiState> = _packInspectorState.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    // --- Strictly Manual Speed & Swarm Connectivity Probing State ---
    private val _speedResults = MutableStateFlow<Map<String, StreamSpeedProbeResult>>(emptyMap())
    val speedResults: StateFlow<Map<String, StreamSpeedProbeResult>> = _speedResults.asStateFlow()

    private val _speedTestProgress = MutableStateFlow(BatchSpeedTestProgress())
    val speedTestProgress: StateFlow<BatchSpeedTestProgress> = _speedTestProgress.asStateFlow()

    private var speedTestJob: Job? = null
    private var loadStreamsJob: Job? = null
    private var neighborPacksVerified: Boolean = false

    // --- On-Demand & Batch `.torrent` File Acquisition State (keyed by lowercase infoHash) ---
    private val _torrentFileStates = MutableStateFlow<Map<String, TorrentFileUiState>>(emptyMap())
    val torrentFileStates: StateFlow<Map<String, TorrentFileUiState>> = _torrentFileStates.asStateFlow()
    private val singleTorrentFetchJobs = ConcurrentHashMap<String, Job>()

    private val _batchTorrentFetchState = MutableStateFlow(BatchTorrentFetchState())
    val batchTorrentFetchState: StateFlow<BatchTorrentFetchState> = _batchTorrentFetchState.asStateFlow()
    private var batchTorrentFetchJob: Job? = null

    // --- 2-Tier Embedded Subtitle Probing & Parallel Arabic Filter State ---
    private val _subtitleProbeStates = MutableStateFlow<Map<String, SubtitleProbeUiState>>(emptyMap())
    val subtitleProbeStates: StateFlow<Map<String, SubtitleProbeUiState>> = _subtitleProbeStates.asStateFlow()
    private val subtitleProbeJobs = ConcurrentHashMap<String, Job>()

    private val _batchArabicScanState = MutableStateFlow(BatchArabicScanState())
    val batchArabicScanState: StateFlow<BatchArabicScanState> = _batchArabicScanState.asStateFlow()
    private var batchArabicScanJob: Job? = null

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

    fun loadStreams(forceRefresh: Boolean = false) {
        loadStreamsJob?.cancel()
        speedTestJob?.cancel()
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
        neighborPacksVerified = false
        _speedTestProgress.value = BatchSpeedTestProgress()
        loadStreamsJob = viewModelScope.launch {
            _isLoading.value = true
            _isLoadingMoreSources.value = false
            _pendingAddonCount.value = 0

            var enginePrewarmed = false
            fun syncCachedTorrentsAndPrewarm(currentStreams: List<ResolvedStream>) {
                val cachedTorrents = repository.preloadCachedTorrentRecords(currentStreams)
                if (cachedTorrents.isNotEmpty()) {
                    val readyByHash = HashMap<String, TorrentFileUiState>(cachedTorrents.size)
                    for (rec in cachedTorrents.values) {
                        readyByHash[rec.infoHash.lowercase(Locale.US)] = TorrentFileUiState.Ready(rec, elapsedMs = 0L)
                    }
                    _torrentFileStates.update { it + readyByHash }
                }
                if (!enginePrewarmed && currentStreams.any { !it.resolvedInfoHash.isNullOrBlank() }) {
                    enginePrewarmed = true
                    launch {
                        runCatching { repository.torrentRouter.ensureEmbeddedOrExternalReady(applyAutoTune = true) }
                    }
                }
            }

            val resolved = if (seasonPackMode && mediaType == "series" && season != null) {
                repository.resolveFullSeasonPackStreams(
                    mediaId = mediaId,
                    season = season,
                    sampleEpisodeIds = seasonSampleEpisodeIds.ifEmpty { listOf(targetId) }
                )
            } else {
                repository.resolveStreamsProgressive(
                    type = mediaType,
                    id = targetId,
                    forceRefresh = forceRefresh,
                    onPartialUpdate = { partialStreams, completedAddons, totalAddons ->
                        if (partialStreams.isNotEmpty()) {
                            _streams.value = partialStreams
                            _isLoading.value = false
                            syncCachedTorrentsAndPrewarm(partialStreams)
                        }
                        val remaining = (totalAddons - completedAddons).coerceAtLeast(0)
                        _pendingAddonCount.value = remaining
                        _isLoadingMoreSources.value = remaining > 0
                    }
                )
            }

            _streams.value = resolved
            syncCachedTorrentsAndPrewarm(resolved)

            // Instant L1 memory + L2 Room persisted lookup (0 network I/O) so verified subtitle badges survive restarts!
            val preCached = repository.preloadCachedEmbeddedSubtitles(resolved)
                .mapValues { (_, tracks) ->
                    SubtitleProbeUiState.Loaded(tracks = tracks, elapsedMs = 0L, fromCache = true)
                }
            if (preCached.isNotEmpty()) {
                _subtitleProbeStates.update { it + preCached }
            }
            _isLoading.value = false
            _isLoadingMoreSources.value = false
            _pendingAddonCount.value = 0

            // Zero-byte HTTP redirect & TLS pre-warm on Wi-Fi only so top HTTP/Debrid links start in <1s
            launch {
                runCatching { repository.prewarmTopHttpStreamsOnWifi(resolved) }
            }
        }
        viewModelScope.launch {
            _subtitles.value = repository.fetchSubtitles(mediaType, targetId)
        }
    }

    /**
     * Fetches & cryptographically verifies the real `.torrent` file for a single torrent link card:
     * Tier 0 (0ms cache) -> Tier 1 (parallel HTTPS `.torrent` mirrors) -> Tier 2 (live peer `ut_metadata` rescue).
     * Persists automatically into [TorrentFileCacheStore] so playback, seeking, downloads & pack inspector
     * all skip magnet/DHT metadata wait completely!
     */
    fun fetchTorrentFileForStream(stream: ResolvedStream, forceRetry: Boolean = false) {
        val hash = stream.resolvedInfoHash ?: return
        if (!forceRetry && _torrentFileStates.value[hash] is TorrentFileUiState.Ready) {
            return
        }
        singleTorrentFetchJobs.remove(hash)?.cancel()
        _torrentFileStates.update {
            it + (hash to TorrentFileUiState.Fetching(TorrentFetchStage.RACING_MIRRORS))
        }

        val job = viewModelScope.launch {
            try {
                val result = repository.acquireTorrentFileForStream(
                    stream = stream,
                    allowPeerRescue = true,
                    mirrorTimeoutMs = 2_400L,
                    onStageChange = { stage ->
                        _torrentFileStates.update { cur ->
                            if (cur[hash] is TorrentFileUiState.Fetching) {
                                cur + (hash to TorrentFileUiState.Fetching(stage))
                            } else {
                                cur
                            }
                        }
                    }
                )
                if (result != null) {
                    _torrentFileStates.update {
                        it + (hash to TorrentFileUiState.Ready(result.record, result.elapsedMs))
                    }
                    val secs = String.format(Locale.US, "%.1f", result.elapsedMs / 1000.0)
                    val filesHint = if (result.record.videoFileCount >= 2) {
                        " • ${result.record.videoFileCount} ملف فيديو"
                    } else ""
                    _statusBanner.value = "تم تجهيز ملف .torrent ⚡ (${secs}ث$filesHint) — التشغيل والتحميل أسرع"
                } else {
                    _torrentFileStates.update {
                        it + (hash to TorrentFileUiState.Unavailable())
                    }
                }
            } catch (ce: CancellationException) {
                _torrentFileStates.update { cur ->
                    if (cur[hash] is TorrentFileUiState.Fetching) cur - hash else cur
                }
                throw ce
            } finally {
                singleTorrentFetchJobs.remove(hash)
            }
        }
        singleTorrentFetchJobs[hash] = job
    }

    fun cancelTorrentFileFetch(infoHash: String?) {
        val hash = infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return
        singleTorrentFetchJobs.remove(hash)?.cancel()
        _torrentFileStates.update { cur ->
            if (cur[hash] is TorrentFileUiState.Fetching) cur - hash else cur
        }
    }

    /**
     * Batch-acquires real `.torrent` files for visible P2P torrent links (TopAppBar button):
     * 1) Instant 0ms count of already-cached `.torrent` files.
     * 2) Bounded parallel Tier-1 HTTPS mirror race (concurrency = 6) sorted by highest seeders first.
     * 3) Bounded Tier-2 peer `ut_metadata` rescue for up to 3 top-seeder misses so even brand-new releases succeed.
     * Auto-cancels immediately if user taps Play, Download, or leaves the screen.
     */
    fun startBatchTorrentFileFetch(candidateStreams: List<ResolvedStream> = _streams.value) {
        batchTorrentFetchJob?.cancel()

        val uniqueTorrentStreams = candidateStreams
            .mapNotNull { st -> st.resolvedInfoHash?.let { hash -> hash to st } }
            .distinctBy { it.first }
            .sortedByDescending { it.second.seeders }

        if (uniqueTorrentStreams.isEmpty()) {
            _statusBanner.value = "لا توجد روابط تورنت متاحة لجلب ملف .torrent لها"
            return
        }

        val startedAt = System.currentTimeMillis()
        val total = uniqueTorrentStreams.size
        val completedCounter = AtomicInteger(0)
        val readyCounter = AtomicInteger(0)
        val pending = ArrayList<Pair<String, ResolvedStream>>(total)
        val immediateReady = HashMap<String, TorrentFileUiState>()
        val existingMap = _torrentFileStates.value

        for ((hash, st) in uniqueTorrentStreams) {
            val cached = repository.preloadCachedTorrentRecords(listOf(st))[st.id]
            val existing = existingMap[hash]
            when {
                cached != null -> {
                    immediateReady[hash] = TorrentFileUiState.Ready(cached, elapsedMs = 0L)
                    completedCounter.incrementAndGet()
                    readyCounter.incrementAndGet()
                }
                existing is TorrentFileUiState.Ready -> {
                    completedCounter.incrementAndGet()
                    readyCounter.incrementAndGet()
                }
                else -> pending.add(hash to st)
            }
        }

        if (immediateReady.isNotEmpty()) {
            _torrentFileStates.update { it + immediateReady }
        }

        if (pending.isEmpty()) {
            _batchTorrentFetchState.value = BatchTorrentFetchState(
                isRunning = false,
                totalCandidates = total,
                completedCount = total,
                readyCount = readyCounter.get(),
                wasCancelled = false,
                hasCompletedOnce = true,
                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            )
            _statusBanner.value = "جميع ملفات .torrent جاهزة بالفعل (${readyCounter.get()} / $total) ⚡"
            return
        }

        _batchTorrentFetchState.value = BatchTorrentFetchState(
            isRunning = true,
            totalCandidates = total,
            completedCount = completedCounter.get(),
            readyCount = readyCounter.get(),
            wasCancelled = false,
            hasCompletedOnce = false,
            elapsedMs = 0L
        )

        batchTorrentFetchJob = viewModelScope.launch {
            try {
                // Phase 1: Ultra-fast parallel HTTPS mirror race (6 concurrent)
                val mirrorSem = Semaphore(BATCH_TORRENT_MIRROR_CONCURRENCY)
                val peerRescueCandidates = java.util.Collections.synchronizedList(mutableListOf<Pair<String, ResolvedStream>>())

                coroutineScope {
                    pending.forEach { (hash, stream) ->
                        launch {
                            mirrorSem.withPermit {
                                singleTorrentFetchJobs.remove(hash)?.cancel()
                                _torrentFileStates.update { cur ->
                                    if (cur[hash] is TorrentFileUiState.Ready) cur
                                    else cur + (hash to TorrentFileUiState.Fetching(TorrentFetchStage.RACING_MIRRORS))
                                }
                                val res = repository.acquireTorrentFileForStream(
                                    stream = stream,
                                    allowPeerRescue = false,
                                    mirrorTimeoutMs = 2_200L
                                )
                                if (res != null) {
                                    _torrentFileStates.update {
                                        it + (hash to TorrentFileUiState.Ready(res.record, res.elapsedMs))
                                    }
                                    val done = completedCounter.incrementAndGet()
                                    val ready = readyCounter.incrementAndGet()
                                    _batchTorrentFetchState.update { cur ->
                                        cur.copy(
                                            isRunning = true,
                                            completedCount = done.coerceAtMost(total),
                                            readyCount = ready,
                                            elapsedMs = System.currentTimeMillis() - startedAt
                                        )
                                    }
                                } else {
                                    if (stream.seeders > 0) {
                                        peerRescueCandidates.add(hash to stream)
                                    } else {
                                        _torrentFileStates.update { it + (hash to TorrentFileUiState.Unavailable()) }
                                        val done = completedCounter.incrementAndGet()
                                        _batchTorrentFetchState.update { cur ->
                                            cur.copy(
                                                isRunning = true,
                                                completedCount = done.coerceAtMost(total),
                                                elapsedMs = System.currentTimeMillis() - startedAt
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Phase 2: Bounded Tier-2 peer `ut_metadata` rescue for top 3 highest-seeder misses
                val orderedMisses = peerRescueCandidates.sortedByDescending { it.second.seeders }
                val topRescue = orderedMisses.take(BATCH_TORRENT_MAX_PEER_RESCUES)
                val remainingMisses = orderedMisses.drop(BATCH_TORRENT_MAX_PEER_RESCUES)

                if (remainingMisses.isNotEmpty()) {
                    _torrentFileStates.update { cur ->
                        val next = cur.toMutableMap()
                        remainingMisses.forEach { (h, _) ->
                            if (next[h] !is TorrentFileUiState.Ready) {
                                next[h] = TorrentFileUiState.Unavailable()
                            }
                        }
                        next
                    }
                    val done = completedCounter.addAndGet(remainingMisses.size)
                    _batchTorrentFetchState.update { cur ->
                        cur.copy(
                            completedCount = done.coerceAtMost(total),
                            elapsedMs = System.currentTimeMillis() - startedAt
                        )
                    }
                }

                if (topRescue.isNotEmpty()) {
                    val peerSem = Semaphore(2)
                    coroutineScope {
                        topRescue.forEach { (hash, stream) ->
                            launch {
                                peerSem.withPermit {
                                    _torrentFileStates.update { cur ->
                                        if (cur[hash] is TorrentFileUiState.Ready) cur
                                        else cur + (hash to TorrentFileUiState.Fetching(TorrentFetchStage.PEER_METADATA_RESCUE))
                                    }
                                    val res = repository.acquireTorrentFileForStream(
                                        stream = stream,
                                        allowPeerRescue = true,
                                        mirrorTimeoutMs = 400L
                                    )
                                    if (res != null) {
                                        _torrentFileStates.update {
                                            it + (hash to TorrentFileUiState.Ready(res.record, res.elapsedMs))
                                        }
                                        val ready = readyCounter.incrementAndGet()
                                        val done = completedCounter.incrementAndGet()
                                        _batchTorrentFetchState.update { cur ->
                                            cur.copy(
                                                completedCount = done.coerceAtMost(total),
                                                readyCount = ready,
                                                elapsedMs = System.currentTimeMillis() - startedAt
                                            )
                                        }
                                    } else {
                                        _torrentFileStates.update { it + (hash to TorrentFileUiState.Unavailable()) }
                                        val done = completedCounter.incrementAndGet()
                                        _batchTorrentFetchState.update { cur ->
                                            cur.copy(
                                                completedCount = done.coerceAtMost(total),
                                                elapsedMs = System.currentTimeMillis() - startedAt
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(100L)
                val readyCount = readyCounter.get()
                _batchTorrentFetchState.value = BatchTorrentFetchState(
                    isRunning = false,
                    totalCandidates = total,
                    completedCount = total,
                    readyCount = readyCount,
                    wasCancelled = false,
                    hasCompletedOnce = true,
                    elapsedMs = elapsed
                )
                val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
                _statusBanner.value = if (readyCount > 0) {
                    "تم تجهيز $readyCount من $total ملف .torrent (${secs}ث) ⚡"
                } else {
                    "لم يتوفر ملف .torrent عبر المرايا — سيُجلب تلقائياً عند التشغيل"
                }
            } catch (ce: CancellationException) {
                _torrentFileStates.update { cur ->
                    cur.filterValues { it !is TorrentFileUiState.Fetching }
                }
                _batchTorrentFetchState.update { cur ->
                    cur.copy(
                        isRunning = false,
                        wasCancelled = true,
                        elapsedMs = System.currentTimeMillis() - startedAt
                    )
                }
                throw ce
            }
        }
    }

    fun cancelBatchTorrentFileFetch() {
        batchTorrentFetchJob?.cancel()
        batchTorrentFetchJob = null
        _torrentFileStates.update { cur ->
            cur.filterValues { it !is TorrentFileUiState.Fetching }
        }
        _batchTorrentFetchState.update { cur ->
            if (cur.isRunning) cur.copy(isRunning = false, wasCancelled = true) else cur
        }
    }

    fun cancelAllTorrentFetches(releaseIdleEngine: Boolean = false) {
        val hadActive = batchTorrentFetchJob?.isActive == true || singleTorrentFetchJobs.isNotEmpty()
        batchTorrentFetchJob?.cancel()
        batchTorrentFetchJob = null
        val jobs = singleTorrentFetchJobs.values.toList()
        singleTorrentFetchJobs.clear()
        jobs.forEach { it.cancel() }
        _torrentFileStates.update { cur ->
            cur.filterValues { it !is TorrentFileUiState.Fetching }
        }
        _batchTorrentFetchState.update { cur ->
            if (cur.isRunning) cur.copy(isRunning = false, wasCancelled = true) else cur
        }
        if (releaseIdleEngine || hadActive) {
            repository.releaseIdlePeerRescueSession()
        }
    }

    /**
     * Per-link 2-tier embedded subtitle inspection (Tier-1 Fast HTTP/Raw-BT + Tier-2 automatic Webtor-Core rescue).
     * Immediately cancelled the moment the user taps Play, Download, or leaves this screen.
     */
    fun probeStreamSubtitles(stream: ResolvedStream, forceRefresh: Boolean = false) {
        subtitleProbeJobs.remove(stream.id)?.cancel()

        if (!forceRefresh) {
            repository.getCachedEmbeddedSubtitles(stream)?.let { cached ->
                _subtitleProbeStates.update {
                    it + (stream.id to SubtitleProbeUiState.Loaded(tracks = cached, elapsedMs = 0L, fromCache = true))
                }
                return
            }
        }

        _subtitleProbeStates.update {
            it + (stream.id to SubtitleProbeUiState.Loading())
        }

        val job = viewModelScope.launch {
            try {
                val result = repository.inspectStreamEmbeddedSubtitles(
                    stream = stream,
                    targetSeason = season,
                    targetEpisode = episode,
                    forceRefresh = forceRefresh,
                    allowTier2Rescue = true,
                    stopEarlyOnFullArabicSidecar = false,
                    onProgress = { progress ->
                        _subtitleProbeStates.update { cur ->
                            if (cur[stream.id] is SubtitleProbeUiState.Loading) {
                                cur + (
                                    stream.id to SubtitleProbeUiState.Loading(
                                        stageLabelAr = progress.stageAr,
                                        stageLabelEn = progress.stageEn,
                                        isRescueStage = progress.isFallback,
                                        connectedPeers = progress.connectedPeers,
                                        connectedSeeds = progress.connectedSeeds
                                    )
                                )
                            } else {
                                cur
                            }
                        }
                    }
                )
                _subtitleProbeStates.update { it + (stream.id to result) }
            } catch (ce: CancellationException) {
                _subtitleProbeStates.update { cur ->
                    if (cur[stream.id] is SubtitleProbeUiState.Loading) cur - stream.id else cur
                }
                throw ce
            } finally {
                subtitleProbeJobs.remove(stream.id)
            }
        }
        subtitleProbeJobs[stream.id] = job
    }

    /**
     * Toggles the "عربي مدمج" (Embedded Arabic Subtitles Only) filter.
     * Turning it ON immediately launches a bounded-parallel progressive scan across all [candidateStreams],
     * streaming every Arabic-subtitled match into the list live the instant it resolves!
     */
    fun toggleArabicEmbeddedFilter(candidateStreams: List<ResolvedStream> = _streams.value) {
        val next = !_onlyArabicEmbeddedSubs.value
        _onlyArabicEmbeddedSubs.value = next
        if (next) {
            startBatchArabicSubtitleScan(candidateStreams = candidateStreams, forceRefreshErrors = false)
        } else {
            cancelBatchArabicScan()
        }
    }

    /**
     * Launches a bounded-parallel progressive scan across all probeable [candidateStreams]
     * (HTTP/Debrid & highest-seeder torrents first, 6 concurrent Tier-1 workers + max 2 Tier-2 rescues).
     * Each link's result updates [_subtitleProbeStates] live so matching Arabic links appear immediately!
     */
    fun startBatchArabicSubtitleScan(
        candidateStreams: List<ResolvedStream> = _streams.value,
        forceRefreshErrors: Boolean = false
    ) {
        batchArabicScanJob?.cancel()
        val orderedCandidates = prioritizeCandidatesForArabicScan(
            candidateStreams.filter { IsolatedSubtitleProber.canProbeStream(it) }
        )
        if (orderedCandidates.isEmpty()) {
            _batchArabicScanState.value = BatchArabicScanState(
                isScanning = false,
                totalCandidates = 0,
                completedCount = 0,
                arabicMatchesCount = 0,
                hasCompletedOnce = true
            )
            return
        }

        val startedAt = System.currentTimeMillis()
        val total = orderedCandidates.size

        // Count already-loaded streams immediately (0 network!)
        val completedCounter = AtomicInteger(0)
        val arabicMatchesCounter = AtomicInteger(0)
        val activeRescueCounter = AtomicInteger(0)
        val pendingToProbe = ArrayList<ResolvedStream>(total)

        val immediateUpdates = HashMap<String, SubtitleProbeUiState>()
        val currentStates = _subtitleProbeStates.value

        for (stream in orderedCandidates) {
            val cachedTracks = repository.getCachedEmbeddedSubtitles(stream)
            val existingState = currentStates[stream.id]
            when {
                cachedTracks != null -> {
                    if (existingState !is SubtitleProbeUiState.Loaded) {
                        immediateUpdates[stream.id] = SubtitleProbeUiState.Loaded(cachedTracks, elapsedMs = 0L)
                    }
                    completedCounter.incrementAndGet()
                    if (cachedTracks.hasArabicSubtitle) arabicMatchesCounter.incrementAndGet()
                }
                existingState is SubtitleProbeUiState.Loaded -> {
                    completedCounter.incrementAndGet()
                    if (existingState.tracks.hasArabicSubtitle) arabicMatchesCounter.incrementAndGet()
                }
                existingState is SubtitleProbeUiState.Error && !forceRefreshErrors -> {
                    // Retry previous errors automatically when user triggers batch scan so Tier-2 can rescue them!
                    pendingToProbe.add(stream)
                }
                else -> {
                    pendingToProbe.add(stream)
                }
            }
        }

        if (immediateUpdates.isNotEmpty()) {
            _subtitleProbeStates.update { it + immediateUpdates }
        }

        if (pendingToProbe.isEmpty()) {
            _batchArabicScanState.value = BatchArabicScanState(
                isScanning = false,
                totalCandidates = total,
                completedCount = total,
                arabicMatchesCount = arabicMatchesCounter.get(),
                activeRescueCount = 0,
                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L),
                wasCancelled = false,
                hasCompletedOnce = true
            )
            return
        }

        _batchArabicScanState.value = BatchArabicScanState(
            isScanning = true,
            totalCandidates = total,
            completedCount = completedCounter.get(),
            arabicMatchesCount = arabicMatchesCounter.get(),
            activeRescueCount = 0,
            elapsedMs = 0L,
            wasCancelled = false,
            hasCompletedOnce = false
        )

        batchArabicScanJob = viewModelScope.launch {
            try {
                val concurrencySem = Semaphore(BATCH_ARABIC_MAX_CONCURRENCY)
                coroutineScope {
                    pendingToProbe.forEach { stream ->
                        launch {
                            concurrencySem.withPermit {
                                // Cancel any stale single-card probe for this same stream
                                subtitleProbeJobs.remove(stream.id)?.cancel()

                                _subtitleProbeStates.update { cur ->
                                    if (cur[stream.id] is SubtitleProbeUiState.Loaded) cur
                                    else cur + (stream.id to SubtitleProbeUiState.Loading())
                                }

                                var rescueCounted = false
                                try {
                                    val result = repository.inspectStreamEmbeddedSubtitles(
                                        stream = stream,
                                        targetSeason = season,
                                        targetEpisode = episode,
                                        forceRefresh = forceRefreshErrors,
                                        allowTier2Rescue = false,
                                        stopEarlyOnFullArabicSidecar = true,
                                        onProgress = { progress ->
                                            _subtitleProbeStates.update { cur ->
                                                if (cur[stream.id] is SubtitleProbeUiState.Loading) {
                                                    cur + (
                                                        stream.id to SubtitleProbeUiState.Loading(
                                                            stageLabelAr = progress.stageAr,
                                                            stageLabelEn = progress.stageEn,
                                                            isRescueStage = progress.isFallback,
                                                            connectedPeers = progress.connectedPeers,
                                                            connectedSeeds = progress.connectedSeeds
                                                        )
                                                    )
                                                } else cur
                                            }
                                        },
                                        onRescueStageChange = { rescuing ->
                                            if (rescuing && !rescueCounted) {
                                                rescueCounted = true
                                                val rCount = activeRescueCounter.incrementAndGet()
                                                _batchArabicScanState.update { it.copy(activeRescueCount = rCount) }
                                            } else if (!rescuing && rescueCounted) {
                                                rescueCounted = false
                                                val rCount = activeRescueCounter.decrementAndGet().coerceAtLeast(0)
                                                _batchArabicScanState.update { it.copy(activeRescueCount = rCount) }
                                            }
                                        }
                                    )

                                    _subtitleProbeStates.update { it + (stream.id to result) }
                                    val done = completedCounter.incrementAndGet()
                                    val foundAr = if (result is SubtitleProbeUiState.Loaded && result.tracks.hasArabicSubtitle) {
                                        arabicMatchesCounter.incrementAndGet()
                                    } else {
                                        arabicMatchesCounter.get()
                                    }
                                    _batchArabicScanState.update { cur ->
                                        cur.copy(
                                            isScanning = true,
                                            completedCount = done.coerceAtMost(total),
                                            arabicMatchesCount = foundAr,
                                            elapsedMs = System.currentTimeMillis() - startedAt
                                        )
                                    }
                                } finally {
                                    if (rescueCounted) {
                                        val rCount = activeRescueCounter.decrementAndGet().coerceAtLeast(0)
                                        _batchArabicScanState.update { it.copy(activeRescueCount = rCount) }
                                    }
                                }
                            }
                        }
                    }
                }

                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(100L)
                val matches = arabicMatchesCounter.get()
                _batchArabicScanState.value = BatchArabicScanState(
                    isScanning = false,
                    totalCandidates = total,
                    completedCount = total,
                    arabicMatchesCount = matches,
                    activeRescueCount = 0,
                    elapsedMs = elapsed,
                    wasCancelled = false,
                    hasCompletedOnce = true
                )
                val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
                _statusBanner.value = if (matches > 0) {
                    "تم العثور على $matches رابط بترجمة عربية مدمجة (${secs}ث) ✓"
                } else {
                    "اكتمل فحص $total رابطاً (${secs}ث) — لا توجد ترجمة عربية مدمجة"
                }
            } catch (ce: CancellationException) {
                _subtitleProbeStates.update { cur ->
                    cur.filterValues { it !is SubtitleProbeUiState.Loading }
                }
                _batchArabicScanState.update { cur ->
                    cur.copy(
                        isScanning = false,
                        activeRescueCount = 0,
                        wasCancelled = true,
                        elapsedMs = System.currentTimeMillis() - startedAt
                    )
                }
                throw ce
            }
        }
    }

    fun cancelBatchArabicScan() {
        batchArabicScanJob?.cancel()
        batchArabicScanJob = null
        _subtitleProbeStates.update { cur ->
            cur.filterValues { it !is SubtitleProbeUiState.Loading }
        }
        _batchArabicScanState.update { cur ->
            if (cur.isScanning) {
                cur.copy(isScanning = false, activeRescueCount = 0, wasCancelled = true)
            } else cur
        }
    }

    fun cancelSubtitleProbe(streamId: String) {
        subtitleProbeJobs.remove(streamId)?.cancel()
        _subtitleProbeStates.update { cur ->
            if (cur[streamId] is SubtitleProbeUiState.Loading) cur - streamId else cur
        }
    }

    fun cancelAllSubtitleProbes() {
        batchArabicScanJob?.cancel()
        batchArabicScanJob = null
        val jobs = subtitleProbeJobs.values.toList()
        subtitleProbeJobs.clear()
        jobs.forEach { it.cancel() }
        _subtitleProbeStates.update { cur ->
            cur.filterValues { it !is SubtitleProbeUiState.Loading }
        }
        _batchArabicScanState.update { cur ->
            if (cur.isScanning) cur.copy(isScanning = false, activeRescueCount = 0, wasCancelled = true) else cur
        }
    }

    override fun onCleared() {
        loadStreamsJob?.cancel()
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches(releaseIdleEngine = true)
        speedTestJob?.cancel()
        super.onCleared()
    }

    /**
     * Strictly MANUAL lightweight speed check triggered ONLY when the user taps "فحص الأسرع ⚡":
     * BEP-15 UDP + BEP-48 HTTP batch tracker scrape + 64KB HTTP Server-TTFB + Qiu-Srikant + TOPSIS.
     * Never runs automatically on episode open and never touches MKV headers or embedded subtitles.
     */
    fun startBatchSpeedTest(
        targetStreams: List<ResolvedStream> = _streams.value
    ) {
        if (targetStreams.isEmpty()) return
        speedTestJob?.cancel()
        val startedAt = System.currentTimeMillis()
        val total = targetStreams.size

        speedTestJob = viewModelScope.launch {
            val profile = repository.getCurrentNetworkProfile()
            _speedTestProgress.value = BatchSpeedTestProgress(
                isRunning = true,
                isAutoRunning = false,
                testedCount = 0,
                totalCount = total,
                deepProbedCount = 0,
                deepTotalCount = 0,
                isMeteredNetwork = profile.isMetered,
                isTurboActive = profile.isTurboActive,
                elapsedMs = 0L
            )
            _sortMode.value = StreamsSortMode.FASTEST

            val seenIds = HashSet<String>()
            val allResults = repository.runManualFastSpeedProbe(
                streams = targetStreams,
                isMovie = mediaType == "movie",
                onStreamProbed = { singleResult ->
                    _speedResults.update { it + (singleResult.streamId to singleResult) }
                    if (seenIds.add(singleResult.streamId)) {
                        _speedTestProgress.update { cur ->
                            cur.copy(
                                isRunning = true,
                                testedCount = seenIds.size.coerceAtMost(total),
                                totalCount = total,
                                elapsedMs = System.currentTimeMillis() - startedAt
                            )
                        }
                    }
                }
            )

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(100L)
            val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
            val healthyCount = allResults.values.count { it.tier.rank >= 3 }
            val arSummary = buildList {
                add("فُحص ${allResults.size} مصدراً (${secs}ث)")
                if (healthyCount > 0) add("$healthyCount سريع ⚡")
            }.joinToString(" • ")

            _speedTestProgress.value = BatchSpeedTestProgress(
                isRunning = false,
                isAutoRunning = false,
                testedCount = allResults.size,
                totalCount = total,
                deepProbedCount = 0,
                deepTotalCount = 0,
                isMeteredNetwork = profile.isMetered,
                isTurboActive = profile.isTurboActive,
                elapsedMs = elapsed,
                summaryMessage = arSummary
            )
            _statusBanner.value = arSummary
        }
    }

    fun cancelBatchSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        _speedTestProgress.update { it.copy(isRunning = false, isAutoRunning = false) }
    }

    fun setSearchQuery(value: String) { _searchQuery.value = value }
    fun toggleQuality(q: String) { _selectedQuality.value = if (_selectedQuality.value == q) null else q }
    fun toggleCodec(c: String) { _selectedCodec.value = if (_selectedCodec.value == c) null else c }
    fun toggleRange(r: String) { _selectedRange.value = if (_selectedRange.value == r) null else r }
    fun toggleOnlyDebrid() { _onlyDebrid.value = !_onlyDebrid.value }
    fun toggleOnlyCachedTorrent() { _onlyCachedTorrent.value = !_onlyCachedTorrent.value }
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
    fun toggleAddon(name: String) { _selectedAddon.value = if (_selectedAddon.value == name) null else name }
    fun setSortMode(mode: StreamsSortMode) { _sortMode.value = mode }

    fun resetFilters() {
        _searchQuery.value = ""
        _selectedQuality.value = null
        _selectedCodec.value = null
        _selectedRange.value = null
        _onlyDebrid.value = false
        _onlyCachedTorrent.value = false
        _onlySeasonPacks.value = false
        _onlyArabicEmbeddedSubs.value = false
        _selectedAddon.value = null
        cancelBatchArabicScan()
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
        // Instant kill-switch: close any active probe/batch fetch sockets so playback gets 100% network priority!
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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

    fun enqueueStreamDownload(
        stream: ResolvedStream,
        storageTarget: String = DownloadStorageTarget.PHONE
    ) {
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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
                stream = stream,
                storageTarget = storageTarget
            )
            _statusBanner.value = if (storageTarget == DownloadStorageTarget.ROUTER_HDD) {
                "بدأ التنزيل المباشر إلى قرص الراوتر HDD ⚡ «$targetTitle» (0 MB هاتف) — تابعه من «اتصال سحابي»"
            } else {
                "بدأ تنزيل «$targetTitle» — تابعه من تبويب التنزيلات ⬇"
            }
        }
    }

    fun enqueuePackFileDownload(
        stream: ResolvedStream,
        packFile: TorrentPackFile,
        storageTarget: String = DownloadStorageTarget.PHONE
    ) {
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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
                fallbackSeason = season,
                storageTarget = storageTarget
            )
            val code = EpisodeFilenameParser.formatEpisodeCode(packFile.parsedSeason, packFile.parsedEpisode)
                ?: packFile.fileName.take(28)
            _statusBanner.value = if (storageTarget == DownloadStorageTarget.ROUTER_HDD) {
                "بدأ تنزيل ($code) مباشرة إلى قرص الراوتر HDD ⚡ (0 MB هاتف)"
            } else {
                "تمت إضافة ($code) لقائمة التنزيلات ⬇"
            }
        }
    }

    fun enqueuePackBatchDownload(
        stream: ResolvedStream,
        files: List<TorrentPackFile>,
        storageTarget: String = DownloadStorageTarget.PHONE
    ) {
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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
                fallbackSeason = season,
                storageTarget = storageTarget
            )
            _statusBanner.value = if (storageTarget == DownloadStorageTarget.ROUTER_HDD) {
                "تمت إضافة ${files.size} حلقات للتنزيل المباشر إلى قرص الراوتر HDD ⚡"
            } else {
                "تمت إضافة ${files.size} حلقات للتنزيل المشترك السريع ⬇"
            }
        }
    }

    fun buildSessionForStream(stream: ResolvedStream): PlaybackSession {
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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
        cancelAllSubtitleProbes()
        cancelAllTorrentFetches()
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

    companion object {
        // Matches NativeTorrentSubtitleProber's 4-handle shared C++ libtorrent4j session (zero NAT flood)
        private const val BATCH_ARABIC_MAX_CONCURRENCY = 4
        private const val BATCH_TORRENT_MIRROR_CONCURRENCY = 6
        private const val BATCH_TORRENT_MAX_PEER_RESCUES = 3

        /**
         * Orders batch scan candidates so direct HTTP/Debrid links (~150ms) and highest-seeder torrents
         * resolve FIRST, streaming Arabic subtitle matches into the UI within the first 1–2 seconds.
         */
        internal fun prioritizeCandidatesForArabicScan(streams: List<ResolvedStream>): List<ResolvedStream> {
            return streams.sortedWith(
                compareByDescending<ResolvedStream> {
                    !it.url.isNullOrBlank() &&
                        (it.url.startsWith("http://", true) || it.url.startsWith("https://", true)) &&
                        !it.isWebEmbed
                }
                    .thenByDescending { it.isDebridCached }
                    .thenByDescending { it.seeders }
            )
        }

        /**
         * Filters streams down to ONLY verified embedded/sidecar Arabic subtitles, prioritizing
         * full Arabic tracks ahead of Forced-only Arabic tracks while preserving relative base order.
         */
        internal fun filterAndRankArabicEmbeddedStreams(
            baseOrderedStreams: List<ResolvedStream>,
            probeStates: Map<String, SubtitleProbeUiState>
        ): List<ResolvedStream> {
            return baseOrderedStreams
                .mapNotNull { stream ->
                    val loaded = probeStates[stream.id] as? SubtitleProbeUiState.Loaded ?: return@mapNotNull null
                    if (!loaded.tracks.hasArabicSubtitle) return@mapNotNull null
                    stream to loaded.tracks.hasFullArabicSubtitle
                }
                .sortedByDescending { (_, hasFullArabic) -> hasFullArabic }
                .map { (stream, _) -> stream }
        }
    }
}
