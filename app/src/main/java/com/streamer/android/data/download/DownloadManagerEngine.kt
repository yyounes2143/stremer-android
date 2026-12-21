package com.streamer.android.data.download

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.DownloadedSubtitleEntity
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.nas.FtpResumeMismatchException
import com.streamer.android.data.nas.RouterDownloadPathBuilder
import com.streamer.android.data.nas.RouterPathUtils
import com.streamer.android.data.nas.RouterRemoteWriteTarget
import com.streamer.android.data.nas.RouterStorageClient
import com.streamer.android.data.nas.RouterStorageConfig
import com.streamer.android.data.nas.SmbRemoteWriteTarget
import com.streamer.android.data.power.StorageCacheCleaner
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import com.streamer.android.data.probe.NetworkProfileHelper
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.TorrServerStatus
import com.streamer.android.data.torrent.TorrentDownloadEngineMode
import com.streamer.android.data.torrent.TorrentFetchTier
import com.streamer.android.data.torrent.TorrentFileCacheStore
import com.streamer.android.data.torrent.TorrentMetadataFastFetcher
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LiveDownloadMetrics(
    val id: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val seeds: Int,
    val peers: Int,
    val status: String,
    val isSharedSwarm: Boolean = false,
    val etaSeconds: Long? = null,
    val activeSegments: Int = 0,
    val totalSegments: Int = 0,
    val segmentProgress: List<Float> = emptyList(),
    val exportProgressPercent: Int = 0,
    val isWaitingForNetwork: Boolean = false,
    val isBoosted: Boolean = false
)

data class DownloadTelemetrySnapshot(
    val totalSpeedBps: Long = 0L,
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val pausedCount: Int = 0,
    val overallProgressPercent: Int = 0,
    val activeTitle: String = "",
    val sharedSwarmHashes: Set<String> = emptySet(),
    val liveItems: Map<String, LiveDownloadMetrics> = emptyMap(),
    val isWaitingForNetwork: Boolean = false,
    val boostedDownloadId: String? = null
)

data class DownloadCompletionEvent(
    val downloadId: String,
    val title: String,
    val subtitle: String,
    val savedFolder: String
)

/**
 * Streamer v4.0 Pure Ghost-Downloader-3 + Dual-Mode Torrent Download Engine:
 *
 * 1. **HTTP / Debrid (`SegmentedHttpDownloader`)** — Exact Ghost-Downloader-3 `http_pack`:
 *    Zero-merge positional `FileChannel.write`, dynamic `_autoSpeedUp`, 512 KB work-stealing,
 *    401/403/410 URL hot-swap, and v2 `.ranges` resume.
 * 2. **Torrent Mode A (`GHOST_LIBTORRENT`, default)** — Exact Ghost-Downloader-3 `bittorrent_pack`:
 *    Clean on-demand `SessionManager` (auto-shuts down after 5 minutes idle), clean magnet add
 *    with `torrent_flags_t()` (NO `DEFAULT_DONT_DOWNLOAD`, NO `cachedTorrentInfo`, NO array
 *    `prioritizeFiles(...)`, NO `prioritizePieces(...)`!), setting file priorities individually
 *    via `validHandle.filePriority(idx, prio)` inside `0 until ti.numFiles()` so `priorities count`
 *    and `vector` crashes are mathematically IMPOSSIBLE!
 * 3. **Torrent Mode B (`TORRSERVE_HTTP`)** — Streams directly from Embedded TorrServer (`127.0.0.1:8095`)
 *    over HTTP Range to disk with resume, live peer telemetry, and automatic RAM cleanup (`dropTorrent`).
 */
class DownloadManagerEngine(
    private val context: Context,
    private val dao: StreamerDao,
    private val preferencesManager: PreferencesManager,
    private val okHttpClient: OkHttpClient,
    private val subtitleParser: SubtitleParserEngine,
    val storageManager: DownloadStorageManager,
    private val resolveDirectHttpProvider: suspend (String, Int?) -> String?,
    private val fetchSubtitlesProvider: suspend (String, String) -> List<SubtitleTrack>,
    private val cachedCdnUrlProvider: (String) -> String? = { null },
    private val torrServerClient: TorrServerClient? = null,
    private val ensureTorrServerReadyProvider: (suspend () -> TorrServerStatus)? = null,
    private val routerStorageClient: RouterStorageClient? = null,
    private val routerConfigProvider: (suspend () -> RouterStorageConfig)? = null
) {
    private val coroutineErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled coroutine error in DownloadManagerEngine", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineErrorHandler)
    private val schedulerMutex = Mutex()
    private val sessionLock = Any()

    /** Ghost-Downloader-3 on-demand libtorrent session (auto-shuts down after 5 min idle). */
    private var ghostBtSession: SessionManager? = null

    private val activeHttpJobs = ConcurrentHashMap<String, Job>()
    private val activeSwarmWorkers = ConcurrentHashMap<String, SwarmWorkerState>()
    private val liveMetricsMap = ConcurrentHashMap<String, LiveDownloadMetrics>()
    private val exportingIds = ConcurrentHashMap.newKeySet<String>()
    private val activeHttpLiveStates = ConcurrentHashMap<String, LiveHttpWatchState>()
    private val watchingDownloadIds = ConcurrentHashMap.newKeySet<String>()

    private val _boostedDownloadId = MutableStateFlow<String?>(null)
    val boostedDownloadId: StateFlow<String?> = _boostedDownloadId.asStateFlow()

    private val progressiveProxyServer = ProgressiveDownloadProxyServer()

    private val _telemetry = MutableStateFlow(DownloadTelemetrySnapshot())
    val telemetry: StateFlow<DownloadTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _completionEvents = MutableSharedFlow<DownloadCompletionEvent>(extraBufferCapacity = 16)
    val completionEvents: SharedFlow<DownloadCompletionEvent> = _completionEvents.asSharedFlow()

    private val segmentedHttpDownloader = SegmentedHttpDownloader(okHttpClient, DOWNLOAD_UA)
    private val torrServerStreamDownloader: TorrServerStreamDownloader? =
        torrServerClient?.let { TorrServerStreamDownloader(okHttpClient, it) }
    private val routerDirectDownloadEngine: RouterDirectDownloadEngine? =
        torrServerClient?.let { RouterDirectDownloadEngine(okHttpClient, it) }
    private val networkAvailable = AtomicBoolean(true)

    private var initialized = false
    private var idleShutdownJob: Job? = null

    @Volatile
    var onDownloadsIdleCallback: (() -> Unit)? = null

    fun hasActiveOrQueuedWork(): Boolean {
        val snap = _telemetry.value
        return snap.activeCount > 0 ||
            snap.queuedCount > 0 ||
            activeSwarmWorkers.isNotEmpty() ||
            activeHttpJobs.isNotEmpty() ||
            exportingIds.isNotEmpty()
    }

    fun isInfoHashActive(infoHash: String?): Boolean {
        val clean = infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return false
        return activeSwarmWorkers.containsKey(clean) ||
            activeHttpJobs.keys.any { it.contains(clean, ignoreCase = true) }
    }

    private data class FileMeta(
        val fileIdx: Int,
        val relPath: String,
        val fileName: String,
        val fileSize: Long,
        val firstPiece: Int,
        val lastPiece: Int
    )

    private class LiveHttpWatchState(
        @Volatile var stagingFile: File,
        @Volatile var totalBytes: Long = 0L,
        @Volatile var fileName: String = "video.mkv",
        @Volatile var isSequential: Boolean = false,
        @Volatile var writtenRangesProvider: (() -> List<Pair<Long, Long>>)? = null
    )

    private class SwarmWorkerState(
        val infoHash: String,
        val activeItems: ConcurrentHashMap<String, DownloadItemEntity> = ConcurrentHashMap(),
        var job: Job? = null,
        @Volatile var handle: TorrentHandle? = null,
        @Volatile var workDir: File? = null,
        @Volatile var fileMetas: List<FileMeta> = emptyList(),
        @Volatile var pieceLength: Long = 0L,
        @Volatile var numPieces: Int = 0
    )

    fun initialize() {
        if (initialized) return
        initialized = true
        registerNetworkMonitor()
        scope.launch {
            val all = dao.getAllDownloadsOnce()
            var hasResumable = false
            for (item in all) {
                if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.EXPORTING) {
                    dao.updateDownloadStatus(item.id, DownloadStatus.QUEUED, null)
                    hasResumable = true
                } else if (item.status == DownloadStatus.QUEUED) {
                    hasResumable = true
                }
            }
            // Safe startup sweep: removes orphaned/already-exported staging files while strictly
            // preserving EVERY file belonging to DOWNLOADING, QUEUED, PAUSED, EXPORTING, or FAILED rows!
            runCatching {
                StorageCacheCleaner.sweepOrphanDownloadStaging(storageManager.getStagingRoot(), all)
            }
            if (hasResumable) {
                reconcileQueue()
            } else {
                refreshTelemetrySnapshot(all)
            }
        }
    }

    private fun registerNetworkMonitor() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            networkAvailable.set(checkCurrentNetwork(cm))
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val wasOffline = !networkAvailable.getAndSet(true)
                    if (wasOffline) {
                        scope.launch {
                            activeSwarmWorkers.values.forEach { worker ->
                                runCatching {
                                    worker.handle?.takeIf { it.isValid }?.let { h ->
                                        h.resume()
                                        h.forceReannounce()
                                        h.forceDHTAnnounce()
                                    }
                                }
                            }
                            reconcileQueue()
                        }
                    }
                }

                override fun onLost(network: Network) {
                    val stillOnline = checkCurrentNetwork(cm)
                    networkAvailable.set(stillOnline)
                    if (!stillOnline) {
                        scope.launch { refreshTelemetrySnapshot() }
                    }
                }
            })
        }
    }

    private fun checkCurrentNetwork(cm: ConnectivityManager): Boolean = runCatching {
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    fun isNetworkCurrentlyAvailable(): Boolean = networkAvailable.get()

    suspend fun enqueueDownload(item: DownloadItemEntity) {
        val prepared = ensureFolderAndFileName(item)
        dao.upsertDownload(prepared)
        syncPackStatusIfApplicable(prepared, DownloadStatus.QUEUED, null)
        reconcileQueue()
    }

    suspend fun enqueueBatch(items: List<DownloadItemEntity>) {
        if (items.isEmpty()) return
        val prepared = items.map { ensureFolderAndFileName(it) }
        dao.upsertDownloads(prepared)
        prepared.forEach { syncPackStatusIfApplicable(it, DownloadStatus.QUEUED, null) }
        reconcileQueue()
    }

    suspend fun pauseDownload(id: String) {
        val existing = dao.getDownloadById(id) ?: return
        if (existing.status == DownloadStatus.COMPLETED || existing.status == DownloadStatus.EXPORTING) return
        if (_boostedDownloadId.value == id) {
            _boostedDownloadId.value = null
        }
        dao.updateDownloadStatus(id, DownloadStatus.PAUSED, null)
        liveMetricsMap.remove(id)
        activeHttpJobs.remove(id)?.cancel()
        existing.infoHash?.lowercase(Locale.US)?.let { hash ->
            activeSwarmWorkers[hash]?.activeItems?.remove(id)
        }
        reconcileQueue()
    }

    /**
     * Toggles **Boost Focus Mode** on a specific download item:
     * - Promotes the item immediately to active `DOWNLOADING` (even if it was `QUEUED` or `PAUSED`).
     * - Assigns `Priority.TOP_PRIORITY` vs `Priority.LOW` inside shared Season-Pack swarms.
     * - Throttles other concurrent swarms/HTTP workers to keep-alive pace so ~95%+ of bandwidth
     *   converges on the boosted episode until it finishes (auto-restoring everyone on completion!).
     *
     * @return `true` if Boost Focus is now ACTIVE for [id], `false` if toggled OFF.
     */
    suspend fun toggleBoostDownload(id: String): Boolean {
        val existing = dao.getDownloadById(id) ?: return false
        if (existing.status == DownloadStatus.COMPLETED || existing.status == DownloadStatus.EXPORTING) {
            if (_boostedDownloadId.value == id) _boostedDownloadId.value = null
            return false
        }
        if (_boostedDownloadId.value == id) {
            _boostedDownloadId.value = null
            applySwarmBoostLimitsNow()
            reconcileQueue()
            return false
        }
        _boostedDownloadId.value = id
        if (existing.status == DownloadStatus.PAUSED || existing.status == DownloadStatus.FAILED) {
            dao.updateDownloadStatus(id, DownloadStatus.QUEUED, null)
        }
        reconcileQueue()
        applySwarmBoostLimitsNow()
        return true
    }

    private fun applySwarmBoostLimitsNow() {
        val boostedId = _boostedDownloadId.value
        for (worker in activeSwarmWorkers.values) {
            val h = worker.handle?.takeIf { it.isValid } ?: continue
            val hasBoosted = boostedId != null && worker.activeItems.containsKey(boostedId)
            val limit = when {
                boostedId == null -> 0
                hasBoosted -> 0
                else -> BOOST_BACKGROUND_THROTTLE_BPS
            }
            runCatching {
                h.setDownloadLimit(limit)
                if (hasBoosted) {
                    h.resume()
                    h.forceReannounce()
                    h.forceDHTAnnounce()
                }
            }
        }
    }

    /**
     * Prepares a live local HTTP proxy URL (`http://127.0.0.1:<port>/watch/...`) so the user can
     * **Watch While Downloading** the already-downloaded portion while the download keeps running
     * and prioritizes pieces ahead of the playhead!
     */
    suspend fun prepareProgressiveWatchUrl(id: String): Result<Pair<String, DownloadItemEntity>> = runCatching {
        var item = dao.getDownloadById(id) ?: error("لم يتم العثور على التنزيل.")
        if (item.status == DownloadStatus.COMPLETED && !item.savedUri.isNullOrBlank()) {
            return@runCatching item.savedUri!! to item
        }
        if (item.status == DownloadStatus.EXPORTING) {
            error("اكتمل التنزيل وجاري حفظه في المجلد — انتظر لحظة.")
        }

        // Mark as actively watched & auto-boost/promote if queued so playback starts fast!
        watchingDownloadIds.add(id)
        if (item.status == DownloadStatus.QUEUED || item.status == DownloadStatus.FAILED) {
            _boostedDownloadId.value = id
            dao.updateDownloadStatus(id, DownloadStatus.QUEUED, null)
            reconcileQueue()
            delay(180L)
            item = dao.getDownloadById(id) ?: item
        }

        val hash = item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
        val isDirectHttp = item.streamUrl.startsWith("http://", ignoreCase = true) ||
            item.streamUrl.startsWith("https://", ignoreCase = true)

        // Case 1: Active Ghost-BT Torrent swarm (live piece availability + sliding setPieceDeadline!)
        val liveWorker = hash?.let { activeSwarmWorkers[it] }
        if (!isDirectHttp && hash != null && liveWorker != null) {
            // Boost this episode inside the swarm so head+tail & playhead pieces finish first
            if (_boostedDownloadId.value == null) {
                _boostedDownloadId.value = id
                applySwarmBoostLimitsNow()
            }
            // Wait up to 4.5s for metadata to resolve if torrent just started
            var metaWait = 0
            while (liveWorker.fileMetas.isEmpty() && liveWorker.job?.isActive == true && metaWait < 45) {
                delay(100L)
                metaWait++
            }
            val metas = liveWorker.fileMetas
            if (metas.isNotEmpty()) {
                val targetIdx = pickTargetVideoFileIndex(metas, item.fileIdx)
                val targetMeta = metas[targetIdx]
                val pieceLen = liveWorker.pieceLength.coerceAtLeast(16_384L)
                val provider = buildTorrentProgressiveProvider(item, liveWorker, targetMeta, pieceLen)
                // Immediately warm Head + Tail pieces on the live download handle!
                provider.hintPlaybackOffset(0L, 1L)
                val url = progressiveProxyServer.registerSource(provider)
                return@runCatching url to item
            }
        }

        // Case 2: Active HTTP (Segmented) or TorrServer Sequential download
        val liveHttp = activeHttpLiveStates[id]
        if (liveHttp != null) {
            val provider = buildHttpProgressiveProvider(item, liveHttp)
            val url = progressiveProxyServer.registerSource(provider)
            return@runCatching url to item
        }

        // Case 3: Paused download that already has partial data in stagingPath (HTTP or TorrServer)
        val stagingFile = item.stagingPath?.takeIf { it.isNotBlank() }?.let { File(it) }
        if (stagingFile != null && stagingFile.exists() && stagingFile.length() > 0L) {
            val sidecar = File("${stagingFile.absolutePath}.ranges")
            val totalLen = item.totalBytes.coerceAtLeast(stagingFile.length())
            val isSegmented = sidecar.exists()
            val provider = object : ProgressiveSourceProvider {
                override val downloadId: String = id
                override val fileName: String = item.fileName.ifBlank { "${item.mediaTitle}.mkv" }
                override val totalLength: Long = totalLen
                override fun resolveDiskFile(): File = stagingFile
                override fun isDownloadActive(): Boolean = activeHttpJobs[id]?.isActive == true
                override fun availableContiguousBytesAt(offset: Long): Long {
                    val liveNow = activeHttpLiveStates[id]
                    if (liveNow != null) {
                        val prov = liveNow.writtenRangesProvider
                        return if (prov != null) {
                            SegmentedHttpDownloader.computeContiguousAvailableBytes(prov(), offset)
                        } else {
                            (liveNow.stagingFile.length() - offset).coerceAtLeast(0L)
                        }
                    }
                    return if (isSegmented) {
                        val parsed = parseSidecarWrittenRanges(sidecar)
                        SegmentedHttpDownloader.computeContiguousAvailableBytes(parsed, offset)
                    } else {
                        (stagingFile.length() - offset).coerceAtLeast(0L)
                    }
                }
                override fun hintPlaybackOffset(offset: Long, seekGeneration: Long) = Unit
            }
            val url = progressiveProxyServer.registerSource(provider)
            return@runCatching url to item
        }

        // Case 4: Paused Ghost-BT torrent — resume & boost it so we get live piece map!
        if (!isDirectHttp && hash != null) {
            _boostedDownloadId.value = id
            dao.updateDownloadStatus(id, DownloadStatus.QUEUED, null)
            reconcileQueue()
            var waited = 0
            while (waited < 60) {
                val w = activeSwarmWorkers[hash]
                if (w != null && w.fileMetas.isNotEmpty()) {
                    val targetIdx = pickTargetVideoFileIndex(w.fileMetas, item.fileIdx)
                    val targetMeta = w.fileMetas[targetIdx]
                    val provider = buildTorrentProgressiveProvider(
                        item = item,
                        worker = w,
                        targetMeta = targetMeta,
                        pieceLen = w.pieceLength.coerceAtLeast(16_384L)
                    )
                    provider.hintPlaybackOffset(0L, 1L)
                    val url = progressiveProxyServer.registerSource(provider)
                    return@runCatching url to item
                }
                delay(100L)
                waited++
            }
        }

        error("التنزيل لم يبدأ بعد في كتابة البيانات — انتظر بضع ثوانٍ ثم اضغط «مشاهدة الآن» مجدداً.")
    }

    private fun buildTorrentProgressiveProvider(
        item: DownloadItemEntity,
        worker: SwarmWorkerState,
        targetMeta: FileMeta,
        pieceLen: Long
    ): ProgressiveSourceProvider {
        val fileOffsetInTorrent = targetMeta.firstPiece.toLong() * pieceLen
        val totalLen = targetMeta.fileSize.coerceAtLeast(1L)
        return object : ProgressiveSourceProvider {
            override val downloadId: String = item.id
            override val fileName: String = targetMeta.fileName.ifBlank { item.fileName.ifBlank { "video.mkv" } }
            override val totalLength: Long = totalLen

            override fun resolveDiskFile(): File? =
                worker.workDir?.let { File(it, targetMeta.relPath) }

            override fun isDownloadActive(): Boolean =
                worker.job?.isActive == true && worker.activeItems.containsKey(item.id)

            override fun availableContiguousBytesAt(offset: Long): Long {
                val h = worker.handle?.takeIf { it.isValid } ?: return 0L
                if (offset < 0L || offset >= totalLen) return 0L
                val absStart = fileOffsetInTorrent + offset
                val startPiece = (absStart / pieceLen).toInt().coerceIn(targetMeta.firstPiece, targetMeta.lastPiece)
                if (!runCatching { h.havePiece(startPiece) }.getOrDefault(false)) return 0L

                var contiguousEndAbs = ((startPiece + 1L) * pieceLen)
                var p = startPiece + 1
                var checked = 0
                while (p <= targetMeta.lastPiece && checked < 16) {
                    if (!runCatching { h.havePiece(p) }.getOrDefault(false)) break
                    contiguousEndAbs = (p + 1L) * pieceLen
                    p++
                    checked++
                }
                val maxAbs = fileOffsetInTorrent + totalLen
                return (minOf(contiguousEndAbs, maxAbs) - absStart).coerceAtLeast(0L)
            }

            override fun hintPlaybackOffset(offset: Long, seekGeneration: Long) {
                val h = worker.handle?.takeIf { it.isValid } ?: return
                runCatching {
                    // Always keep Head (2 pieces) + Tail (1 piece for MKV Cues / MP4 moov) high priority
                    for (hp in targetMeta.firstPiece..minOf(targetMeta.firstPiece + 1, targetMeta.lastPiece)) {
                        if (!h.havePiece(hp)) h.setPieceDeadline(hp, 45)
                    }
                    if (!h.havePiece(targetMeta.lastPiece)) {
                        h.setPieceDeadline(targetMeta.lastPiece, 85)
                    }
                    // Sliding 10-piece deadline window ahead of live playback offset!
                    val absOff = fileOffsetInTorrent + offset.coerceIn(0L, totalLen - 1L)
                    val curPiece = (absOff / pieceLen).toInt().coerceIn(targetMeta.firstPiece, targetMeta.lastPiece)
                    val windowEnd = minOf(targetMeta.lastPiece, curPiece + 9)
                    for (p in curPiece..windowEnd) {
                        if (!h.havePiece(p)) {
                            val deadlineMs = 50 + (p - curPiece) * 85
                            h.setPieceDeadline(p, deadlineMs)
                        }
                    }
                }
            }
        }
    }

    private fun buildHttpProgressiveProvider(
        item: DownloadItemEntity,
        liveState: LiveHttpWatchState
    ): ProgressiveSourceProvider {
        return object : ProgressiveSourceProvider {
            override val downloadId: String = item.id
            override val fileName: String get() = liveState.fileName.ifBlank { item.fileName.ifBlank { "video.mkv" } }
            override val totalLength: Long
                get() = liveState.totalBytes.takeIf { it > 0L }
                    ?: item.totalBytes.takeIf { it > 0L }
                    ?: liveState.stagingFile.length()

            override fun resolveDiskFile(): File = liveState.stagingFile

            override fun isDownloadActive(): Boolean = activeHttpJobs[item.id]?.isActive == true

            override fun availableContiguousBytesAt(offset: Long): Long {
                if (offset < 0L) return 0L
                val rangesProv = liveState.writtenRangesProvider
                if (rangesProv != null && !liveState.isSequential) {
                    return SegmentedHttpDownloader.computeContiguousAvailableBytes(rangesProv(), offset)
                }
                return (liveState.stagingFile.length() - offset).coerceAtLeast(0L)
            }

            override fun hintPlaybackOffset(offset: Long, seekGeneration: Long) = Unit
        }
    }

    private fun parseSidecarWrittenRanges(sidecarFile: File): List<Pair<Long, Long>> = runCatching {
        if (!sidecarFile.exists()) return@runCatching emptyList()
        val raw = sidecarFile.readText().trim()
        if (!raw.startsWith("v2|")) return@runCatching emptyList()
        val parts = raw.split("|")
        if (parts.size != 3) return@runCatching emptyList()
        parts[2].split(";").mapNotNull { token ->
            val nums = token.split(":").mapNotNull { it.toLongOrNull() }
            if (nums.size == 3 && nums[1] > nums[0]) nums[0] to nums[1] else null
        }
    }.getOrDefault(emptyList())

    suspend fun resumeDownload(id: String) {
        val existing = dao.getDownloadById(id) ?: return
        if (existing.status == DownloadStatus.COMPLETED) return
        dao.updateDownloadStatus(id, DownloadStatus.QUEUED, null)
        reconcileQueue()
    }

    suspend fun retryDownload(id: String) {
        val existing = dao.getDownloadById(id) ?: return
        dao.updateDownloadStatus(id, DownloadStatus.QUEUED, null)
        reconcileQueue()
    }

    suspend fun pauseAll() {
        val all = dao.getAllDownloadsOnce()
        for (item in all) {
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                dao.updateDownloadStatus(item.id, DownloadStatus.PAUSED, null)
                liveMetricsMap.remove(item.id)
                activeHttpJobs.remove(item.id)?.cancel()
                item.infoHash?.lowercase(Locale.US)?.let { hash ->
                    activeSwarmWorkers[hash]?.activeItems?.remove(item.id)
                }
            }
        }
        reconcileQueue()
    }

    suspend fun resumeAll() {
        val all = dao.getAllDownloadsOnce()
        for (item in all) {
            if (item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.FAILED) {
                dao.updateDownloadStatus(item.id, DownloadStatus.QUEUED, null)
            }
        }
        reconcileQueue()
    }

    suspend fun setMaxConcurrentDownloads(count: Int) {
        preferencesManager.setMaxConcurrentDownloads(count)
        reconcileQueue()
    }

    suspend fun setHttpDownloadSegments(count: Int) {
        preferencesManager.setHttpDownloadSegments(count.coerceIn(2, 16))
    }

    suspend fun setTorrentDownloadEngine(engine: String) {
        preferencesManager.setTorrentDownloadEngine(engine)
    }

    suspend fun deleteDownload(id: String) {
        val existing = dao.getDownloadById(id)
        if (_boostedDownloadId.value == id) _boostedDownloadId.value = null
        watchingDownloadIds.remove(id)
        progressiveProxyServer.unregisterSource(id)
        activeHttpLiveStates.remove(id)
        liveMetricsMap.remove(id)
        activeHttpJobs.remove(id)?.cancel()
        if (existing != null) {
            val prefs = preferencesManager.preferencesFlow.first()
            val hash = existing.infoHash?.lowercase(Locale.US)
            if (hash != null) {
                activeSwarmWorkers[hash]?.activeItems?.remove(id)
            }
            val savedSubs = dao.getSubtitlesForDownload(id)
            if (existing.isRouterHdd) {
                val rClient = routerStorageClient
                val rConfig = runCatching { routerConfigProvider?.invoke() }.getOrNull()
                if (rClient != null && rConfig != null && rConfig.isConfigured) {
                    val shareOverride = existing.remoteShareName.orEmpty()
                    existing.remoteRelativePath?.takeIf { it.isNotBlank() }?.let { remotePath ->
                        runCatching { rClient.deleteRemoteFile(rConfig, remotePath, shareOverride) }
                        runCatching {
                            rClient.deleteRemoteFile(
                                rConfig,
                                "$remotePath${SmbRemoteWriteTarget.PART_SUFFIX}",
                                shareOverride
                            )
                        }
                    }
                    savedSubs.forEach { sub ->
                        val subRemote = sub.savedUri.removePrefix("router://")
                            .substringAfter('/', sub.savedUri)
                        if (subRemote.isNotBlank()) {
                            runCatching { rClient.deleteRemoteFile(rConfig, subRemote, shareOverride) }
                        }
                    }
                }
                dao.deleteSubtitlesForDownload(id)
            } else {
                savedSubs.forEach { sub ->
                    storageManager.deleteSavedUri(
                        uriString = sub.savedUri,
                        relativeFolder = existing.relativeFolder,
                        customTreeUri = prefs.customDownloadTreeUri
                    )
                }
                dao.deleteSubtitlesForDownload(id)
                storageManager.deleteSavedUri(
                    uriString = existing.savedUri,
                    relativeFolder = existing.relativeFolder,
                    customTreeUri = prefs.customDownloadTreeUri
                )
                existing.stagingPath?.let { path ->
                    runCatching {
                        val f = File(path)
                        if (f.exists() && f.isFile) f.delete()
                        val sidecar = File("$path.ranges")
                        if (sidecar.exists()) sidecar.delete()
                    }
                }
            }
            syncPackStatusIfApplicable(existing, "NONE", null)
        }
        dao.deleteDownloadById(id)
        reconcileQueue()
    }

    fun triggerReconcile() {
        scope.launch { reconcileQueue() }
    }

    private suspend fun reconcileQueue() = schedulerMutex.withLock {
        val prefs = preferencesManager.preferencesFlow.first()
        val maxConcurrent = prefs.maxConcurrentDownloads.coerceIn(1, 6)
        // Download engine operates 100% independently of the streaming engine choice
        val torrentDlMode = TorrentDownloadEngineMode.fromKey(prefs.torrentDownloadEngine)
        val all = dao.getAllDownloadsOnce()

        val exporting = all.filter { it.status == DownloadStatus.EXPORTING }
        val currentlyDownloading = all.filter { it.status == DownloadStatus.DOWNLOADING }
        val queued = all.filter { it.status == DownloadStatus.QUEUED }

        // Clear stale boost if item no longer active/queued
        val currentBoostId = _boostedDownloadId.value
        if (currentBoostId != null && all.none {
                it.id == currentBoostId &&
                    (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED)
            }
        ) {
            _boostedDownloadId.value = null
        }
        val activeBoostId = _boostedDownloadId.value

        // Always prioritize Boosted item at the very top of active slots!
        val orderedDownloading = if (activeBoostId != null) {
            currentlyDownloading.sortedByDescending { it.id == activeBoostId }
        } else currentlyDownloading
        val orderedQueued = if (activeBoostId != null) {
            queued.sortedByDescending { it.id == activeBoostId }
        } else queued

        val desiredActive = mutableListOf<DownloadItemEntity>()
        // If boosted item is currently QUEUED, pull it into slot #0 immediately!
        val boostedQueuedItem = activeBoostId?.let { bid -> orderedQueued.firstOrNull { it.id == bid } }
        if (boostedQueuedItem != null) {
            dao.updateDownloadStatus(boostedQueuedItem.id, DownloadStatus.DOWNLOADING, null)
            syncPackStatusIfApplicable(boostedQueuedItem, DownloadStatus.DOWNLOADING, null)
            desiredActive.add(boostedQueuedItem.copy(status = DownloadStatus.DOWNLOADING))
        }

        val remainingFromDownloading = (maxConcurrent - desiredActive.size).coerceAtLeast(0)
        orderedDownloading.take(remainingFromDownloading).forEach { desiredActive.add(it) }
        if (orderedDownloading.size > remainingFromDownloading) {
            orderedDownloading.drop(remainingFromDownloading).forEach { excess ->
                dao.updateDownloadStatus(excess.id, DownloadStatus.QUEUED, null)
                liveMetricsMap.remove(excess.id)
                activeHttpJobs.remove(excess.id)?.cancel()
                excess.infoHash?.lowercase(Locale.US)?.let { h ->
                    activeSwarmWorkers[h]?.activeItems?.remove(excess.id)
                }
            }
        }

        val slotsFree = (maxConcurrent - desiredActive.size).coerceAtLeast(0)
        if (slotsFree > 0) {
            orderedQueued
                .filter { it.id != boostedQueuedItem?.id }
                .take(slotsFree)
                .forEach { nextItem ->
                    dao.updateDownloadStatus(nextItem.id, DownloadStatus.DOWNLOADING, null)
                    syncPackStatusIfApplicable(nextItem, DownloadStatus.DOWNLOADING, null)
                    desiredActive.add(nextItem.copy(status = DownloadStatus.DOWNLOADING))
                }
        }

        val desiredIds = desiredActive.map { it.id }.toSet()

        activeHttpJobs.keys.toList().forEach { id ->
            if (id !in desiredIds) {
                activeHttpJobs.remove(id)?.cancel()
                liveMetricsMap.remove(id)
            }
        }

        val desiredGhostBtByHash = mutableMapOf<String, MutableList<DownloadItemEntity>>()
        val desiredDirectOrTorrServeHttp = mutableListOf<DownloadItemEntity>()

        for (item in desiredActive) {
            if (item.isRouterHdd) {
                desiredDirectOrTorrServeHttp.add(item)
                continue
            }
            val isDirectHttp = item.streamUrl.startsWith("http://", ignoreCase = true) ||
                item.streamUrl.startsWith("https://", ignoreCase = true)
            val hash = item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            if (!isDirectHttp && hash != null) {
                if (torrentDlMode == TorrentDownloadEngineMode.TORRSERVE_HTTP &&
                    torrServerStreamDownloader != null &&
                    ensureTorrServerReadyProvider != null
                ) {
                    desiredDirectOrTorrServeHttp.add(item)
                } else {
                    desiredGhostBtByHash.getOrPut(hash) { mutableListOf() }.add(item)
                }
            } else {
                desiredDirectOrTorrServeHttp.add(item)
            }
        }

        // Trim or stop Ghost-BT swarms no longer desired
        activeSwarmWorkers.entries.toList().forEach { (hash, worker) ->
            val wantedForHash = desiredGhostBtByHash[hash].orEmpty()
            val wantedIdsForHash = wantedForHash.map { it.id }.toSet()
            worker.activeItems.keys.toList().forEach { id ->
                if (id !in wantedIdsForHash) {
                    worker.activeItems.remove(id)
                    liveMetricsMap.remove(id)
                }
            }
            if (wantedForHash.isEmpty()) {
                worker.job?.cancel()
                activeSwarmWorkers.remove(hash)
                cleanupSwarmHandle(hash, worker)
            }
        }

        // Launch Mode A: Exact Ghost-Downloader-3 pure libtorrent workers
        for ((hash, itemsForHash) in desiredGhostBtByHash) {
            val worker = activeSwarmWorkers.getOrPut(hash) { SwarmWorkerState(hash) }
            itemsForHash.forEach { worker.activeItems[it.id] = it }
            if (worker.job == null || worker.job?.isActive != true) {
                worker.job = scope.launch { runGhostBitTorrentWorker(worker) }
            }
        }

        // Launch Direct-to-HDD (0 MB Phone Storage), Direct HTTP, or TorrServer HTTP stream-to-disk
        for (item in desiredDirectOrTorrServeHttp) {
            if (activeHttpJobs[item.id]?.isActive != true) {
                val isDirectHttp = item.streamUrl.startsWith("http://", ignoreCase = true) ||
                    item.streamUrl.startsWith("https://", ignoreCase = true)
                activeHttpJobs[item.id] = when {
                    item.isRouterHdd -> scope.launch { runRouterHddDownloadWorker(item) }
                    isDirectHttp -> scope.launch { runHttpDownloadWorker(item) }
                    else -> scope.launch { runTorrServerTorrentDownloadWorker(item) }
                }
            }
        }

        refreshTelemetrySnapshot(all)

        val hasPendingWork = desiredActive.isNotEmpty() || queued.isNotEmpty() || exporting.isNotEmpty()
        if (hasPendingWork) {
            idleShutdownJob?.cancel()
            idleShutdownJob = null
            startOrUpdateForegroundService()
        } else {
            scheduleIdleSessionShutdown()
            onDownloadsIdleCallback?.invoke()
        }
    }

    /**
     * Exact Ghost-Downloader-3 idle timer: keeps session warm briefly for back-to-back tasks,
     * then shuts down cleanly after 5 minutes of zero active torrent downloads.
     */
    private fun scheduleIdleSessionShutdown() {
        if (idleShutdownJob?.isActive == true) return
        idleShutdownJob = scope.launch {
            delay(GHOST_IDLE_SHUTDOWN_MS)
            shutdownIfIdleNow()
        }
    }

    fun shutdownIfIdleNow() {
        val snap = _telemetry.value
        val hasWork = snap.activeCount > 0 || snap.queuedCount > 0 ||
            activeSwarmWorkers.isNotEmpty() || activeHttpJobs.isNotEmpty() || exportingIds.isNotEmpty()
        if (hasWork) return
        synchronized(sessionLock) {
            val sm = ghostBtSession ?: return
            saveDhtStateLocked(sm)
            ghostBtSession = null
            runCatching {
                if (sm.isRunning) sm.stop()
            }.onFailure { err ->
                Log.w(TAG, "Error stopping idle ghostBtSession: ${err.message}")
            }
        }
    }

    private fun dhtStateFile(): File = File(context.cacheDir, SHARED_DHT_STATE_FILE)

    private fun saveDhtStateLocked(sm: SessionManager) {
        runCatching {
            if (!sm.isRunning) return
            val bytes = sm.saveState()
            if (bytes != null && bytes.isNotEmpty()) {
                val target = dhtStateFile()
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(target)
            }
        }
    }

    // ==================== MODE A: EXACT GHOST-DOWNLOADER-3 BITTORRENT WORKER ====================

    private suspend fun runGhostBitTorrentWorker(worker: SwarmWorkerState) {
        val hash = worker.infoHash
        val exportJobs = mutableListOf<Job>()
        try {
            val firstSample = worker.activeItems.values.firstOrNull() ?: return

            val freeBytes = storageManager.getAvailableStagingBytes()
            if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                failSwarmItems(worker, "مساحة التخزين غير كافية على الجهاز. يرجى تحرير بعض المساحة ثم المحاولة.")
                return
            }

            worker.activeItems.values.forEach { item ->
                liveMetricsMap[item.id] = LiveDownloadMetrics(
                    id = item.id,
                    downloadedBytes = item.downloadedBytes,
                    totalBytes = item.totalBytes,
                    speedBps = 0L,
                    seeds = 0,
                    peers = 0,
                    status = DownloadStatus.DOWNLOADING,
                    isSharedSwarm = worker.activeItems.size > 1,
                    isBoosted = _boostedDownloadId.value == item.id
                )
            }
            refreshTelemetrySnapshot()

            // Parallel Turbo Start: race Debrid check (1.5s cap) + HTTPS `.torrent` fast-cache (1.8s)
            // + libtorrent session bootstrap ALL AT ONCE instead of waiting serially!
            val prefs = preferencesManager.preferencesFlow.first()
            val netProfile = NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
            val snapshotForStart = worker.activeItems.values.toList()

            val workDir = File(storageManager.getStagingRoot(), "ghost_bt_${hash.take(16)}").apply { mkdirs() }
            worker.workDir = workDir
            val cachedTorrentFile = File(workDir, "$hash.torrent")
            val fastResumeFile = File(workDir, "$hash.fastresume")

            val (directResolvedByItem, fastTorrentPair, sm) = coroutineScope {
                val debridDeferred = async {
                    val map = mutableMapOf<String, String>()
                    val checks = snapshotForStart.map { item ->
                        async {
                            val resolved = withTimeoutOrNull(1_500L) {
                                runCatching { resolveDirectHttpProvider(hash, item.fileIdx) }.getOrNull()
                            }
                            if (!resolved.isNullOrBlank()) item.id to resolved else null
                        }
                    }
                    checks.awaitAll().filterNotNull().forEach { (k, v) -> map[k] = v }
                    map
                }
                val fastMetaDeferred = async {
                    // Tier 0 (0ms): Instant shared `.torrent` cache hit (from StreamsScreen button or prior session)!
                    val sharedCachedBytes = TorrentFileCacheStore.getCachedBytes(hash)
                    val sharedTi = sharedCachedBytes?.let { bytes ->
                        runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid }
                    }
                    if (sharedTi != null) {
                        sharedCachedBytes to sharedTi
                    } else {
                        // Instant local workDir hit when resuming a paused torrent (0ms, zero network!)
                        val localTi = cachedTorrentFile
                            .takeIf { it.exists() && it.length() in 32L..(16L * 1024L * 1024L) }
                            ?.let { f -> runCatching { TorrentInfo(f) }.getOrNull()?.takeIf { it.isValid } }
                        if (localTi != null) {
                            null to localTi
                        } else {
                            val raw = TorrentMetadataFastFetcher.fetchTorrentFileBytes(hash, timeoutMs = 1_800L)
                            val ti = raw?.let { bytes -> runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid } }
                            if (ti != null) raw to ti else null
                        }
                    }
                }
                val sessionDeferred = async { ensureGhostBtSessionStarted(netProfile) }

                val resolvedMap = debridDeferred.await()
                val session = sessionDeferred.await()
                val tiFastPair = withTimeoutOrNull(1_100L) { fastMetaDeferred.await() }
                Triple(resolvedMap, tiFastPair, session)
            }
            val fastTorrentBytes = fastTorrentPair?.first
            val fastTorrentInfo = fastTorrentPair?.second
            if (fastTorrentBytes != null && !cachedTorrentFile.exists()) {
                runCatching { writeFileAtomically(cachedTorrentFile, fastTorrentBytes) }
            }

            if (directResolvedByItem.isNotEmpty() && directResolvedByItem.size == worker.activeItems.size) {
                directResolvedByItem.forEach { (itemId, httpUrl) ->
                    val orig = worker.activeItems.remove(itemId) ?: return@forEach
                    dao.upsertDownload(orig.copy(streamUrl = httpUrl, updatedAt = System.currentTimeMillis()))
                }
                activeSwarmWorkers.remove(hash)
                reconcileQueue()
                return
            }

            val cachedTrackers = TorrentFileCacheStore.getCachedSummary(hash)?.trackerUrls.orEmpty()
            val sources = (firstSample.sourcesJoined.lines().filter { it.isNotBlank() } +
                cachedTrackers.map { "tracker:$it" }).distinct()
            val magnet = VerifiedPublicTrackers.buildRichMagnetUri(
                infoHash = hash,
                existingMagnet = firstSample.magnetUrl,
                displayName = firstSample.mediaTitle,
                extraSources = sources
            )

            // Instant metadata + .fastresume hit skips 10–60s DHT wait & full SHA-1 piece re-hash on resume!
            val sha1 = runCatching { Sha1Hash.parseHex(hash) }.getOrNull()
            var handle = synchronized(sessionLock) {
                sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
            }
            if (handle == null) {
                synchronized(sessionLock) {
                    if (fastTorrentInfo != null) {
                        val validResume = fastResumeFile.takeIf { it.exists() && it.length() > 32L }
                        if (validResume != null) {
                            Log.i(TAG, "Ghost-BT instant .fastresume hit for $hash (${fastTorrentInfo.numFiles()} files)")
                            runCatching {
                                sm.download(fastTorrentInfo, workDir, validResume, null, null, torrent_flags_t())
                            }.onFailure {
                                sm.download(fastTorrentInfo, workDir)
                            }
                        } else {
                            Log.i(TAG, "Ghost-BT instant HTTPS .torrent hit for $hash (${fastTorrentInfo.numFiles()} files)")
                            sm.download(fastTorrentInfo, workDir)
                        }
                    } else {
                        sm.download(magnet, workDir, torrent_flags_t())
                    }
                }
                repeat(60) {
                    handle = sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
                    if (handle != null) return@repeat
                    delay(40L)
                }
            }
            val validHandle = handle ?: error("تعذر بدء جلسة التورنت لهذا الرابط.")
            worker.handle = validHandle

            runCatching {
                val boostId = _boostedDownloadId.value
                val dlLimit = if (boostId != null && !worker.activeItems.containsKey(boostId)) {
                    BOOST_BACKGROUND_THROTTLE_BPS
                } else 0
                validHandle.setDownloadLimit(dlLimit)
                validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                validHandle.unsetFlags(TorrentFlags.PAUSED)
                validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                validHandle.resume()
            }
            getAllTrackers(sources).forEach { tr -> runCatching { validHandle.addTracker(AnnounceEntry(tr)) } }
            runCatching {
                validHandle.forceReannounce()
                validHandle.forceDHTAnnounce()
            }

            // Wait cleanly for metadata (already instant when fastTorrentInfo hit!)
            val metaDeadline = System.currentTimeMillis() + 30_000L
            var resolvedTi: TorrentInfo? = fastTorrentInfo
            var reannounced = false
            while (resolvedTi == null && scope.isActive && System.currentTimeMillis() < metaDeadline && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                if (st != null && st.hasMetadata()) {
                    resolvedTi = runCatching { validHandle.torrentFile() }.getOrNull()
                    if (resolvedTi != null && resolvedTi.isValid) break
                }
                if (!reannounced && System.currentTimeMillis() > metaDeadline - 27_500L) {
                    reannounced = true
                    runCatching {
                        validHandle.forceReannounce()
                        validHandle.forceDHTAnnounce()
                    }
                }
                delay(60L)
            }
            val ti = resolvedTi?.takeIf { it.isValid } ?: run {
                failSwarmItems(worker, "لم يتم العثور على مصادر (Seeds) كافية للتنزيل.")
                return
            }

            // Persist resolved peer metadata to shared `.torrent` cache + warmed DHT table asynchronously
            scope.launch {
                if (!TorrentFileCacheStore.hasCachedTorrent(hash)) {
                    TorrentFileCacheStore.saveFromLibtorrentInfo(
                        infoHash = hash,
                        torrentInfo = ti,
                        extraTrackers = getAllTrackers(sources),
                        sourceTier = TorrentFetchTier.PEER_UT_METADATA
                    )
                }
                synchronized(sessionLock) { ghostBtSession?.let { saveDhtStateLocked(it) } }
            }

            val numPieces = ti.numPieces().coerceAtLeast(1)
            val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
            val fileMetas = extractFileMetas(ti, pieceLen, numPieces)
            val numFiles = fileMetas.size
            if (numFiles <= 0) {
                failSwarmItems(worker, "ملف التورنت لا يحتوي على ملفات صالحة.")
                return
            }
            worker.fileMetas = fileMetas
            worker.pieceLength = pieceLen
            worker.numPieces = numPieces

            val prevFileBytes = HashMap<String, Long>()
            var lastDbFlushMs = 0L
            var lastPrioritySignature = ""
            var lastTrackerReannounceMs = System.currentTimeMillis()
            var lastDhtReannounceMs = System.currentTimeMillis()
            var lastResumeSaveMs = System.currentTimeMillis()
            var lowSpeedTicks = 0
            var pollTick = 0

            while (scope.isActive && worker.activeItems.isNotEmpty() && validHandle.isValid) {
                pollTick++
                val activeSnapshot = worker.activeItems.values.toList()
                val resolvedFileMetaMap = HashMap<String, FileMeta>()
                for (item in activeSnapshot) {
                    val idx = pickTargetVideoFileIndex(fileMetas, item.fileIdx)
                    resolvedFileMetaMap[item.id] = fileMetas[idx]
                }

                // CRASH-PROOF PER-FILE PRIORITY ASSIGNMENT (with Boost Focus TOP_PRIORITY vs LOW!):
                // Uses individual `validHandle.filePriority(idx, prio)` inside `0 until ti.numFiles()`.
                val currentBoostId = _boostedDownloadId.value
                val activeIdxSet = resolvedFileMetaMap.values.map { it.fileIdx }.toSet()
                val boostedIdxSet = currentBoostId?.let { bid ->
                    resolvedFileMetaMap[bid]?.fileIdx?.let { setOf(it) }
                }.orEmpty()
                val sig = "${activeIdxSet.sorted().joinToString(",")}|boost=${boostedIdxSet.joinToString(",")}|bg=${currentBoostId != null && boostedIdxSet.isEmpty()}"
                if (sig != lastPrioritySignature) {
                    lastPrioritySignature = sig
                    val assignments = computeSafePerFilePriorities(
                        totalFiles = ti.numFiles(),
                        activeFileIndices = activeIdxSet,
                        boostedFileIndices = boostedIdxSet
                    )
                    for ((idx, prio) in assignments) {
                        runCatching { validHandle.filePriority(idx, prio) }
                    }
                    runCatching {
                        val dlLimit = if (currentBoostId != null && boostedIdxSet.isEmpty()) {
                            BOOST_BACKGROUND_THROTTLE_BPS
                        } else 0
                        validHandle.setDownloadLimit(dlLimit)
                        validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                        validHandle.unsetFlags(TorrentFlags.PAUSED)
                        validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        validHandle.resume()
                        if (boostedIdxSet.isNotEmpty()) {
                            validHandle.forceReannounce()
                            validHandle.forceDHTAnnounce()
                        }
                    }
                }

                val isOnline = networkAvailable.get()
                val status = runCatching { validHandle.status() }.getOrNull()
                val swarmSpeed = if (isOnline) status?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L else 0L
                val seeds = if (isOnline) status?.numSeeds()?.coerceAtLeast(0) ?: 0 else 0
                val peers = if (isOnline) status?.numPeers()?.coerceAtLeast(0) ?: 0 else 0
                val totalWantedDone = status?.totalWantedDone()?.coerceAtLeast(0L) ?: 0L
                val isSwarmFinished = status?.isFinished == true || status?.isSeeding == true

                val nowMs = System.currentTimeMillis()
                // Anti-ban peer recovery: probe DHT every 20s when slow, but respect 45s cooldown on public trackers!
                if (isOnline && swarmSpeed < 32_768L) {
                    lowSpeedTicks++
                    if (lowSpeedTicks >= 8) {
                        if (nowMs - lastDhtReannounceMs >= 20_000L) {
                            lastDhtReannounceMs = nowMs
                            runCatching {
                                validHandle.resume()
                                validHandle.forceDHTAnnounce()
                            }
                        }
                        if (nowMs - lastTrackerReannounceMs >= 45_000L) {
                            lastTrackerReannounceMs = nowMs
                            runCatching { validHandle.forceReannounce() }
                        }
                        lowSpeedTicks = 0
                    }
                } else {
                    lowSpeedTicks = 0
                }
                // Periodically checkpoint .fastresume every 30s so crashes/pauses resume in <1s without re-hashing
                if (nowMs - lastResumeSaveMs >= 30_000L) {
                    lastResumeSaveMs = nowMs
                    runCatching {
                        if (validHandle.needSaveResumeData()) {
                            validHandle.saveResumeData()
                        }
                    }
                }

                val shouldFlushDb = nowMs - lastDbFlushMs >= 2_000L
                val isShared = activeSnapshot.size > 1
                var totalDeltaSum = 0L
                val perItemDelta = HashMap<String, Long>()
                val perItemBytes = HashMap<String, Long>()
                val perItemComplete = HashMap<String, Boolean>()

                for (item in activeSnapshot) {
                    val meta = resolvedFileMetaMap[item.id] ?: continue
                    val fileSize = meta.fileSize.coerceAtLeast(1L)
                    val totalPiecesInFile = (meta.lastPiece - meta.firstPiece + 1).coerceAtLeast(1)

                    // Avoid thousands of per-piece JNI calls every 700ms on single-file torrents!
                    // Use libtorrent's O(1) totalWantedDone while mid-download, and verify exact pieces near completion.
                    val needsPieceScan = isShared ||
                        isSwarmFinished ||
                        totalWantedDone >= (fileSize * 98L) / 100L ||
                        (pollTick % 6 == 0)

                    val (effectiveBytes, allPiecesComplete) = if (!needsPieceScan && activeSnapshot.size == 1) {
                        val clamped = totalWantedDone.coerceIn(0L, (fileSize - 1L).coerceAtLeast(0L))
                        clamped to false
                    } else {
                        var completedPieces = 0
                        for (p in meta.firstPiece..meta.lastPiece) {
                            if (runCatching { validHandle.havePiece(p) }.getOrDefault(false)) {
                                completedPieces++
                            }
                        }
                        val allComplete = completedPieces >= totalPiecesInFile
                        val pieceBytes = if (allComplete) {
                            fileSize
                        } else {
                            ((completedPieces.toLong() * fileSize) / totalPiecesInFile.toLong())
                                .coerceIn(0L, (fileSize - 1L).coerceAtLeast(0L))
                        }
                        val bestBytes = if (!allComplete && activeSnapshot.size == 1 && totalWantedDone > pieceBytes) {
                            totalWantedDone.coerceIn(pieceBytes, (fileSize - 1L).coerceAtLeast(0L))
                        } else {
                            pieceBytes
                        }
                        bestBytes to allComplete
                    }

                    perItemBytes[item.id] = effectiveBytes
                    perItemComplete[item.id] = allPiecesComplete

                    val prev = prevFileBytes[item.id] ?: effectiveBytes
                    val delta = (effectiveBytes - prev).coerceAtLeast(0L)
                    prevFileBytes[item.id] = effectiveBytes
                    perItemDelta[item.id] = delta
                    totalDeltaSum += delta
                }

                for (item in activeSnapshot) {
                    val meta = resolvedFileMetaMap[item.id] ?: continue
                    val fileSize = meta.fileSize.coerceAtLeast(1L)
                    val downloaded = (perItemBytes[item.id] ?: item.downloadedBytes).coerceIn(0L, fileSize)
                    val allPiecesComplete = perItemComplete[item.id] == true
                    val sourceDiskFile = File(workDir, meta.relPath)
                    val readyToExport = allPiecesComplete && sourceDiskFile.exists() && sourceDiskFile.length() > 0L

                    val itemSpeed = when {
                        !isOnline -> 0L
                        activeSnapshot.size == 1 -> swarmSpeed
                        totalDeltaSum > 0L -> (swarmSpeed * (perItemDelta[item.id] ?: 0L)) / totalDeltaSum
                        else -> swarmSpeed / activeSnapshot.size.coerceAtLeast(1)
                    }
                    val remaining = (fileSize - downloaded).coerceAtLeast(0L)
                    val eta = if (itemSpeed > 1024L) remaining / itemSpeed else null

                    liveMetricsMap[item.id] = LiveDownloadMetrics(
                        id = item.id,
                        downloadedBytes = downloaded,
                        totalBytes = fileSize,
                        speedBps = itemSpeed,
                        seeds = seeds,
                        peers = peers,
                        status = if (readyToExport) DownloadStatus.EXPORTING else DownloadStatus.DOWNLOADING,
                        isSharedSwarm = isShared,
                        etaSeconds = eta,
                        isWaitingForNetwork = !isOnline,
                        isBoosted = currentBoostId == item.id
                    )

                    if (shouldFlushDb && !readyToExport) {
                        dao.updateDownloadProgress(
                            id = item.id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = downloaded,
                            totalBytes = fileSize,
                            speedBps = itemSpeed,
                            seeds = seeds,
                            peers = peers,
                            updatedAt = nowMs
                        )
                    }

                    if (readyToExport && exportingIds.add(item.id)) {
                        if (_boostedDownloadId.value == item.id) {
                            _boostedDownloadId.value = null
                            applySwarmBoostLimitsNow()
                        }
                        dao.updateDownloadStatus(item.id, DownloadStatus.EXPORTING, null)
                        runCatching { validHandle.flushCache() }
                        worker.activeItems.remove(item.id)
                        val job = scope.launch {
                            try {
                                var stableChecks = 0
                                var lastLen = -1L
                                repeat(24) { attempt ->
                                    if (attempt == 4 || attempt == 10) {
                                        runCatching { if (validHandle.isValid) validHandle.flushCache() }
                                    }
                                    val curLen = if (sourceDiskFile.exists()) sourceDiskFile.length() else 0L
                                    if (curLen >= fileSize && curLen == lastLen) {
                                        stableChecks++
                                        if (stableChecks >= 2) return@repeat
                                    } else {
                                        stableChecks = 0
                                    }
                                    lastLen = curLen
                                    delay(150L)
                                }
                                delay(200L)
                                exportCompletedDownload(
                                    item = item.copy(totalBytes = fileSize, downloadedBytes = fileSize),
                                    sourceDiskFile = sourceDiskFile,
                                    originalSourceFileName = meta.fileName,
                                    deleteSourceAfterExport = false
                                )
                            } finally {
                                exportingIds.remove(item.id)
                                reconcileQueue()
                            }
                        }
                        exportJobs.add(job)
                    }
                }

                if (shouldFlushDb) lastDbFlushMs = nowMs
                refreshTelemetrySnapshot()
                delay(if (pollTick <= 25) 450L else 650L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (scope.isActive && worker.activeItems.isNotEmpty()) {
                Log.e(TAG, "Ghost-BT download failed for $hash", t)
                failSwarmItems(worker, t.localizedMessage ?: "تعذر إكمال تنزيل التورنت.")
            }
        } finally {
            withContext(NonCancellable) {
                exportJobs.forEach { job -> runCatching { job.join() } }
                if (worker.activeItems.isEmpty()) {
                    activeSwarmWorkers.remove(hash)
                    cleanupSwarmHandle(hash, worker)
                    scope.launch { reconcileQueue() }
                }
            }
        }
    }

    // ==================== MODE B: TORRSERVER HTTP STREAM-TO-DISK WORKER ====================

    private suspend fun runTorrServerTorrentDownloadWorker(item: DownloadItemEntity) {
        val id = item.id
        val hash = item.infoHash?.trim()?.lowercase(Locale.US)
        try {
            if (hash.isNullOrBlank()) error("معرّف التورنت غير صالح.")
            val downloader = torrServerStreamDownloader ?: error("عميل TorrServer غير متاح.")
            val readyProvider = ensureTorrServerReadyProvider ?: error("خادم TorrServer غير متاح.")

            // Check Debrid first if user configured a Debrid key
            val debridUrl = withTimeoutOrNull(3_000L) {
                runCatching { resolveDirectHttpProvider(hash, item.fileIdx) }.getOrNull()
            }
            if (!debridUrl.isNullOrBlank()) {
                dao.upsertDownload(item.copy(streamUrl = debridUrl, updatedAt = System.currentTimeMillis()))
                runHttpDownloadWorker(item.copy(streamUrl = debridUrl))
                return
            }

            val freeBytes = storageManager.getAvailableStagingBytes()
            if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                error("مساحة التخزين غير كافية على الجهاز.")
            }

            liveMetricsMap[id] = LiveDownloadMetrics(
                id = id,
                downloadedBytes = item.downloadedBytes,
                totalBytes = item.totalBytes,
                speedBps = 0L,
                seeds = 0,
                peers = 0,
                status = DownloadStatus.DOWNLOADING
            )
            refreshTelemetrySnapshot()

            val serverStatus = readyProvider()
            if (!serverStatus.isAvailable) {
                error("خادم TorrServer غير متصل — بدّل محرك تنزيل التورنت إلى Ghost-BT من إعدادات التنزيل.")
            }

            val stagingDir = File(storageManager.getStagingRoot(), "torrserve_dl").apply { mkdirs() }
            val stagingFile = item.stagingPath?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(stagingDir, "${id.take(16)}.part")
            dao.updateDownloadStagingInfo(id, stagingFile.absolutePath, item.fileName)

            val liveWatchState = LiveHttpWatchState(
                stagingFile = stagingFile,
                totalBytes = item.totalBytes,
                fileName = item.fileName,
                isSequential = true
            )
            activeHttpLiveStates[id] = liveWatchState

            val sources = item.sourcesJoined.lines().filter { it.isNotBlank() }
            var lastDbSaveMs = 0L

            val (completedFile, resolvedName) = downloader.downloadTorrentFileViaTorrServer(
                baseUrl = serverStatus.baseUrl,
                infoHash = hash,
                magnetUrl = item.magnetUrl,
                extraSources = sources,
                requestedFileIdx = item.fileIdx,
                displayName = item.mediaTitle,
                stagingFile = stagingFile,
                isNetworkAvailable = { networkAvailable.get() },
                onProgress = { prog ->
                    liveWatchState.totalBytes = prog.totalBytes
                    if (prog.resolvedFileName.isNotBlank()) liveWatchState.fileName = prog.resolvedFileName
                    val eta = if (prog.speedBps > 1024L && prog.totalBytes > prog.downloadedBytes) {
                        (prog.totalBytes - prog.downloadedBytes) / prog.speedBps
                    } else null
                    liveMetricsMap[id] = LiveDownloadMetrics(
                        id = id,
                        downloadedBytes = prog.downloadedBytes,
                        totalBytes = prog.totalBytes,
                        speedBps = prog.speedBps,
                        seeds = prog.seeds,
                        peers = prog.peers,
                        status = DownloadStatus.DOWNLOADING,
                        etaSeconds = eta,
                        isWaitingForNetwork = !networkAvailable.get(),
                        isBoosted = _boostedDownloadId.value == id
                    )
                    refreshTelemetrySnapshot()

                    val now = System.currentTimeMillis()
                    if (now - lastDbSaveMs >= 1_800L) {
                        lastDbSaveMs = now
                        dao.updateDownloadProgress(
                            id = id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = prog.downloadedBytes,
                            totalBytes = prog.totalBytes,
                            speedBps = prog.speedBps,
                            seeds = prog.seeds,
                            peers = prog.peers,
                            updatedAt = now
                        )
                    }
                }
            )

            if (exportingIds.add(id)) {
                try {
                    exportCompletedDownload(
                        item = item.copy(totalBytes = completedFile.length(), downloadedBytes = completedFile.length()),
                        sourceDiskFile = completedFile,
                        originalSourceFileName = resolvedName,
                        deleteSourceAfterExport = true
                    )
                } finally {
                    exportingIds.remove(id)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "TorrServer HTTP torrent download failed for $id", t)
            liveMetricsMap.remove(id)
            dao.updateDownloadStatus(id, DownloadStatus.FAILED, t.localizedMessage ?: "فشل التنزيل عبر TorrServer.")
            refreshTelemetrySnapshot()
        } finally {
            withContext(NonCancellable) {
                activeHttpJobs.remove(id)
                activeHttpLiveStates.remove(id)
                if (_boostedDownloadId.value == id) {
                    _boostedDownloadId.value = null
                    applySwarmBoostLimitsNow()
                }
                scope.launch { reconcileQueue() }
            }
        }
    }

    private suspend fun failSwarmItems(worker: SwarmWorkerState, errorMsg: String) {
        val items = worker.activeItems.values.toList()
        worker.activeItems.clear()
        for (item in items) {
            liveMetricsMap.remove(item.id)
            dao.updateDownloadStatus(item.id, DownloadStatus.FAILED, errorMsg)
            syncPackStatusIfApplicable(item, "NONE", null)
        }
        refreshTelemetrySnapshot()
    }

    private suspend fun cleanupSwarmHandle(hash: String, worker: SwarmWorkerState) {
        val handle = worker.handle
        worker.handle = null
        val remainingForHash = dao.getAllDownloadsOnce().any {
            it.infoHash.equals(hash, ignoreCase = true) &&
                (it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.PAUSED ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.EXPORTING)
        }
        // Persist .fastresume right before removing a paused/queued handle so Resume skips SHA-1 re-hash!
        if (remainingForHash && handle != null && handle.isValid) {
            runCatching {
                handle.saveResumeData()
            }
            delay(180L)
        }
        synchronized(sessionLock) {
            val sm = ghostBtSession
            if (handle != null && handle.isValid) {
                runCatching { sm?.remove(handle) }
            }
        }
        if (!remainingForHash) {
            worker.workDir?.let { dir -> runCatching { dir.deleteRecursively() } }
        }
    }

    // ==================== DIRECT HTTP / DEBRID (GHOST-DOWNLOADER-3 HTTP_PACK) ====================

    private suspend fun runHttpDownloadWorker(item: DownloadItemEntity) {
        val id = item.id
        try {
            val rawUrl = item.streamUrl
            require(rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                "رابط التنزيل المباشر غير صالح."
            }
            val url = cachedCdnUrlProvider(rawUrl) ?: rawUrl

            val prefs = preferencesManager.preferencesFlow.first()
            val netProfile = NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
            val requestedSegments = netProfile.effectiveHttpSegments(prefs.httpDownloadSegments)

            val stagingDir = File(storageManager.getStagingRoot(), "http").apply { mkdirs() }
            val stagingFile = item.stagingPath?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(stagingDir, "${id.take(16)}.part")
            val sidecarFile = File("${stagingFile.absolutePath}.ranges")

            dao.updateDownloadStagingInfo(id, stagingFile.absolutePath, item.fileName)

            val alreadyCompleteInStaging = item.totalBytes > 0L &&
                segmentedHttpDownloader.isStagingAlreadyComplete(stagingFile, sidecarFile, item.totalBytes)

            if (!alreadyCompleteInStaging) {
                val freeBytes = storageManager.getAvailableStagingBytes()
                if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                    error("مساحة التخزين غير كافية على الجهاز. يرجى تحرير بعض المساحة ثم المحاولة.")
                }

                while (!networkAvailable.get() && scope.isActive) {
                    liveMetricsMap[id] = LiveDownloadMetrics(
                        id = id,
                        downloadedBytes = item.downloadedBytes,
                        totalBytes = item.totalBytes,
                        speedBps = 0L,
                        seeds = 0,
                        peers = 0,
                        status = DownloadStatus.DOWNLOADING,
                        isWaitingForNetwork = true
                    )
                    refreshTelemetrySnapshot()
                    delay(1_500L)
                }

                // Single-RTT Range probe (`GET Range: bytes=0-0`) returns BOTH `206` Range support,
                // exact `totalBytes` from `Content-Range`, AND the final post-302 edge CDN URL so
                // all 16 parallel workers skip redirect chains!
                var effectiveUrl = url
                var totalBytes = item.totalBytes.coerceAtLeast(0L)
                var supportsRange = false
                runCatching {
                    val probeReq = Request.Builder()
                        .url(effectiveUrl)
                        .get()
                        .header("User-Agent", DOWNLOAD_UA)
                        .header("Range", "bytes=0-0")
                        .build()
                    okHttpClient.newCall(probeReq).execute().use { resp ->
                        val resolvedFinal = resp.request.url.toString()
                        if (resp.isSuccessful && resolvedFinal.startsWith("http", ignoreCase = true)) {
                            effectiveUrl = resolvedFinal
                        }
                        if (resp.code == 206) {
                            supportsRange = true
                            val parsedTotal = resp.header("Content-Range").orEmpty()
                                .substringAfter('/', "").toLongOrNull()
                            if (parsedTotal != null && parsedTotal > 0L) totalBytes = parsedTotal
                        } else if (resp.isSuccessful) {
                            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                            if (len > 0L) totalBytes = len
                            supportsRange = resp.header("Accept-Ranges").orEmpty().contains("bytes", ignoreCase = true)
                        }
                    }
                }
                if (totalBytes <= 0L) {
                    runCatching {
                        val headReq = Request.Builder()
                            .url(effectiveUrl)
                            .head()
                            .header("User-Agent", DOWNLOAD_UA)
                            .build()
                        okHttpClient.newCall(headReq).execute().use { resp ->
                            val resolvedFinal = resp.request.url.toString()
                            if (resp.isSuccessful && resolvedFinal.startsWith("http", ignoreCase = true)) {
                                effectiveUrl = resolvedFinal
                            }
                            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                            if (len > 0L) totalBytes = len
                            if (!supportsRange) {
                                supportsRange = resp.header("Accept-Ranges").orEmpty().contains("bytes", ignoreCase = true)
                            }
                        }
                    }
                }

                if (totalBytes > 0L && freeBytes < (totalBytes - stagingFile.length()).coerceAtLeast(0L) + 64L * 1024L * 1024L) {
                    error("مساحة التخزين غير كافية لحجم هذا الملف (${totalBytes / (1024 * 1024)} MB).")
                }

                val liveHttpState = LiveHttpWatchState(
                    stagingFile = stagingFile,
                    totalBytes = totalBytes,
                    fileName = item.fileName,
                    isSequential = !(supportsRange && totalBytes >= 2L * 1024L * 1024L)
                )
                activeHttpLiveStates[id] = liveHttpState

                var lastDbSaveMs = 0L
                val onProgressUpdate: suspend (SegmentProgressSnapshot) -> Unit = { snap ->
                    if (snap.totalBytes > 0L) liveHttpState.totalBytes = snap.totalBytes
                    val eta = if (snap.speedBps > 1024L && snap.totalBytes > snap.downloadedBytes) {
                        (snap.totalBytes - snap.downloadedBytes) / snap.speedBps
                    } else null

                    liveMetricsMap[id] = LiveDownloadMetrics(
                        id = id,
                        downloadedBytes = snap.downloadedBytes,
                        totalBytes = snap.totalBytes,
                        speedBps = snap.speedBps,
                        seeds = 0,
                        peers = snap.activeWorkers,
                        status = DownloadStatus.DOWNLOADING,
                        isSharedSwarm = false,
                        etaSeconds = eta,
                        activeSegments = snap.activeWorkers,
                        totalSegments = snap.totalSegments,
                        segmentProgress = snap.segmentFractions,
                        isWaitingForNetwork = snap.isWaitingForNetwork,
                        isBoosted = _boostedDownloadId.value == id
                    )
                    refreshTelemetrySnapshot()

                    val now = System.currentTimeMillis()
                    if (now - lastDbSaveMs >= 1_800L) {
                        lastDbSaveMs = now
                        dao.updateDownloadProgress(
                            id = id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = snap.downloadedBytes,
                            totalBytes = snap.totalBytes,
                            speedBps = snap.speedBps,
                            seeds = 0,
                            peers = snap.activeWorkers,
                            updatedAt = now
                        )
                    }
                }

                if (supportsRange && totalBytes >= 2L * 1024L * 1024L) {
                    segmentedHttpDownloader.downloadMultiSegment(
                        url = effectiveUrl,
                        stagingFile = stagingFile,
                        sidecarFile = sidecarFile,
                        totalBytes = totalBytes,
                        requestedSegments = requestedSegments,
                        isNetworkAvailable = { networkAvailable.get() },
                        isYieldingToBoost = {
                            val b = _boostedDownloadId.value
                            b != null && b != id
                        },
                        prioritizeHeadForWatch = { watchingDownloadIds.contains(id) },
                        onWrittenRangesProviderReady = { prov ->
                            liveHttpState.writtenRangesProvider = prov
                        },
                        onRefreshUrl = {
                            val h = item.infoHash?.takeIf { it.isNotBlank() }
                            val debridRefreshed = if (h != null) resolveDirectHttpProvider(h, item.fileIdx) else null
                            if (!debridRefreshed.isNullOrBlank()) {
                                debridRefreshed
                            } else if (effectiveUrl != rawUrl) {
                                // Re-resolve original redirect URL if a short-lived edge CDN token expired!
                                runCatching {
                                    val reReq = Request.Builder()
                                        .url(rawUrl)
                                        .get()
                                        .header("User-Agent", DOWNLOAD_UA)
                                        .header("Range", "bytes=0-0")
                                        .build()
                                    okHttpClient.newCall(reReq).execute().use { resp ->
                                        if (resp.isSuccessful) resp.request.url.toString() else rawUrl
                                    }
                                }.getOrDefault(rawUrl)
                            } else {
                                null
                            }
                        },
                        onProgress = onProgressUpdate
                    )
                } else {
                    segmentedHttpDownloader.downloadSingleStreamResilient(
                        url = effectiveUrl,
                        stagingFile = stagingFile,
                        initialTotalBytes = totalBytes,
                        supportsRange = supportsRange,
                        isNetworkAvailable = { networkAvailable.get() },
                        onProgress = onProgressUpdate
                    )
                }
            }

            if (exportingIds.add(id)) {
                try {
                    if (_boostedDownloadId.value == id) {
                        _boostedDownloadId.value = null
                        applySwarmBoostLimitsNow()
                    }
                    val exportedOk = exportCompletedDownload(
                        item = item.copy(totalBytes = stagingFile.length(), downloadedBytes = stagingFile.length()),
                        sourceDiskFile = stagingFile,
                        originalSourceFileName = item.fileName,
                        deleteSourceAfterExport = true
                    )
                    if (exportedOk) runCatching { sidecarFile.delete() }
                } finally {
                    exportingIds.remove(id)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "HTTP download failed for $id", t)
            liveMetricsMap.remove(id)
            dao.updateDownloadStatus(id, DownloadStatus.FAILED, t.localizedMessage ?: "فشل التنزيل المباشر.")
            refreshTelemetrySnapshot()
        } finally {
            withContext(NonCancellable) {
                activeHttpJobs.remove(id)
                activeHttpLiveStates.remove(id)
                if (_boostedDownloadId.value == id) {
                    _boostedDownloadId.value = null
                    applySwarmBoostLimitsNow()
                }
                scope.launch { reconcileQueue() }
            }
        }
    }

    // ==================== ZERO-PHONE-STORAGE DIRECT-TO-ROUTER-HDD WORKER ====================

    private suspend fun runRouterHddDownloadWorker(item: DownloadItemEntity) {
        val id = item.id
        try {
            val rClient = routerStorageClient
                ?: error("عميل قرص الراوتر غير مهيأ.")
            val rEngine = routerDirectDownloadEngine
                ?: error("محرك التنزيل المباشر للقرص غير متاح.")
            val config = routerConfigProvider?.invoke()
                ?: error("إعدادات قرص الراوتر غير متوفرة.")

            require(config.isConfigured && config.enabled) {
                "يرجى تفعيل اتصال قرص الراوتر (SMB أو FTP) من شاشة «قرص الراوتر HDD» أولاً."
            }

            val prefs = preferencesManager.preferencesFlow.first()
            val baseDownloadFolder = config.sanitizedDownloadFolderPath.ifBlank { config.sanitizedBasePath }
            if (config.protocol == com.streamer.android.data.nas.RouterProtocol.SMB &&
                config.sanitizedShareName.isBlank() &&
                baseDownloadFolder.isBlank()
            ) {
                error("يرجى الدخول إلى مجلد المشاركة على القرص وتعيينه كمجلد للتنزيل قبل البدء.")
            }

            // Check if this is HTTP/Debrid or Torrent (try Debrid direct HTTP resolution if infoHash exists)
            val hash = item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            val directHttpUrl: String? = when {
                item.streamUrl.startsWith("http://", ignoreCase = true) ||
                    item.streamUrl.startsWith("https://", ignoreCase = true) -> {
                    cachedCdnUrlProvider(item.streamUrl) ?: item.streamUrl
                }
                hash != null -> {
                    runCatching { resolveDirectHttpProvider(hash, item.fileIdx) }.getOrNull()
                        ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                }
                else -> null
            }

            var lastDbSaveMs = 0L
            val onProgressUpdate: suspend (RouterTransferProgress) -> Unit = { snap ->
                val eta = if (snap.speedBps > 1024L && snap.totalBytes > snap.downloadedBytes) {
                    (snap.totalBytes - snap.downloadedBytes) / snap.speedBps
                } else null

                liveMetricsMap[id] = LiveDownloadMetrics(
                    id = id,
                    downloadedBytes = snap.downloadedBytes,
                    totalBytes = snap.totalBytes,
                    speedBps = snap.speedBps,
                    seeds = snap.seeds,
                    peers = snap.peers,
                    status = DownloadStatus.DOWNLOADING,
                    isSharedSwarm = false,
                    etaSeconds = eta,
                    activeSegments = snap.activeConnections,
                    totalSegments = snap.activeConnections,
                    isWaitingForNetwork = snap.isWaitingForNetwork,
                    isBoosted = _boostedDownloadId.value == id
                )
                refreshTelemetrySnapshot()

                val now = System.currentTimeMillis()
                if (now - lastDbSaveMs >= 1_800L) {
                    lastDbSaveMs = now
                    dao.updateDownloadProgress(
                        id = id,
                        status = DownloadStatus.DOWNLOADING,
                        downloadedBytes = snap.downloadedBytes,
                        totalBytes = snap.totalBytes,
                        speedBps = snap.speedBps,
                        seeds = snap.seeds,
                        peers = snap.peers,
                        updatedAt = now
                    )
                }
            }

            var resolvedShareName = item.remoteShareName.orEmpty().ifBlank { config.sanitizedShareName }
            var resolvedRelativeDir = item.relativeFolder

            val transferResult = if (!directHttpUrl.isNullOrBlank()) {
                // HTTP / Debrid -> Direct RAM-to-HDD transfer (SMB multi-connection or FTP ordered prefetch)
                val finalRelPath = item.remoteRelativePath?.takeIf { it.isNotBlank() } ?: run {
                    val organized = RouterDownloadPathBuilder.buildAutoOrganizedPath(
                        baseDownloadFolder = baseDownloadFolder,
                        mediaType = item.mediaType,
                        mediaTitle = item.mediaTitle,
                        season = item.season,
                        episode = item.episode,
                        qualityBadge = item.qualityBadge,
                        originalFileNameOrUrl = item.fileName.ifBlank { directHttpUrl }
                    )
                    resolvedRelativeDir = organized.relativeDir
                    organized.fullRelativePath
                }
                if (resolvedRelativeDir.isBlank()) {
                    resolvedRelativeDir = RouterPathUtils.parentPath(finalRelPath)
                }

                val target = rClient.createWriteTarget(
                    config = config,
                    finalRelativePath = finalRelPath,
                    shareNameOverride = resolvedShareName
                )
                resolvedShareName = target.shareName
                dao.updateDownloadRemoteTargetInfo(
                    id = id,
                    fileName = finalRelPath.substringAfterLast('/'),
                    relativeFolder = resolvedRelativeDir,
                    remoteRelativePath = target.finalRelativePath,
                    remoteShareName = target.shareName.ifBlank { null },
                    remoteProtocol = config.protocol.key
                )

                val latestRow = dao.getDownloadById(id)
                val connections = prefs.httpDownloadSegments.coerceIn(2, 6)
                rEngine.downloadHttpDirectToRouter(
                    initialUrl = directHttpUrl,
                    target = target,
                    existingRangesJson = latestRow?.remoteRangesJson,
                    desiredConnections = connections,
                    isNetworkAvailable = { networkAvailable.get() },
                    onRefreshUrl = {
                        if (hash != null) {
                            resolveDirectHttpProvider(hash, item.fileIdx)
                        } else if (item.streamUrl.startsWith("http", ignoreCase = true) && directHttpUrl != item.streamUrl) {
                            item.streamUrl
                        } else {
                            null
                        }
                    },
                    onRangesUpdated = { rangesJson, doneBytes, totalBytes ->
                        dao.updateDownloadRemoteRanges(
                            id = id,
                            remoteRangesJson = rangesJson,
                            downloadedBytes = doneBytes,
                            totalBytes = totalBytes
                        )
                    },
                    onProgress = onProgressUpdate
                )
            } else {
                // Torrent (Movie / Episode / Season Pack) -> Router HDD via the user's chosen Download Engine
                // (100% independent of streaming engine: supports BOTH Ghost libtorrent AND Webtor HTTP!)
                val cleanHash = hash ?: error("رابط التورنت غير صالح للتنزيل المباشر.")
                val sources = item.sourcesJoined.lines().map { it.trim() }.filter { it.isNotBlank() }
                val torrentDlMode = TorrentDownloadEngineMode.fromKey(prefs.torrentDownloadEngine)

                val targetFactory: suspend (String, Long) -> RouterRemoteWriteTarget = { resolvedTorrentFileName, _ ->
                    val finalRelPath = item.remoteRelativePath?.takeIf { it.isNotBlank() } ?: run {
                        val organized = RouterDownloadPathBuilder.buildAutoOrganizedPath(
                            baseDownloadFolder = baseDownloadFolder,
                            mediaType = item.mediaType,
                            mediaTitle = item.mediaTitle,
                            season = item.season,
                            episode = item.episode,
                            qualityBadge = item.qualityBadge,
                            originalFileNameOrUrl = resolvedTorrentFileName
                        )
                        resolvedRelativeDir = organized.relativeDir
                        organized.fullRelativePath
                    }
                    if (resolvedRelativeDir.isBlank()) {
                        resolvedRelativeDir = RouterPathUtils.parentPath(finalRelPath)
                    }
                    val target = rClient.createWriteTarget(
                        config = config,
                        finalRelativePath = finalRelPath,
                        shareNameOverride = resolvedShareName
                    )
                    resolvedShareName = target.shareName
                    dao.updateDownloadRemoteTargetInfo(
                        id = id,
                        fileName = finalRelPath.substringAfterLast('/'),
                        relativeFolder = resolvedRelativeDir,
                        remoteRelativePath = target.finalRelativePath,
                        remoteShareName = target.shareName.ifBlank { null },
                        remoteProtocol = config.protocol.key
                    )
                    target
                }

                if (torrentDlMode == TorrentDownloadEngineMode.GHOST_LIBTORRENT) {
                    val netProfile = NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
                    downloadTorrentDirectToRouterViaGhost(
                        item = item,
                        cleanHash = cleanHash,
                        extraSources = sources,
                        netProfile = netProfile,
                        targetFactory = targetFactory,
                        onProgress = onProgressUpdate
                    )
                } else {
                    val ensureReady = ensureTorrServerReadyProvider
                        ?: error("محرك Webtor-Core المدمج غير متاح حالياً.")
                    val status = ensureReady()
                    if (!status.isAvailable || status.baseUrl.isBlank()) {
                        error("تعذر تشغيل محرك Webtor-Core المدمج للبث المباشر إلى القرص — يمكنك التبديل إلى Ghost libtorrent من إعدادات التنزيل.")
                    }

                    rEngine.downloadTorrentDirectToRouter(
                        torrServerBaseUrl = status.baseUrl,
                        infoHash = cleanHash,
                        magnetUrl = item.magnetUrl ?: item.streamUrl,
                        extraSources = sources,
                        requestedFileIdx = item.fileIdx,
                        displayName = item.mediaTitle,
                        isNetworkAvailable = { networkAvailable.get() },
                        targetFactory = targetFactory,
                        onProgress = onProgressUpdate
                    )
                }
            }

            // Completed atomically on Router HDD!
            val finalSavedUri = "router://${config.protocol.key.lowercase(Locale.US)}/${transferResult.finalRelativePath}"
            dao.markRouterDownloadCompleted(
                id = id,
                totalBytes = transferResult.totalBytes,
                fileName = transferResult.resolvedFileName,
                relativeFolder = RouterPathUtils.parentPath(transferResult.finalRelativePath),
                savedUri = finalSavedUri,
                remoteRelativePath = transferResult.finalRelativePath,
                remoteShareName = resolvedShareName.ifBlank { null },
                remoteProtocol = config.protocol.key
            )
            syncPackStatusIfApplicable(item, DownloadStatus.COMPLETED, finalSavedUri)
            liveMetricsMap.remove(id)

            // Auto-download preferred Arabic/matching `.srt` sidecar subtitles directly to the Router HDD!
            runCatching {
                autoUploadBestSubtitlesToRouter(
                    item = item.copy(
                        fileName = transferResult.resolvedFileName,
                        remoteRelativePath = transferResult.finalRelativePath,
                        remoteShareName = resolvedShareName.ifBlank { null }
                    ),
                    config = config,
                    routerClient = rClient,
                    preferredLang = prefs.preferredSubtitleLang,
                    maxSubtitleCount = prefs.downloadSubtitleMaxCount.takeIf { it > 0 }?.coerceAtMost(5) ?: 3
                )
            }

            val epLabel = if (item.season != null && item.episode != null) {
                String.format(Locale.US, "S%02dE%02d", item.season, item.episode)
            } else {
                item.qualityBadge
            }
            _completionEvents.tryEmit(
                DownloadCompletionEvent(
                    downloadId = id,
                    title = item.mediaTitle,
                    subtitle = epLabel,
                    savedFolder = "قرص الراوتر HDD (${config.protocol.displayName})"
                )
            )
            refreshTelemetrySnapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Router HDD direct download failed for $id", t)
            liveMetricsMap.remove(id)
            dao.updateDownloadStatus(
                id,
                DownloadStatus.FAILED,
                RouterStorageClient.formatFriendlyError(t)
            )
            refreshTelemetrySnapshot()
        } finally {
            withContext(NonCancellable) {
                activeHttpJobs.remove(id)
                if (_boostedDownloadId.value == id) {
                    _boostedDownloadId.value = null
                    applySwarmBoostLimitsNow()
                }
                scope.launch { reconcileQueue() }
            }
        }
    }

    /**
     * Streams a torrent file directly from Ghost (`libtorrent4j`) into the user's Router HDD (SMB 2/3 or FTP/FTPS).
     * Uses a bounded sequential sliding priority window (~24 MB ahead of the write cursor) so pieces arrive
     * in strict order, flushes each verified piece straight into the Router HDD `.streamerpart` file (supporting
     * byte-exact resume), commits an atomic rename on completion, and removes the temporary staging folder.
     */
    private suspend fun downloadTorrentDirectToRouterViaGhost(
        item: DownloadItemEntity,
        cleanHash: String,
        extraSources: List<String>,
        netProfile: AdaptiveNetworkProfile,
        targetFactory: suspend (resolvedFileName: String, totalBytes: Long) -> RouterRemoteWriteTarget,
        onProgress: suspend (RouterTransferProgress) -> Unit
    ): RouterTransferResult = withContext(Dispatchers.IO) {
        val workDir = File(
            storageManager.getStagingRoot(),
            "ghost_router_${cleanHash.take(16)}_${item.id.take(8)}"
        ).apply { mkdirs() }

        val (fastTorrentInfo, sm) = coroutineScope {
            val fastMetaDeferred = async {
                val sharedBytes = TorrentFileCacheStore.getCachedBytes(cleanHash)
                val sharedTi = sharedBytes?.let { bytes ->
                    runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid }
                }
                if (sharedTi != null) {
                    sharedTi
                } else {
                    val raw = TorrentMetadataFastFetcher.fetchTorrentFileBytes(cleanHash, timeoutMs = 1_800L)
                    raw?.let { bytes -> runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid } }
                }
            }
            val sessionDeferred = async { ensureGhostBtSessionStarted(netProfile) }
            val session = sessionDeferred.await()
            val tiFast = withTimeoutOrNull(1_400L) { fastMetaDeferred.await() }
            tiFast to session
        }

        val cachedTrackers = TorrentFileCacheStore.getCachedSummary(cleanHash)?.trackerUrls.orEmpty()
        val enrichedSources = (extraSources + cachedTrackers.map { "tracker:$it" }).distinct()
        val magnet = VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = cleanHash,
            existingMagnet = item.magnetUrl ?: item.streamUrl,
            displayName = item.mediaTitle,
            extraSources = enrichedSources
        )

        val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
        var createdOwnHandle = false
        var handle = synchronized(sessionLock) {
            sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
        }
        if (handle == null) {
            synchronized(sessionLock) {
                if (fastTorrentInfo != null) {
                    sm.download(fastTorrentInfo, workDir)
                } else {
                    sm.download(magnet, workDir, torrent_flags_t())
                }
            }
            createdOwnHandle = true
            repeat(60) {
                handle = sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
                if (handle != null) return@repeat
                delay(40L)
            }
        }
        val validHandle = handle ?: error("تعذر بدء جلسة Ghost libtorrent للتنزيل إلى القرص.")

        var raf: RandomAccessFile? = null
        var remoteOut: java.io.OutputStream? = null
        try {
            runCatching {
                validHandle.setDownloadLimit(0)
                validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                validHandle.unsetFlags(TorrentFlags.PAUSED)
                validHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                validHandle.resume()
            }
            getAllTrackers(enrichedSources).forEach { tr ->
                runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
            }
            runCatching {
                validHandle.forceReannounce()
                validHandle.forceDHTAnnounce()
            }

            // Wait for torrent metadata (instant when .torrent cache hit)
            val metaDeadline = System.currentTimeMillis() + 45_000L
            var resolvedTi: TorrentInfo? = fastTorrentInfo
            var lastMetaAnnounceMs = System.currentTimeMillis()
            while (resolvedTi == null && currentCoroutineContext().isActive && System.currentTimeMillis() < metaDeadline && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                if (st != null && st.hasMetadata()) {
                    resolvedTi = runCatching { validHandle.torrentFile() }.getOrNull()?.takeIf { it.isValid }
                    if (resolvedTi != null) break
                }
                val now = System.currentTimeMillis()
                if (now - lastMetaAnnounceMs >= 6_000L) {
                    lastMetaAnnounceMs = now
                    runCatching {
                        validHandle.forceReannounce()
                        validHandle.forceDHTAnnounce()
                    }
                }
                onProgress(
                    RouterTransferProgress(
                        downloadedBytes = item.downloadedBytes,
                        totalBytes = item.totalBytes,
                        speedBps = 0L,
                        seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0,
                        peers = st?.numPeers()?.coerceAtLeast(0) ?: 0,
                        activeConnections = 1,
                        isWaitingForNetwork = !networkAvailable.get()
                    )
                )
                delay(120L)
            }
            val ti = resolvedTi?.takeIf { it.isValid }
                ?: error("تعذر جلب بيانات التورنت عبر Ghost libtorrent (لا توجد مصادر متصلة حالياً).")

            scope.launch {
                if (!TorrentFileCacheStore.hasCachedTorrent(cleanHash)) {
                    TorrentFileCacheStore.saveFromLibtorrentInfo(
                        infoHash = cleanHash,
                        torrentInfo = ti,
                        extraTrackers = getAllTrackers(enrichedSources),
                        sourceTier = TorrentFetchTier.PEER_UT_METADATA
                    )
                }
                synchronized(sessionLock) { ghostBtSession?.let { saveDhtStateLocked(it) } }
            }

            val numPieces = ti.numPieces().coerceAtLeast(1)
            val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
            val fileMetas = extractFileMetas(ti, pieceLen, numPieces)
            if (fileMetas.isEmpty()) error("ملف التورنت لا يحتوي على ملفات فيديو صالحة.")

            val targetIdx = pickTargetVideoFileIndex(fileMetas, item.fileIdx)
            val targetMeta = fileMetas[targetIdx]
            val fileSize = targetMeta.fileSize.coerceAtLeast(1L)
            val fileOffset = ti.files().fileOffset(targetMeta.fileIdx).coerceAtLeast(0L)
            val totalTorrentSize = ti.totalSize().coerceAtLeast(fileOffset + fileSize)

            val target = targetFactory(targetMeta.fileName, fileSize)
            target.ensureParentDirs()

            var flushedBytes = target.getExistingPartSize().coerceIn(0L, fileSize)
            if (flushedBytes >= fileSize) {
                target.commitAtomicRename()
                return@withContext RouterTransferResult(
                    totalBytes = fileSize,
                    finalRelativePath = target.finalRelativePath,
                    resolvedFileName = target.finalRelativePath.substringAfterLast('/')
                )
            }

            remoteOut = try {
                target.openSequentialWriter(flushedBytes)
            } catch (_: FtpResumeMismatchException) {
                flushedBytes = 0L
                target.openSequentialWriter(0L)
            }

            // Isolate target file if this handle belongs solely to this Router HDD download
            val isSharedWithPhoneSwarm = activeSwarmWorkers.containsKey(cleanHash)
            if (!isSharedWithPhoneSwarm) {
                for (i in 0 until ti.numFiles()) {
                    runCatching {
                        validHandle.filePriority(
                            i,
                            if (i == targetMeta.fileIdx) Priority.DEFAULT else Priority.IGNORE
                        )
                    }
                }
            } else {
                runCatching { validHandle.filePriority(targetMeta.fileIdx, Priority.DEFAULT) }
            }

            val effectiveSaveDir = runCatching { File(validHandle.savePath()) }
                .getOrNull()?.takeIf { it.path.isNotBlank() } ?: workDir
            val sourceDiskFile = File(effectiveSaveDir, targetMeta.relPath)

            // Bounded sliding priority window (~24 MB ahead) keeps phone staging tiny while maintaining top speed
            val windowPieces = ((24L * 1024L * 1024L) / pieceLen).toInt().coerceIn(6, 64)
            var lastWindowPiece = -1
            var initialTailMuted = false

            fun applySlidingWindow(curPiece: Int) {
                if (curPiece == lastWindowPiece) return
                lastWindowPiece = curPiece
                val winEnd = (curPiece + windowPieces).coerceAtMost(targetMeta.lastPiece)
                if (!isSharedWithPhoneSwarm) {
                    val muteStart = if (curPiece > targetMeta.firstPiece) {
                        (curPiece - 8).coerceAtLeast(targetMeta.firstPiece)
                    } else {
                        targetMeta.firstPiece
                    }
                    for (p in muteStart until curPiece) {
                        runCatching { validHandle.piecePriority(p, Priority.IGNORE) }
                    }
                    if (!initialTailMuted) {
                        initialTailMuted = true
                        for (p in targetMeta.firstPiece until curPiece) {
                            runCatching { validHandle.piecePriority(p, Priority.IGNORE) }
                        }
                        for (p in (winEnd + 1)..targetMeta.lastPiece) {
                            runCatching { validHandle.piecePriority(p, Priority.IGNORE) }
                        }
                    }
                }
                for (p in curPiece..winEnd) {
                    val prio = when {
                        p <= curPiece + 2 -> Priority.TOP_PRIORITY
                        p <= curPiece + 7 -> Priority.SIX
                        else -> Priority.DEFAULT
                    }
                    runCatching { validHandle.piecePriority(p, prio) }
                }
                // Deadlines on the very next pieces force peers to prioritize strict sequential delivery
                runCatching { validHandle.setPieceDeadline(curPiece, 100) }
                if (curPiece + 1 <= targetMeta.lastPiece) {
                    runCatching { validHandle.setPieceDeadline(curPiece + 1, 250) }
                }
                if (curPiece + 2 <= targetMeta.lastPiece) {
                    runCatching { validHandle.setPieceDeadline(curPiece + 2, 500) }
                }
            }

            val copyBuffer = ByteArray(256 * 1024)
            var lastProgressMs = 0L
            var lastDhtReannounceMs = System.currentTimeMillis()
            var lastTrackerReannounceMs = System.currentTimeMillis()
            var stalledTicks = 0
            var speedWindowStartMs = System.currentTimeMillis()
            var speedWindowBytes = 0L
            var lastWriteSpeedBps = 0L

            while (flushedBytes < fileSize && currentCoroutineContext().isActive) {
                if (!validHandle.isValid) {
                    error("توقفت جلسة Ghost libtorrent بشكل غير متوقع.")
                }

                val curPiece = ((fileOffset + flushedBytes) / pieceLen).toInt()
                    .coerceIn(targetMeta.firstPiece, targetMeta.lastPiece)
                applySlidingWindow(curPiece)

                val haveCur = runCatching { validHandle.havePiece(curPiece) }.getOrDefault(false)
                if (haveCur) {
                    stalledTicks = 0
                    val pieceGlobalStart = curPiece.toLong() * pieceLen
                    val pieceGlobalEnd = minOf(totalTorrentSize, pieceGlobalStart + pieceLen)
                    val chunkStart = maxOf(flushedBytes, pieceGlobalStart - fileOffset)
                    val chunkEnd = minOf(fileSize, pieceGlobalEnd - fileOffset)
                    val bytesToCopy = (chunkEnd - chunkStart).coerceAtLeast(0L)

                    if (bytesToCopy > 0L) {
                        // Ensure libtorrent has flushed the completed piece to disk before reading
                        var diskWait = 0
                        while ((!sourceDiskFile.exists() || sourceDiskFile.length() < chunkEnd) &&
                            diskWait < 30 && currentCoroutineContext().isActive
                        ) {
                            if (diskWait == 0 || diskWait == 6 || diskWait == 14) {
                                runCatching { validHandle.flushCache() }
                            }
                            delay(50L)
                            diskWait++
                        }
                        if (!sourceDiskFile.exists() || sourceDiskFile.length() < chunkEnd) {
                            runCatching { validHandle.flushCache() }
                            delay(100L)
                        }
                        if (raf == null) {
                            raf = RandomAccessFile(sourceDiskFile, "r")
                        }
                        val reader = raf!!
                        reader.seek(chunkStart)
                        var remaining = bytesToCopy
                        val out = remoteOut!!
                        while (remaining > 0L && currentCoroutineContext().isActive) {
                            val toRead = minOf(copyBuffer.size.toLong(), remaining).toInt()
                            val n = reader.read(copyBuffer, 0, toRead)
                            if (n <= 0) {
                                runCatching { validHandle.flushCache() }
                                delay(40L)
                                val retry = reader.read(copyBuffer, 0, toRead)
                                if (retry <= 0) {
                                    error("تعذر قراءة القطعة $curPiece من التخزين المؤقت لنقلها إلى القرص.")
                                }
                                out.write(copyBuffer, 0, retry)
                                remaining -= retry
                                flushedBytes += retry
                                speedWindowBytes += retry
                            } else {
                                out.write(copyBuffer, 0, n)
                                remaining -= n
                                flushedBytes += n
                                speedWindowBytes += n
                            }
                        }
                    } else {
                        // Guard against zero-length advance
                        flushedBytes = maxOf(flushedBytes, chunkEnd)
                    }

                    val now = System.currentTimeMillis()
                    val elapsed = now - speedWindowStartMs
                    if (elapsed >= 800L) {
                        lastWriteSpeedBps = (speedWindowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                        speedWindowStartMs = now
                        speedWindowBytes = 0L
                    }
                    if (now - lastProgressMs >= 450L || flushedBytes >= fileSize) {
                        lastProgressMs = now
                        val st = runCatching { validHandle.status() }.getOrNull()
                        val swarmSpeed = st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L
                        val effectiveSpeed = maxOf(swarmSpeed, lastWriteSpeedBps)
                        onProgress(
                            RouterTransferProgress(
                                downloadedBytes = flushedBytes.coerceAtMost(fileSize),
                                totalBytes = fileSize,
                                speedBps = if (networkAvailable.get()) effectiveSpeed else 0L,
                                seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0,
                                peers = st?.numPeers()?.coerceAtLeast(0) ?: 0,
                                activeConnections = 1,
                                isWaitingForNetwork = !networkAvailable.get()
                            )
                        )
                    }
                } else {
                    val now = System.currentTimeMillis()
                    val isOnline = networkAvailable.get()
                    val st = runCatching { validHandle.status() }.getOrNull()
                    val swarmSpeed = if (isOnline) st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L else 0L

                    if (isOnline && swarmSpeed < 16_384L) {
                        stalledTicks++
                        if (stalledTicks >= 16) {
                            if (now - lastDhtReannounceMs >= 20_000L) {
                                lastDhtReannounceMs = now
                                runCatching {
                                    validHandle.resume()
                                    validHandle.forceDHTAnnounce()
                                }
                            }
                            if (now - lastTrackerReannounceMs >= 45_000L) {
                                lastTrackerReannounceMs = now
                                runCatching { validHandle.forceReannounce() }
                            }
                            stalledTicks = 0
                        }
                    } else {
                        stalledTicks = 0
                    }

                    if (now - lastProgressMs >= 500L) {
                        lastProgressMs = now
                        onProgress(
                            RouterTransferProgress(
                                downloadedBytes = flushedBytes,
                                totalBytes = fileSize,
                                speedBps = swarmSpeed,
                                seeds = if (isOnline) st?.numSeeds()?.coerceAtLeast(0) ?: 0 else 0,
                                peers = if (isOnline) st?.numPeers()?.coerceAtLeast(0) ?: 0 else 0,
                                activeConnections = 1,
                                isWaitingForNetwork = !isOnline
                            )
                        )
                    }
                    delay(120L)
                }
            }

            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Ghost Router HDD transfer cancelled")
            }

            remoteOut?.flush()
            remoteOut?.close()
            remoteOut = null
            target.commitAtomicRename()

            RouterTransferResult(
                totalBytes = fileSize,
                finalRelativePath = target.finalRelativePath,
                resolvedFileName = target.finalRelativePath.substringAfterLast('/')
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { raf?.close() }
                runCatching { remoteOut?.close() }
                if (createdOwnHandle && !activeSwarmWorkers.containsKey(cleanHash)) {
                    synchronized(sessionLock) {
                        if (validHandle.isValid) {
                            runCatching { ghostBtSession?.remove(validHandle) }
                        }
                    }
                }
                runCatching { workDir.deleteRecursively() }
            }
        }
    }

    private suspend fun autoUploadBestSubtitlesToRouter(
        item: DownloadItemEntity,
        config: RouterStorageConfig,
        routerClient: RouterStorageClient,
        preferredLang: String,
        maxSubtitleCount: Int
    ) {
        val videoRemotePath = item.remoteRelativePath?.takeIf { it.isNotBlank() } ?: return
        val (resolvedSeason, resolvedEpisode) = resolveItemSeasonEpisode(item)
        val isEpisodic = item.mediaType.equals("series", ignoreCase = true) ||
            item.mediaType.equals("anime", ignoreCase = true)
        if (isEpisodic && resolvedEpisode == null) return

        val lookupId = if (resolvedEpisode != null) {
            com.streamer.android.data.torrent.EpisodeFilenameParser.buildCanonicalEpisodeId(
                mediaId = item.mediaId.ifBlank { item.episodeId },
                mediaType = item.mediaType,
                season = resolvedSeason,
                episode = resolvedEpisode
            )
        } else {
            item.episodeId.ifBlank { item.mediaId }
        }
        if (lookupId.isBlank()) return

        val tracks = runCatching { fetchSubtitlesProvider(item.mediaType, lookupId) }.getOrNull().orEmpty()
        if (tracks.isEmpty()) return

        val normPref = com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(preferredLang)
        val candidates = when (normPref) {
            "ara" -> tracks.filter {
                it.isArabic || com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == "ara"
            }
            else -> tracks.filter {
                com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == normPref
            }
        }.filter { track ->
            if (resolvedEpisode == null) true
            else {
                com.streamer.android.data.torrent.EpisodeFilenameParser.evaluateEpisodeMatch(
                    text = track.providerName,
                    targetSeason = resolvedSeason,
                    targetEpisode = resolvedEpisode
                ) != com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH
            }
        }.distinctBy { it.url.trim() }.take(maxSubtitleCount * 2)

        var uploaded = 0
        val seenHashes = mutableSetOf<String>()
        for (track in candidates) {
            if (uploaded >= maxSubtitleCount) break
            val bytes = subtitleParser.fetchSubtitleAsCleanUtf8Srt(
                url = track.url,
                extraHeaders = track.extraHeaders,
                targetSeason = resolvedSeason,
                targetEpisode = resolvedEpisode,
                videoFileName = item.fileName
            ).getOrNull()?.takeIf { it.isNotEmpty() } ?: continue

            val hashSig = computeQuickSha256(bytes)
            if (!seenHashes.add(hashSig)) continue

            val shortLang = if (normPref == "ara") "ar" else normPref.take(2)
            val remoteSubPath = RouterDownloadPathBuilder.buildSidecarSubtitlePath(
                videoFullRelativePath = videoRemotePath,
                langCode = shortLang,
                variantIndex = uploaded
            )
            val writeRes = routerClient.writeSmallRemoteFile(
                config = config,
                relativePath = remoteSubPath,
                bytes = bytes,
                shareNameOverride = item.remoteShareName.orEmpty()
            )
            if (writeRes.isSuccess) {
                dao.upsertDownloadedSubtitle(
                    DownloadedSubtitleEntity(
                        id = UUID.randomUUID().toString(),
                        downloadId = item.id,
                        languageCode = track.languageCode,
                        languageName = track.languageName,
                        providerName = track.providerName,
                        fileName = remoteSubPath.substringAfterLast('/'),
                        savedUri = "router://${config.protocol.key.lowercase(Locale.US)}/$remoteSubPath",
                        isDefault = uploaded == 0
                    )
                )
                uploaded++
            }
        }
    }

    private suspend fun exportCompletedDownload(
        item: DownloadItemEntity,
        sourceDiskFile: File,
        originalSourceFileName: String?,
        deleteSourceAfterExport: Boolean
    ): Boolean {
        val prefs = preferencesManager.preferencesFlow.first()
        val relFolder = item.relativeFolder.ifBlank {
            storageManager.buildRelativeFolder(item.mediaType, item.mediaTitle, item.season)
        }
        val finalFileName = storageManager.buildVideoFileName(
            mediaTitle = item.mediaTitle,
            season = item.season,
            episode = item.episode,
            qualityBadge = item.qualityBadge,
            originalFileName = originalSourceFileName ?: item.fileName,
            uniqueSuffix = item.id
        )
        val mime = storageManager.detectVideoMimeType(finalFileName)
        val sourceLen = sourceDiskFile.length().coerceAtLeast(item.totalBytes)

        dao.updateDownloadStatus(item.id, DownloadStatus.EXPORTING, null)
        liveMetricsMap[item.id] = LiveDownloadMetrics(
            id = item.id,
            downloadedBytes = sourceLen,
            totalBytes = sourceLen,
            speedBps = 0L,
            seeds = 0,
            peers = 0,
            status = DownloadStatus.EXPORTING,
            exportProgressPercent = 0
        )
        refreshTelemetrySnapshot()

        var lastExportEmitMs = 0L
        val exportResult = storageManager.publishVideoFile(
            sourceFile = sourceDiskFile,
            relativeFolder = relFolder,
            fileName = finalFileName,
            mimeType = mime,
            customTreeUri = prefs.customDownloadTreeUri,
            onProgress = { pct ->
                val now = System.currentTimeMillis()
                if (pct == 100 || now - lastExportEmitMs >= 250L) {
                    lastExportEmitMs = now
                    liveMetricsMap[item.id] = LiveDownloadMetrics(
                        id = item.id,
                        downloadedBytes = sourceLen,
                        totalBytes = sourceLen,
                        speedBps = 0L,
                        seeds = 0,
                        peers = 0,
                        status = DownloadStatus.EXPORTING,
                        exportProgressPercent = pct
                    )
                    scope.launch { refreshTelemetrySnapshot() }
                }
            }
        )

        val succeeded: Boolean
        if (exportResult.isSuccess) {
            val savedUri = exportResult.getOrThrow()
            val finalSize = sourceDiskFile.length().coerceAtLeast(item.totalBytes)

            if (deleteSourceAfterExport) {
                runCatching { sourceDiskFile.delete() }
            }

            dao.markDownloadCompleted(
                id = item.id,
                totalBytes = finalSize,
                fileName = finalFileName,
                relativeFolder = relFolder,
                savedUri = savedUri
            )
            syncPackStatusIfApplicable(item, DownloadStatus.COMPLETED, savedUri)
            liveMetricsMap.remove(item.id)
            watchingDownloadIds.remove(item.id)
            progressiveProxyServer.unregisterSource(item.id)

            val completedItem = item.copy(
                fileName = finalFileName,
                relativeFolder = relFolder,
                savedUri = savedUri,
                status = DownloadStatus.COMPLETED
            )
            runCatching {
                autoDownloadBestSubtitle(
                    item = completedItem,
                    preferredLang = prefs.preferredSubtitleLang,
                    customTreeUri = prefs.customDownloadTreeUri,
                    maxSubtitleCount = prefs.downloadSubtitleMaxCount
                )
            }

            val epLabel = if (item.season != null && item.episode != null) {
                String.format(Locale.US, "S%02dE%02d", item.season, item.episode)
            } else {
                item.qualityBadge
            }
            _completionEvents.tryEmit(
                DownloadCompletionEvent(
                    downloadId = item.id,
                    title = item.mediaTitle,
                    subtitle = epLabel,
                    savedFolder = storageManager.getFriendlyFolderLabel(
                        prefs.customDownloadTreeUri,
                        prefs.customDownloadDisplayName
                    )
                )
            )
            succeeded = true
        } else {
            liveMetricsMap.remove(item.id)
            dao.updateDownloadStatus(
                item.id,
                DownloadStatus.FAILED,
                exportResult.exceptionOrNull()?.localizedMessage ?: "تعذر حفظ الملف في مجلد التنزيلات."
            )
            succeeded = false
        }
        refreshTelemetrySnapshot()
        return succeeded
    }

    private fun resolveItemSeasonEpisode(item: DownloadItemEntity): Pair<Int?, Int?> {
        var s = item.season
        var e = item.episode
        if (s == null || e == null) {
            val (idS, idE) = com.streamer.android.data.torrent.EpisodeFilenameParser.parseSeasonEpisodeFromId(item.episodeId)
            if (s == null) s = idS
            if (e == null) e = idE
        }
        if (s == null || e == null) {
            val (titleS, titleE) = com.streamer.android.data.torrent.EpisodeFilenameParser.parseSeasonEpisode(item.episodeTitle)
            if (s == null) s = titleS
            if (e == null) e = titleE
        }
        if (s == null || e == null) {
            val (fileS, fileE) = com.streamer.android.data.torrent.EpisodeFilenameParser.parseSeasonEpisode(item.fileName)
            if (s == null) s = fileS
            if (e == null) e = fileE
        }
        return s to e
    }

    private suspend fun autoDownloadBestSubtitle(
        item: DownloadItemEntity,
        preferredLang: String,
        customTreeUri: String,
        maxSubtitleCount: Int = 0
    ) {
        val (resolvedSeason, resolvedEpisode) = resolveItemSeasonEpisode(item)
        val isEpisodic = item.mediaType.equals("series", ignoreCase = true) ||
            item.mediaType.equals("anime", ignoreCase = true)

        // Never query subtitle providers with a bare series ID without episode numbers (causes Episode 1 subs for all episodes!)
        if (isEpisodic && resolvedEpisode == null) {
            Log.w(TAG, "Skipping auto-subtitle for episodic item '${item.fileName}' because episode number could not be determined")
            return
        }

        val lookupId = if (resolvedEpisode != null) {
            com.streamer.android.data.torrent.EpisodeFilenameParser.buildCanonicalEpisodeId(
                mediaId = item.mediaId.ifBlank { item.episodeId },
                mediaType = item.mediaType,
                season = resolvedSeason,
                episode = resolvedEpisode
            )
        } else {
            item.episodeId.ifBlank { item.mediaId }
        }
        if (lookupId.isBlank()) return

        val tracks = runCatching { fetchSubtitlesProvider(item.mediaType, lookupId) }.getOrNull().orEmpty()
        if (tracks.isEmpty()) return

        // 0 means ALL available matched Arabic/preferred subtitles (capped safely at 25 unique files)
        val targetCount = if (maxSubtitleCount <= 0) 25 else maxSubtitleCount.coerceIn(1, 25)
        val normPref = com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(preferredLang)
        val bestCandidates = when (normPref) {
            "ara" -> tracks.filter {
                it.isArabic ||
                    com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == "ara"
            }
            else -> tracks.filter {
                com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == normPref
            }
        }.filter { track ->
            if (resolvedEpisode == null) true
            else {
                val m = com.streamer.android.data.torrent.EpisodeFilenameParser.evaluateEpisodeMatch(
                    text = track.providerName,
                    targetSeason = resolvedSeason,
                    targetEpisode = resolvedEpisode
                )
                m != com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH
            }
        }
            .distinctBy { it.url.trim() }
            .take(maxOf(targetCount * 2, 30))

        if (bestCandidates.isEmpty()) return

        val videoHintName = item.episodeTitle.ifBlank { item.fileName }
        val seenContentHashes = mutableSetOf<String>()
        var savedCount = 0

        for (track in bestCandidates) {
            if (savedCount >= targetCount) break
            val cleanSrtResult = subtitleParser.fetchSubtitleAsCleanUtf8Srt(
                url = track.url,
                extraHeaders = track.extraHeaders,
                targetSeason = resolvedSeason,
                targetEpisode = resolvedEpisode,
                videoFileName = videoHintName
            )
            if (cleanSrtResult.isSuccess) {
                val bytes = cleanSrtResult.getOrThrow()
                val contentHash = computeQuickSha256(bytes)
                if (!seenContentHashes.add(contentHash)) {
                    // Exact duplicate subtitle content from another mirror/provider -> skip!
                    continue
                }
                val subIndex = savedCount + 1
                val subFileName = storageManager.buildSubtitleFileName(
                    videoFileName = item.fileName,
                    langCode = if (track.isArabic) "ar" else track.languageCode.take(3),
                    extraTag = if (subIndex == 1) null else "$subIndex"
                )
                val saved = storageManager.publishSubtitleBytes(
                    bytes = bytes,
                    relativeFolder = item.relativeFolder,
                    fileName = subFileName,
                    customTreeUri = customTreeUri
                )
                if (saved.isSuccess) {
                    val isFirst = savedCount == 0
                    if (isFirst) {
                        dao.clearDefaultSubtitlesForDownload(item.id)
                    }
                    dao.upsertDownloadedSubtitle(
                        DownloadedSubtitleEntity(
                            id = UUID.randomUUID().toString(),
                            downloadId = item.id,
                            languageCode = track.languageCode,
                            languageName = track.languageName,
                            providerName = track.providerName,
                            fileName = subFileName,
                            savedUri = saved.getOrThrow(),
                            isDefault = isFirst
                        )
                    )
                    savedCount++
                }
            }
        }
    }

    private fun computeQuickSha256(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { b -> String.format(Locale.US, "%02x", b) }
    }

    suspend fun downloadExtraSubtitleForItem(
        item: DownloadItemEntity,
        track: SubtitleTrack,
        makeDefault: Boolean = true
    ): Result<DownloadedSubtitleEntity> = runCatching {
        val prefs = preferencesManager.preferencesFlow.first()
        val (resolvedSeason, resolvedEpisode) = resolveItemSeasonEpisode(item)
        val bytes = subtitleParser.fetchSubtitleAsCleanUtf8Srt(
            url = track.url,
            extraHeaders = track.extraHeaders,
            targetSeason = resolvedSeason,
            targetEpisode = resolvedEpisode,
            videoFileName = item.episodeTitle.ifBlank { item.fileName }
        ).getOrThrow()
        val existingCount = dao.getSubtitlesForDownload(item.id).size
        val subFileName = storageManager.buildSubtitleFileName(
            videoFileName = item.fileName.ifBlank { "${item.mediaTitle}.mp4" },
            langCode = if (track.isArabic) "ar" else track.languageCode.take(3),
            extraTag = if (existingCount > 0) "${existingCount + 1}" else null
        )
        val relFolder = item.relativeFolder.ifBlank {
            storageManager.buildRelativeFolder(item.mediaType, item.mediaTitle, resolvedSeason)
        }
        val savedUri = storageManager.publishSubtitleBytes(
            bytes = bytes,
            relativeFolder = relFolder,
            fileName = subFileName,
            customTreeUri = prefs.customDownloadTreeUri
        ).getOrThrow()

        if (makeDefault) dao.clearDefaultSubtitlesForDownload(item.id)
        val entity = DownloadedSubtitleEntity(
            id = UUID.randomUUID().toString(),
            downloadId = item.id,
            languageCode = track.languageCode,
            languageName = track.languageName,
            providerName = track.providerName,
            fileName = subFileName,
            savedUri = savedUri,
            isDefault = makeDefault
        )
        dao.upsertDownloadedSubtitle(entity)
        entity
    }

    private suspend fun refreshTelemetrySnapshot(preloadedAll: List<DownloadItemEntity>? = null) {
        val all = preloadedAll ?: dao.getAllDownloadsOnce()
        val activeItems = all.filter {
            it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.EXPORTING
        }
        val queuedCount = all.count { it.status == DownloadStatus.QUEUED }
        val pausedCount = all.count { it.status == DownloadStatus.PAUSED }

        val sharedHashes = activeSwarmWorkers.entries
            .filter { it.value.activeItems.size > 1 }
            .map { it.key }
            .toSet()

        var totalSpeed = 0L
        var sumDownloaded = 0L
        var sumTotal = 0L
        for (item in activeItems) {
            val live = liveMetricsMap[item.id]
            totalSpeed += live?.speedBps ?: item.speedBps
            sumDownloaded += live?.downloadedBytes ?: item.downloadedBytes
            sumTotal += (live?.totalBytes ?: item.totalBytes).coerceAtLeast(0L)
        }

        val overallPct = if (sumTotal > 0L) {
            ((sumDownloaded * 100L) / sumTotal).toInt().coerceIn(0, 100)
        } else 0

        val leadItem = activeItems.firstOrNull()
        val leadTitle = leadItem?.let {
            if (it.season != null && it.episode != null) {
                "${it.mediaTitle} • S${it.season}E${it.episode}"
            } else it.mediaTitle
        }.orEmpty()

        _telemetry.value = DownloadTelemetrySnapshot(
            totalSpeedBps = totalSpeed,
            activeCount = activeItems.size,
            queuedCount = queuedCount,
            pausedCount = pausedCount,
            overallProgressPercent = overallPct,
            activeTitle = leadTitle,
            sharedSwarmHashes = sharedHashes,
            liveItems = HashMap(liveMetricsMap),
            isWaitingForNetwork = !networkAvailable.get(),
            boostedDownloadId = _boostedDownloadId.value
        )
    }

    private fun startOrUpdateForegroundService() {
        try {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = DownloadForegroundService.ACTION_START_OR_UPDATE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to start DownloadForegroundService: ${t.message}")
        }
    }

    private fun ensureFolderAndFileName(item: DownloadItemEntity): DownloadItemEntity {
        val folder = item.relativeFolder.ifBlank {
            storageManager.buildRelativeFolder(item.mediaType, item.mediaTitle, item.season)
        }
        val fileName = item.fileName.ifBlank {
            storageManager.buildVideoFileName(
                mediaTitle = item.mediaTitle,
                season = item.season,
                episode = item.episode,
                qualityBadge = item.qualityBadge,
                originalFileName = null,
                uniqueSuffix = item.id
            )
        }
        return item.copy(relativeFolder = folder, fileName = fileName)
    }

    private suspend fun syncPackStatusIfApplicable(
        item: DownloadItemEntity,
        status: String,
        localPath: String?
    ) {
        val hash = item.infoHash?.trim()?.lowercase(Locale.US)
        val idx = item.fileIdx
        if (!hash.isNullOrBlank() && idx != null) {
            dao.updatePackFileDownloadStatus(hash, idx, status, localPath)
        }
    }

    /**
     * Exact Ghost-Downloader-3 `bittorrent_pack` clean libtorrent settings:
     * Standard DHT/LSD/PEX/UPnP/uTP/TCP + high peer limits + unlimited speed + zero buggy hacks.
     */
    private fun ensureGhostBtSessionStarted(profile: AdaptiveNetworkProfile): SessionManager {
        synchronized(sessionLock) {
            val autoRes = com.streamer.android.data.torrent.TorrentResourceAutoTuner.resolve(context, profile)
            val settings = SettingsPack().apply {
                connectionsLimit(autoRes.rasterbarBulkConnections)
                activeDownloads(12)
                activeLimit(20)
                downloadRateLimit(0)
                // Smart anti-bufferbloat upload cap: maintains strong Tit-for-Tat reciprocal peer flow
                // without choking asymmetric Wi-Fi/5G uplinks and stalling TCP download ACKs!
                uploadRateLimit(if (profile.isTurboActive) 768 * 1024 else 256 * 1024)

                fun safeBool(key: settings_pack.bool_types, value: Boolean) {
                    runCatching { setBoolean(key.swigValue(), value) }
                }
                fun safeInt(key: settings_pack.int_types, value: Int) {
                    runCatching { setInteger(key.swigValue(), value) }
                }
                fun safeStr(key: settings_pack.string_types, value: String) {
                    runCatching { setString(key.swigValue(), value) }
                }

                // Dual-stack IPv4 + IPv6: reaches IPv6-only mobile & residential seeders!
                safeStr(settings_pack.string_types.listen_interfaces, "0.0.0.0:0,[::]:0")
                safeBool(settings_pack.bool_types.rate_limit_ip_overhead, false)
                safeBool(settings_pack.bool_types.enable_dht, true)
                safeBool(settings_pack.bool_types.enable_lsd, true)
                safeBool(settings_pack.bool_types.enable_upnp, true)
                safeBool(settings_pack.bool_types.enable_natpmp, true)
                safeBool(settings_pack.bool_types.enable_outgoing_utp, true)
                safeBool(settings_pack.bool_types.enable_incoming_utp, true)
                safeBool(settings_pack.bool_types.enable_outgoing_tcp, true)
                safeBool(settings_pack.bool_types.enable_incoming_tcp, true)
                safeBool(settings_pack.bool_types.prefer_rc4, false)
                safeBool(settings_pack.bool_types.no_connect_privileged_ports, false)
                safeBool(settings_pack.bool_types.announce_to_all_trackers, true)
                safeBool(settings_pack.bool_types.announce_to_all_tiers, true)
                safeBool(settings_pack.bool_types.use_dht_as_fallback, false)
                safeBool(settings_pack.bool_types.dht_aggressive_lookups, true)
                safeBool(settings_pack.bool_types.allow_multiple_connections_per_ip, true)
                safeBool(settings_pack.bool_types.strict_end_game_mode, true)
                safeStr(
                    settings_pack.string_types.dht_bootstrap_nodes,
                    "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881"
                )
                // High-throughput libtorrent Rasterbar 2.0 bulk download hyper-tuning:
                // - prefer_tcp (0) prevents uTP congestion control from throttling fast TCP seeders!
                // - Adaptive RAM-scaled disk write queue (16..32 MB) + parallel AIO/SHA-1 threads eliminate UFS stalls.
                safeInt(settings_pack.int_types.mixed_mode_algorithm, 0) // prefer_tcp
                safeInt(settings_pack.int_types.utp_target_delay, 120)
                safeInt(settings_pack.int_types.predictive_piece_announce, 500)
                safeInt(settings_pack.int_types.checking_mem_usage, 512)
                safeInt(settings_pack.int_types.aio_threads, autoRes.aioThreads)
                safeInt(settings_pack.int_types.hashing_threads, autoRes.hashingThreads)
                safeInt(settings_pack.int_types.max_queued_disk_bytes, autoRes.rasterbarBulkDiskQueueBytes)
                safeInt(settings_pack.int_types.disk_io_write_mode, 0) // enable_os_cache
                safeInt(settings_pack.int_types.suggest_mode, 1) // suggest_read_cache
                safeInt(settings_pack.int_types.file_pool_size, 64)
                safeInt(settings_pack.int_types.max_out_request_queue, autoRes.rasterbarBulkOutQueue)
                safeInt(settings_pack.int_types.max_allowed_in_request_queue, 2000)
                safeInt(settings_pack.int_types.recv_socket_buffer_size, autoRes.recvSocketBufferBytes)
                safeInt(settings_pack.int_types.send_socket_buffer_size, autoRes.sendBufferWatermarkBytes)
                safeInt(settings_pack.int_types.send_buffer_watermark, autoRes.sendBufferWatermarkBytes)
                safeInt(settings_pack.int_types.send_buffer_low_watermark, 512 * 1024)
                // Generous unchoke slots (12) unlock high-speed Tit-for-Tat swarms!
                safeInt(settings_pack.int_types.unchoke_slots_limit, 12)
                safeInt(settings_pack.int_types.connection_speed, autoRes.rasterbarBulkConnectionSpeed)
                // Aggressive dead-peer turnover & fast tracker failover for maximum sustained speed:
                safeInt(settings_pack.int_types.max_failcount, 3)
                safeInt(settings_pack.int_types.min_reconnect_time, 1)
                safeInt(settings_pack.int_types.peer_connect_timeout, 5)
                safeInt(settings_pack.int_types.tracker_completion_timeout, 8)
                safeInt(settings_pack.int_types.tracker_receive_timeout, 6)
                safeInt(settings_pack.int_types.udp_tracker_token_expiry, 60)
                safeInt(settings_pack.int_types.peer_turnover, 8)
                safeInt(settings_pack.int_types.peer_turnover_cutoff, 90)
                safeInt(settings_pack.int_types.peer_turnover_interval, 60)
                safeInt(settings_pack.int_types.piece_timeout, 16)
                safeInt(settings_pack.int_types.request_timeout, 16)
                safeInt(settings_pack.int_types.request_queue_time, 3)
                safeInt(settings_pack.int_types.whole_pieces_threshold, 10)
                safeInt(settings_pack.int_types.peer_timeout, 35)
            }
            val existing = ghostBtSession
            if (existing != null && existing.isRunning) {
                runCatching { existing.applySettings(settings) }
                return existing
            }
            val sm = SessionManager()
            sm.addListener(object : AlertListener {
                override fun types(): IntArray = intArrayOf(AlertType.SAVE_RESUME_DATA.swig())
                override fun alert(alert: Alert<*>) {
                    val resumeAlert = alert as? SaveResumeDataAlert ?: return
                    runCatching {
                        val ih = resumeAlert.handle()?.infoHash()?.toHex()?.lowercase(Locale.US) ?: return
                        if (ih.length < 16) return
                        val data = AddTorrentParams.writeResumeDataBuf(resumeAlert.params()) ?: return
                        if (data.size <= 32) return
                        val dir = File(storageManager.getStagingRoot(), "ghost_bt_${ih.take(16)}")
                        if (dir.exists()) {
                            writeFileAtomically(File(dir, "$ih.fastresume"), data)
                        }
                    }
                }
            })
            val savedDhtBytes = runCatching {
                val f = dhtStateFile()
                if (f.exists() && f.length() in 32L..(2L * 1024L * 1024L)) f.readBytes() else null
            }.getOrNull()
            runCatching {
                if (savedDhtBytes != null) {
                    sm.start(SessionParams(savedDhtBytes))
                    runCatching { sm.applySettings(settings) }
                    Log.i(TAG, "Restored shared DHT routing table (${savedDhtBytes.size} B) for instant download bootstrap!")
                } else {
                    sm.start(SessionParams(settings))
                }
            }.onFailure {
                runCatching { sm.start(SessionParams(settings)) }.onFailure { sm.start() }
            }
            ghostBtSession = sm
            return sm
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null) {
            val tmp = File(parent, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                runCatching { tmp.delete() }
            }
        } else {
            target.writeBytes(bytes)
        }
    }

    private fun extractFileMetas(ti: TorrentInfo, pieceLen: Long, numPieces: Int): List<FileMeta> {
        val files = ti.files()
        val count = files.numFiles()
        val safePieces = numPieces.coerceAtLeast(1)
        val list = ArrayList<FileMeta>(count.coerceAtLeast(0))
        for (i in 0 until count) {
            val relPath = files.filePath(i)
            val size = files.fileSize(i).coerceAtLeast(0L)
            val offset = files.fileOffset(i).coerceAtLeast(0L)
            val firstPiece = (offset / pieceLen).toInt().coerceIn(0, safePieces - 1)
            val lastPiece = if (size > 0L) {
                (((offset + size - 1L).coerceAtLeast(offset)) / pieceLen).toInt().coerceIn(firstPiece, safePieces - 1)
            } else {
                firstPiece
            }
            list.add(
                FileMeta(
                    fileIdx = i,
                    relPath = relPath,
                    fileName = File(relPath).name,
                    fileSize = size,
                    firstPiece = firstPiece,
                    lastPiece = lastPiece
                )
            )
        }
        return list
    }

    private fun pickTargetVideoFileIndex(metas: List<FileMeta>, requestedFileIdx: Int?): Int {
        if (requestedFileIdx != null && requestedFileIdx in metas.indices) return requestedFileIdx
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        var bestIdx = 0
        var bestSize = -1L
        for (m in metas) {
            val path = m.relPath.lowercase(Locale.US)
            val ext = path.substringAfterLast('.', "")
            val isSample = path.contains("sample") && m.fileSize < 100L * 1024L * 1024L
            if (ext in videoExts && !isSample && m.fileSize > bestSize) {
                bestSize = m.fileSize
                bestIdx = m.fileIdx
            }
        }
        if (bestSize > 0L) return bestIdx
        return metas.maxByOrNull { it.fileSize }?.fileIdx ?: 0
    }

    private fun getAllTrackers(extraSources: List<String>): List<String> {
        val fromSources = extraSources
            .filter { it.startsWith("tracker:", ignoreCase = true) }
            .map { it.substringAfter("tracker:") }
        return VerifiedPublicTrackers.filterHealthyTrackers(fromSources)
    }

    companion object {
        private const val TAG = "DownloadManagerEngine"
        private const val SHARED_DHT_STATE_FILE = "libtorrent_dht_state.bin"
        private const val BOOST_BACKGROUND_THROTTLE_BPS = 16 * 1024 // 16 KB/s keep-alive while another item is Boosted
        private const val MIN_FREE_STORAGE_BYTES = 150L * 1024L * 1024L
        private const val GHOST_IDLE_SHUTDOWN_MS = 5L * 60L * 1000L // 5 minutes (Ghost-Downloader-3)
        private const val DOWNLOAD_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        /**
         * Pure, bounds-safe per-file priority mapping helper used for Ghost-Downloader-3 libtorrent
         * file selection + Boost Focus prioritization.
         * - When [boostedFileIndices] is non-empty, boosted files get `Priority.TOP_PRIORITY`,
         *   other active sister files get `Priority.LOW`, and non-active files get `Priority.IGNORE`.
         */
        fun computeSafePerFilePriorities(
            totalFiles: Int,
            activeFileIndices: Set<Int>,
            boostedFileIndices: Set<Int> = emptySet()
        ): List<Pair<Int, Priority>> {
            if (totalFiles <= 0) return emptyList()
            val validActive = activeFileIndices.filter { it in 0 until totalFiles }.toSet()
            val validBoosted = boostedFileIndices.filter { it in validActive }.toSet()
            return (0 until totalFiles).map { idx ->
                val prio = when {
                    validActive.isEmpty() -> Priority.DEFAULT
                    idx in validBoosted -> Priority.TOP_PRIORITY
                    idx in validActive -> if (validBoosted.isNotEmpty()) Priority.LOW else Priority.DEFAULT
                    else -> Priority.IGNORE
                }
                idx to prio
            }
        }

        /**
         * Builds a clean, ready-to-share `(title, url)` pair for any active/queued/paused download:
         * - Direct HTTP / Debrid links -> returns the exact `http(s)://...` link.
         * - Torrent downloads -> returns a rich `magnet:?xt=urn:btih:...` link enriched with live
         *   verified trackers so external downloaders (1DM, Flud, Webtor, qBittorrent) start fast!
         */
        fun buildShareableDownloadLink(item: DownloadItemEntity): Pair<String, String>? {
            val epSuffix = if (item.season != null && item.episode != null) {
                String.format(Locale.US, " S%02dE%02d", item.season, item.episode)
            } else ""
            val title = "${item.mediaTitle}$epSuffix".trim().ifBlank { item.fileName.ifBlank { "Streamer Download" } }

            val directUrl = item.streamUrl.trim()
            if (directUrl.startsWith("http://", ignoreCase = true) ||
                directUrl.startsWith("https://", ignoreCase = true)
            ) {
                return title to directUrl
            }

            val hash = item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            if (hash != null) {
                val sources = item.sourcesJoined.lines().filter { it.isNotBlank() }
                val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
                    infoHash = hash,
                    existingMagnet = item.magnetUrl?.takeIf { it.isNotBlank() },
                    displayName = title,
                    extraSources = sources
                )
                return title to richMagnet
            }

            val fallbackMagnet = item.magnetUrl?.trim()?.takeIf { it.startsWith("magnet:", ignoreCase = true) }
            if (fallbackMagnet != null) {
                return title to fallbackMagnet
            }
            return null
        }
    }
}
