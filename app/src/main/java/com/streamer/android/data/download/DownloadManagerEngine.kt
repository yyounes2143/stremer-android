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
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import com.streamer.android.data.probe.NetworkProfileHelper
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.TorrServerStatus
import com.streamer.android.data.torrent.TorrentDownloadEngineMode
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
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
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
    private val ensureTorrServerReadyProvider: (suspend () -> TorrServerStatus)? = null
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
    private val networkAvailable = AtomicBoolean(true)

    private var initialized = false
    private var idleShutdownJob: Job? = null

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
            if (hasResumable) {
                reconcileQueue()
            } else {
                refreshTelemetrySnapshot()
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

        // Launch Direct HTTP (Ghost-Downloader-3 http_pack) or Mode B (TorrServer HTTP stream-to-disk)
        for (item in desiredDirectOrTorrServeHttp) {
            if (activeHttpJobs[item.id]?.isActive != true) {
                val isDirectHttp = item.streamUrl.startsWith("http://", ignoreCase = true) ||
                    item.streamUrl.startsWith("https://", ignoreCase = true)
                activeHttpJobs[item.id] = if (isDirectHttp) {
                    scope.launch { runHttpDownloadWorker(item) }
                } else {
                    scope.launch { runTorrServerTorrentDownloadWorker(item) }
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

            val (directResolvedByItem, fastTorrentInfo, sm) = coroutineScope {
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
                    val raw = TorrentMetadataFastFetcher.fetchTorrentFileBytes(hash, timeoutMs = 1_600L)
                    raw?.let { bytes -> runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid } }
                }
                val sessionDeferred = async { ensureGhostBtSessionStarted(netProfile) }

                val resolvedMap = debridDeferred.await()
                val session = sessionDeferred.await()
                val tiFast = withTimeoutOrNull(1_100L) { fastMetaDeferred.await() }
                Triple(resolvedMap, tiFast, session)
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

            val workDir = File(storageManager.getStagingRoot(), "ghost_bt_${hash.take(16)}").apply { mkdirs() }
            worker.workDir = workDir

            val sources = firstSample.sourcesJoined.lines().filter { it.isNotBlank() }
            val magnet = VerifiedPublicTrackers.buildRichMagnetUri(
                infoHash = hash,
                existingMagnet = firstSample.magnetUrl,
                displayName = firstSample.mediaTitle,
                extraSources = sources
            )

            // Instant metadata hit via HTTPS `.torrent` mirror skips 10–25s DHT ut_metadata wait!
            val sha1 = runCatching { Sha1Hash.parseHex(hash) }.getOrNull()
            var handle = synchronized(sessionLock) {
                sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
            }
            if (handle == null) {
                synchronized(sessionLock) {
                    if (fastTorrentInfo != null) {
                        Log.i(TAG, "Ghost-BT instant HTTPS .torrent hit for $hash (${fastTorrentInfo.numFiles()} files)")
                        sm.download(fastTorrentInfo, workDir)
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

            // Persist warmed DHT table asynchronously for instant future starts
            scope.launch { synchronized(sessionLock) { ghostBtSession?.let { saveDhtStateLocked(it) } } }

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
            var lastReannounceMs = System.currentTimeMillis()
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
                if (isOnline && swarmSpeed < 32_768L) {
                    lowSpeedTicks++
                    if (lowSpeedTicks >= 8 && nowMs - lastReannounceMs > 12_000L) {
                        lowSpeedTicks = 0
                        lastReannounceMs = nowMs
                        runCatching {
                            validHandle.resume()
                            validHandle.forceReannounce()
                            validHandle.forceDHTAnnounce()
                        }
                    }
                } else {
                    lowSpeedTicks = 0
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
        synchronized(sessionLock) {
            val sm = ghostBtSession
            if (handle != null && handle.isValid) {
                runCatching { sm?.remove(handle) }
            }
        }
        val remainingForHash = dao.getAllDownloadsOnce().any {
            it.infoHash.equals(hash, ignoreCase = true) &&
                (it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.PAUSED ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.EXPORTING)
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

                // Single-RTT Range probe (`GET Range: bytes=0-0`) returns BOTH `206` Range support
                // AND exact `totalBytes` from `Content-Range` in 1 round-trip instead of 2 (HEAD + GET)!
                var totalBytes = item.totalBytes.coerceAtLeast(0L)
                var supportsRange = false
                runCatching {
                    val probeReq = Request.Builder()
                        .url(url)
                        .get()
                        .header("User-Agent", DOWNLOAD_UA)
                        .header("Range", "bytes=0-0")
                        .build()
                    okHttpClient.newCall(probeReq).execute().use { resp ->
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
                            .url(url)
                            .head()
                            .header("User-Agent", DOWNLOAD_UA)
                            .build()
                        okHttpClient.newCall(headReq).execute().use { resp ->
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
                        url = url,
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
                            if (h != null) resolveDirectHttpProvider(h, item.fileIdx) else null
                        },
                        onProgress = onProgressUpdate
                    )
                } else {
                    segmentedHttpDownloader.downloadSingleStreamResilient(
                        url = url,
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
            runCatching { autoDownloadBestSubtitle(completedItem, prefs.preferredSubtitleLang, prefs.customDownloadTreeUri) }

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

    private suspend fun autoDownloadBestSubtitle(
        item: DownloadItemEntity,
        preferredLang: String,
        customTreeUri: String
    ) {
        val lookupId = item.episodeId.ifBlank { item.mediaId }
        if (lookupId.isBlank()) return
        val tracks = runCatching { fetchSubtitlesProvider(item.mediaType, lookupId) }.getOrNull().orEmpty()
        if (tracks.isEmpty()) return

        val normPref = com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(preferredLang)
        val bestCandidates = when (normPref) {
            "ara" -> tracks.filter {
                it.isArabic ||
                    com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == "ara"
            }
            else -> tracks.filter {
                com.streamer.android.data.model.AddonPresets.normalizeSubtitleLangCode(it.languageCode) == normPref
            }
        }.take(6)

        for (track in bestCandidates) {
            val cleanSrtResult = subtitleParser.fetchSubtitleAsCleanUtf8Srt(track.url, track.extraHeaders)
            if (cleanSrtResult.isSuccess) {
                val bytes = cleanSrtResult.getOrThrow()
                val subFileName = storageManager.buildSubtitleFileName(
                    videoFileName = item.fileName,
                    langCode = if (track.isArabic) "ar" else track.languageCode.take(3)
                )
                val saved = storageManager.publishSubtitleBytes(
                    bytes = bytes,
                    relativeFolder = item.relativeFolder,
                    fileName = subFileName,
                    customTreeUri = customTreeUri
                )
                if (saved.isSuccess) {
                    dao.clearDefaultSubtitlesForDownload(item.id)
                    dao.upsertDownloadedSubtitle(
                        DownloadedSubtitleEntity(
                            id = UUID.randomUUID().toString(),
                            downloadId = item.id,
                            languageCode = track.languageCode,
                            languageName = track.languageName,
                            providerName = track.providerName,
                            fileName = subFileName,
                            savedUri = saved.getOrThrow(),
                            isDefault = true
                        )
                    )
                    return
                }
            }
        }
    }

    suspend fun downloadExtraSubtitleForItem(
        item: DownloadItemEntity,
        track: SubtitleTrack,
        makeDefault: Boolean = true
    ): Result<DownloadedSubtitleEntity> = runCatching {
        val prefs = preferencesManager.preferencesFlow.first()
        val bytes = subtitleParser.fetchSubtitleAsCleanUtf8Srt(track.url, track.extraHeaders).getOrThrow()
        val existingCount = dao.getSubtitlesForDownload(item.id).size
        val subFileName = storageManager.buildSubtitleFileName(
            videoFileName = item.fileName.ifBlank { "${item.mediaTitle}.mp4" },
            langCode = if (track.isArabic) "ar" else track.languageCode.take(3),
            extraTag = if (existingCount > 0) "${existingCount + 1}" else null
        )
        val relFolder = item.relativeFolder.ifBlank {
            storageManager.buildRelativeFolder(item.mediaType, item.mediaTitle, item.season)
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
            val settings = SettingsPack().apply {
                connectionsLimit(profile.bulkDownloadMaxConnections)
                activeDownloads(12)
                activeLimit(20)
                downloadRateLimit(0)
                uploadRateLimit(if (profile.isTurboActive) 0 else 512 * 1024)

                fun safeBool(key: settings_pack.bool_types, value: Boolean) {
                    runCatching { setBoolean(key.swigValue(), value) }
                }
                fun safeInt(key: settings_pack.int_types, value: Int) {
                    runCatching { setInteger(key.swigValue(), value) }
                }
                fun safeStr(key: settings_pack.string_types, value: String) {
                    runCatching { setString(key.swigValue(), value) }
                }

                safeStr(settings_pack.string_types.listen_interfaces, "0.0.0.0:0")
                safeBool(settings_pack.bool_types.enable_dht, true)
                safeBool(settings_pack.bool_types.enable_lsd, true)
                safeBool(settings_pack.bool_types.enable_upnp, true)
                safeBool(settings_pack.bool_types.enable_natpmp, true)
                safeBool(settings_pack.bool_types.enable_outgoing_utp, true)
                safeBool(settings_pack.bool_types.enable_incoming_utp, true)
                safeBool(settings_pack.bool_types.enable_outgoing_tcp, true)
                safeBool(settings_pack.bool_types.enable_incoming_tcp, true)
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
                // High-throughput libtorrent 2.x tuning:
                // - mixed_mode_algorithm=0 (prefer_tcp) prevents uTP LEDBAT from throttling fast TCP seeders!
                // - Larger socket buffers + deep request pipeline saturate high-BDP Wi-Fi/5G links.
                safeInt(settings_pack.int_types.mixed_mode_algorithm, 0)
                safeInt(settings_pack.int_types.aio_threads, if (profile.isTurboActive) 6 else 2)
                safeInt(settings_pack.int_types.file_pool_size, 64)
                safeInt(settings_pack.int_types.max_out_request_queue, 3000)
                safeInt(settings_pack.int_types.max_allowed_in_request_queue, 1500)
                safeInt(settings_pack.int_types.recv_socket_buffer_size, if (profile.isTurboActive) 2 * 1024 * 1024 else 512 * 1024)
                safeInt(settings_pack.int_types.send_socket_buffer_size, if (profile.isTurboActive) 1 * 1024 * 1024 else 256 * 1024)
                // Focused unchoke slots (8) give stronger Tit-for-Tat bandwidth per fast peer!
                safeInt(settings_pack.int_types.unchoke_slots_limit, 8)
                safeInt(settings_pack.int_types.connection_speed, profile.bulkDownloadConnectionSpeed)
                safeInt(settings_pack.int_types.max_failcount, 2)
                safeInt(settings_pack.int_types.min_reconnect_time, 1)
                safeInt(settings_pack.int_types.peer_connect_timeout, 4)
                safeInt(settings_pack.int_types.tracker_receive_timeout, 6)
                safeInt(settings_pack.int_types.peer_turnover, 6)
                safeInt(settings_pack.int_types.peer_turnover_cutoff, 85)
                safeInt(settings_pack.int_types.peer_turnover_interval, 120)
                safeInt(settings_pack.int_types.piece_timeout, 10)
                safeInt(settings_pack.int_types.request_timeout, 10)
                safeInt(settings_pack.int_types.request_queue_time, 2)
                safeInt(settings_pack.int_types.whole_pieces_threshold, 10)
                safeInt(settings_pack.int_types.peer_timeout, 30)
            }
            val existing = ghostBtSession
            if (existing != null && existing.isRunning) {
                runCatching { existing.applySettings(settings) }
                return existing
            }
            val sm = SessionManager()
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
