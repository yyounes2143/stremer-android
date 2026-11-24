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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
import java.io.File
import java.net.URLEncoder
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
    val isWaitingForNetwork: Boolean = false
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
    val isWaitingForNetwork: Boolean = false
)

data class DownloadCompletionEvent(
    val downloadId: String,
    val title: String,
    val subtitle: String,
    val savedFolder: String
)

/**
 * Ultra-fast multi-download engine supporting:
 * 1. Shared-Swarm BitTorrent downloading: Multiple episodes queued from the same `infoHash`
 *    share ONE live `TorrentHandle` & seeder pool (bulk-tuned libtorrent4j SessionManager,
 *    300 connections, high pipeline, rarest-first without sequential bottleneck).
 * 2. Multi-Range parallel HTTP downloading (4 parallel Range workers with pause/resume sidecar)
 *    for Debrid / direct HTTP links.
 * 3. Automatic Arabic/preferred subtitle download into the exact episode folder upon completion.
 * 4. Configurable max concurrent downloads (1..6) + live aggregate telemetry + Foreground Service sync.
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
    private val cachedTorrentInfoProvider: (String) -> TorrentInfo? = { null },
    private val cachedCdnUrlProvider: (String) -> String? = { null }
) {
    private val coroutineErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled coroutine error in DownloadManagerEngine", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineErrorHandler)
    private val schedulerMutex = Mutex()
    private val sessionLock = Any()

    private var bulkSessionManager: SessionManager? = null

    private val activeHttpJobs = ConcurrentHashMap<String, Job>()
    private val activeSwarmWorkers = ConcurrentHashMap<String, SwarmWorkerState>()
    private val liveMetricsMap = ConcurrentHashMap<String, LiveDownloadMetrics>()
    private val exportingIds = ConcurrentHashMap.newKeySet<String>()

    private val _telemetry = MutableStateFlow(DownloadTelemetrySnapshot())
    val telemetry: StateFlow<DownloadTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _completionEvents = MutableSharedFlow<DownloadCompletionEvent>(extraBufferCapacity = 16)
    val completionEvents: SharedFlow<DownloadCompletionEvent> = _completionEvents.asSharedFlow()

    private val segmentedHttpDownloader = SegmentedHttpDownloader(okHttpClient, DOWNLOAD_UA)
    private val networkAvailable = AtomicBoolean(true)

    private var initialized = false
    private var idleShutdownJob: Job? = null

    private data class CachedTorrentFileMeta(
        val fileIdx: Int,
        val relPath: String,
        val fileName: String,
        val fileSize: Long,
        val fileOffset: Long,
        val firstPiece: Int,
        val lastPiece: Int
    )

    private class SwarmWorkerState(
        val infoHash: String,
        val activeItems: ConcurrentHashMap<String, DownloadItemEntity> = ConcurrentHashMap(),
        var job: Job? = null,
        @Volatile var handle: TorrentHandle? = null,
        @Volatile var torrentInfo: TorrentInfo? = null,
        @Volatile var workDir: File? = null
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
                            // Wake active torrent swarms immediately when connectivity returns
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

    private fun checkCurrentNetwork(cm: ConnectivityManager): Boolean {
        return runCatching {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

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
        dao.updateDownloadStatus(id, DownloadStatus.PAUSED, null)
        liveMetricsMap.remove(id)
        activeHttpJobs.remove(id)?.cancel()
        existing.infoHash?.lowercase(Locale.US)?.let { hash ->
            activeSwarmWorkers[hash]?.activeItems?.remove(id)
        }
        reconcileQueue()
    }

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

    suspend fun deleteDownload(id: String) {
        val existing = dao.getDownloadById(id)
        liveMetricsMap.remove(id)
        activeHttpJobs.remove(id)?.cancel()
        if (existing != null) {
            val prefs = preferencesManager.preferencesFlow.first()
            val hash = existing.infoHash?.lowercase(Locale.US)
            if (hash != null) {
                activeSwarmWorkers[hash]?.activeItems?.remove(id)
            }
            // Delete saved offline subtitles first, then video + prune any now-empty Season/Series/Movie folder!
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

            // Delete staging file if HTTP or if no other items share this torrent hash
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
        val all = dao.getAllDownloadsOnce()

        val exporting = all.filter { it.status == DownloadStatus.EXPORTING }
        val currentlyDownloading = all.filter { it.status == DownloadStatus.DOWNLOADING }
        val queued = all.filter { it.status == DownloadStatus.QUEUED }

        // Keep existing downloading up to maxConcurrent; demote excess back to QUEUED if user lowered concurrency
        val desiredActive = mutableListOf<DownloadItemEntity>()
        currentlyDownloading.take(maxConcurrent).forEach { desiredActive.add(it) }
        if (currentlyDownloading.size > maxConcurrent) {
            currentlyDownloading.drop(maxConcurrent).forEach { excess ->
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
            queued.take(slotsFree).forEach { nextItem ->
                dao.updateDownloadStatus(nextItem.id, DownloadStatus.DOWNLOADING, null)
                syncPackStatusIfApplicable(nextItem, DownloadStatus.DOWNLOADING, null)
                desiredActive.add(nextItem.copy(status = DownloadStatus.DOWNLOADING))
            }
        }

        val desiredIds = desiredActive.map { it.id }.toSet()

        // Stop HTTP jobs that are no longer desired
        activeHttpJobs.keys.toList().forEach { id ->
            if (id !in desiredIds) {
                activeHttpJobs.remove(id)?.cancel()
                liveMetricsMap.remove(id)
            }
        }

        // Partition desired active into Torrent vs Direct HTTP
        val desiredTorrentsByHash = mutableMapOf<String, MutableList<DownloadItemEntity>>()
        val desiredHttp = mutableListOf<DownloadItemEntity>()

        for (item in desiredActive) {
            val isDirectHttp = item.streamUrl.startsWith("http://", ignoreCase = true) ||
                item.streamUrl.startsWith("https://", ignoreCase = true)
            val hash = item.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            if (!isDirectHttp && hash != null) {
                desiredTorrentsByHash.getOrPut(hash) { mutableListOf() }.add(item)
            } else {
                desiredHttp.add(item)
            }
        }

        // Stop or trim torrent swarms no longer needed
        activeSwarmWorkers.entries.toList().forEach { (hash, worker) ->
            val wantedForHash = desiredTorrentsByHash[hash].orEmpty()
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

        // Launch or update shared-swarm workers (ONE TorrentHandle per infoHash!)
        for ((hash, itemsForHash) in desiredTorrentsByHash) {
            val worker = activeSwarmWorkers.getOrPut(hash) { SwarmWorkerState(hash) }
            itemsForHash.forEach { worker.activeItems[it.id] = it }
            if (worker.job == null || worker.job?.isActive != true) {
                worker.job = scope.launch { runSharedSwarmWorker(worker) }
            }
        }

        // Launch HTTP workers for desired HTTP items
        for (httpItem in desiredHttp) {
            if (activeHttpJobs[httpItem.id]?.isActive != true) {
                activeHttpJobs[httpItem.id] = scope.launch { runHttpDownloadWorker(httpItem) }
            }
        }

        refreshTelemetrySnapshot(all)

        // Start foreground service whenever there is active/queued/exporting work;
        // otherwise schedule clean shutdown of libtorrent SessionManager so 0 background battery is used!
        val hasPendingWork = desiredActive.isNotEmpty() || queued.isNotEmpty() || exporting.isNotEmpty()
        if (hasPendingWork) {
            idleShutdownJob?.cancel()
            idleShutdownJob = null
            startOrUpdateForegroundService()
        } else {
            scheduleIdleSessionShutdown()
        }
    }

    private fun scheduleIdleSessionShutdown() {
        if (idleShutdownJob?.isActive == true) return
        idleShutdownJob = scope.launch {
            delay(12_000L)
            shutdownIfIdleNow()
        }
    }

    fun shutdownIfIdleNow() {
        val snap = _telemetry.value
        val hasWork = snap.activeCount > 0 || snap.queuedCount > 0 ||
            activeSwarmWorkers.isNotEmpty() || activeHttpJobs.isNotEmpty() || exportingIds.isNotEmpty()
        if (hasWork) return
        synchronized(sessionLock) {
            val sm = bulkSessionManager ?: return
            bulkSessionManager = null
            runCatching {
                if (sm.isRunning) sm.stop()
            }.onFailure { err ->
                Log.w(TAG, "Error stopping idle bulkSessionManager: ${err.message}")
            }
        }
    }

    /**
     * Runs ONE shared libtorrent4j swarm for all active episodes belonging to the same `infoHash`.
     * All active episodes share connected seeders/peers and download in parallel at maximum speed!
     */
    private suspend fun runSharedSwarmWorker(worker: SwarmWorkerState) {
        val hash = worker.infoHash
        val exportJobs = mutableListOf<Job>()
        try {
            val firstSample = worker.activeItems.values.firstOrNull() ?: return

            // If user configured a Debrid resolver (Real-Debrid/TorBox/etc.), check if instant direct HTTP is available
            val directResolvedByItem = mutableMapOf<String, String>()
            for (item in worker.activeItems.values.toList()) {
                val resolved = runCatching { resolveDirectHttpProvider(hash, item.fileIdx) }.getOrNull()
                if (!resolved.isNullOrBlank()) {
                    directResolvedByItem[item.id] = resolved
                }
            }
            if (directResolvedByItem.isNotEmpty() && directResolvedByItem.size == worker.activeItems.size) {
                // Upgrade all items in this swarm to instant Debrid HTTP multi-range download!
                directResolvedByItem.forEach { (itemId, httpUrl) ->
                    val orig = worker.activeItems.remove(itemId) ?: return@forEach
                    dao.upsertDownload(orig.copy(streamUrl = httpUrl, updatedAt = System.currentTimeMillis()))
                }
                activeSwarmWorkers.remove(hash)
                reconcileQueue()
                return
            }

            val prefs = preferencesManager.preferencesFlow.first()
            val netProfile = NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
            val sm = ensureBulkSessionStarted(netProfile)
            val workDir = File(storageManager.getStagingRoot(), "swarm_${hash.take(16)}").apply { mkdirs() }
            worker.workDir = workDir

            val sources = firstSample.sourcesJoined.lines().filter { it.isNotBlank() }
            val magnet = buildRichMagnet(hash, firstSample.magnetUrl, firstSample.mediaTitle, sources)

            // Emit initial connecting status for all items in this swarm
            worker.activeItems.values.forEach { item ->
                liveMetricsMap[item.id] = LiveDownloadMetrics(
                    id = item.id,
                    downloadedBytes = item.downloadedBytes,
                    totalBytes = item.totalBytes,
                    speedBps = 0L,
                    seeds = 0,
                    peers = 0,
                    status = DownloadStatus.DOWNLOADING,
                    isSharedSwarm = worker.activeItems.size > 1
                )
            }
            refreshTelemetrySnapshot()

            // Check free space before downloading large torrent episodes
            val freeBytes = storageManager.getAvailableStagingBytes()
            if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                failSwarmItems(worker, "مساحة التخزين غير كافية على الجهاز. يرجى تحرير بعض المساحة ثم المحاولة.")
                return
            }

            // ZERO-PEER-DROP TURBO METADATA & HANDLE ACQUISITION:
            // 1) Instant 0ms reuse if TorrentStreamingEngine already cached TorrentInfo during probing!
            // 2) Otherwise add magnet directly with DEFAULT_DONT_DOWNLOAD so EVERY connected peer stays alive!
            val sha1 = runCatching { Sha1Hash.parseHex(hash) }.getOrNull()
            val cachedTi = cachedTorrentInfoProvider(hash)
            val existingHandle = synchronized(sessionLock) {
                sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
            }

            val validHandle: TorrentHandle
            val ti: TorrentInfo

            if (existingHandle != null && runCatching { existingHandle.status().hasMetadata() }.getOrDefault(false)) {
                validHandle = existingHandle
                ti = cachedTi ?: validHandle.torrentFile()
            } else if (cachedTi != null) {
                synchronized(sessionLock) {
                    sm.download(cachedTi, workDir)
                }
                var handle: TorrentHandle? = null
                repeat(35) {
                    handle = runCatching { sm.find(cachedTi.infoHash()) }.getOrNull()
                    if (handle != null && handle!!.isValid) return@repeat
                    delay(60L)
                }
                validHandle = handle ?: error("تعذر تهيئة جلسة التورنت لهذا الرابط.")
                ti = cachedTi
                getAllTrackers(sources).forEach { tr -> runCatching { validHandle.addTracker(AnnounceEntry(tr)) } }
                runCatching {
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }
            } else {
                synchronized(sessionLock) {
                    sm.download(magnet, workDir, TorrentFlags.DEFAULT_DONT_DOWNLOAD)
                }
                var handle: TorrentHandle? = null
                repeat(50) {
                    handle = sha1?.let { runCatching { sm.find(it) }.getOrNull() }
                    if (handle != null && handle!!.isValid) return@repeat
                    delay(60L)
                }
                validHandle = handle ?: error("تعذر تهيئة جلسة التورنت لهذا الرابط.")
                getAllTrackers(sources).forEach { tr -> runCatching { validHandle.addTracker(AnnounceEntry(tr)) } }
                runCatching {
                    validHandle.resume()
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }

                val metaDeadline = System.currentTimeMillis() + 28_000L
                var resolvedTi: TorrentInfo? = null
                var reannounced = false
                while (scope.isActive && System.currentTimeMillis() < metaDeadline && validHandle.isValid) {
                    val st = runCatching { validHandle.status() }.getOrNull()
                    if (st != null && st.hasMetadata()) {
                        resolvedTi = runCatching { validHandle.torrentFile() }.getOrNull()
                        if (resolvedTi != null && resolvedTi.isValid) break
                    }
                    if (!reannounced && System.currentTimeMillis() > metaDeadline - 22_000L) {
                        reannounced = true
                        runCatching {
                            validHandle.forceReannounce()
                            validHandle.forceDHTAnnounce()
                        }
                    }
                    delay(120L)
                }
                if (resolvedTi == null || !resolvedTi.isValid) {
                    failSwarmItems(worker, "لم يتم العثور على مصادر (Seeds) كافية للتنزيل.")
                    return
                }
                ti = resolvedTi
            }

            val numPieces = ti.numPieces()
            val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
            val fileMetas = extractCachedFileMetas(ti, pieceLen, numPieces)
            val numFiles = fileMetas.size
            if (numFiles <= 0 || numPieces <= 0) {
                failSwarmItems(worker, "ملف التورنت لا يحتوي على ملفات صالحة.")
                return
            }
            worker.torrentInfo = ti
            worker.handle = validHandle

            // Force non-sequential rarest-first parallel downloading across ALL pieces of every active episode!
            runCatching { validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) }

            // Bulk rarest-first parallel mode with anti-95%-stall End-Game watchdog & crash-proof piece tracking
            val prevFileBytes = HashMap<String, Long>()
            var lastDbFlushMs = 0L
            var lastPrioritySignature = ""
            var lastReannounceMs = System.currentTimeMillis()
            var lastEndGameBoostMs = 0L
            var lowSpeedTicks = 0

            while (scope.isActive && worker.activeItems.isNotEmpty() && validHandle.isValid) {
                val activeSnapshot = worker.activeItems.values.toList()
                val resolvedFileMetaMap = HashMap<String, CachedTorrentFileMeta>()
                for (item in activeSnapshot) {
                    val idx = pickTargetVideoFileIndexFromMeta(fileMetas, item.fileIdx)
                    resolvedFileMetaMap[item.id] = fileMetas[idx]
                }

                // Atomically update file priorities whenever the active file set changes
                val activeIdxSet = resolvedFileMetaMap.values.map { it.fileIdx }.toSet()
                val sig = activeIdxSet.sorted().joinToString(",")
                if (sig != lastPrioritySignature) {
                    lastPrioritySignature = sig
                    val prios = Array(numFiles) { idx ->
                        if (idx in activeIdxSet) Priority.TOP_PRIORITY else Priority.IGNORE
                    }
                    runCatching {
                        validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        validHandle.prioritizeFiles(prios)
                        validHandle.resume()
                    }
                }

                val isOnline = networkAvailable.get()
                val status = runCatching { validHandle.status() }.getOrNull()
                val swarmSpeed = if (isOnline) status?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L else 0L
                val seeds = if (isOnline) status?.numSeeds()?.coerceAtLeast(0) ?: 0 else 0
                val peers = if (isOnline) status?.numPeers()?.coerceAtLeast(0) ?: 0 else 0
                val totalWantedDone = status?.totalWantedDone()?.coerceAtLeast(0L) ?: 0L

                val nowMs = System.currentTimeMillis()
                if (isOnline && swarmSpeed < 32_768L) {
                    lowSpeedTicks++
                    if (lowSpeedTicks >= 14 && nowMs - lastReannounceMs > 15_000L) {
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
                val perItemMissingPieces = HashMap<String, List<Int>>()

                // Crash-proof per-file progress computed solely via havePiece(p) + status.totalWantedDone()
                for (item in activeSnapshot) {
                    val meta = resolvedFileMetaMap[item.id] ?: continue
                    val fileSize = meta.fileSize.coerceAtLeast(1L)
                    val totalPiecesInFile = (meta.lastPiece - meta.firstPiece + 1).coerceAtLeast(1)
                    var completedPieces = 0
                    val missing = ArrayList<Int>(32)
                    for (p in meta.firstPiece..meta.lastPiece) {
                        if (validHandle.havePiece(p)) {
                            completedPieces++
                        } else if (missing.size < 40) {
                            missing.add(p)
                        }
                    }
                    val allPiecesComplete = completedPieces >= totalPiecesInFile
                    val pieceBytes = if (allPiecesComplete) {
                        fileSize
                    } else {
                        ((completedPieces.toLong() * fileSize) / totalPiecesInFile.toLong())
                            .coerceIn(0L, (fileSize - 1L).coerceAtLeast(0L))
                    }
                    // For single-file swarms, blend live partial-piece bytes from totalWantedDone so progress
                    // ticks smoothly from 0% -> 1% even before the very first full piece completes!
                    val effectiveBytes = if (!allPiecesComplete && activeSnapshot.size == 1 && totalWantedDone > pieceBytes) {
                        totalWantedDone.coerceIn(pieceBytes, (fileSize - 1L).coerceAtLeast(0L))
                    } else {
                        pieceBytes
                    }

                    perItemBytes[item.id] = effectiveBytes
                    perItemComplete[item.id] = allPiecesComplete
                    perItemMissingPieces[item.id] = missing

                    val prev = prevFileBytes[item.id] ?: effectiveBytes
                    val delta = (effectiveBytes - prev).coerceAtLeast(0L)
                    prevFileBytes[item.id] = effectiveBytes
                    perItemDelta[item.id] = delta
                    totalDeltaSum += delta
                }

                // Anti-95%-Stall End-Game Watchdog:
                // Whenever any active episode reaches >= 85% (or <= 32 missing pieces) or speed drops,
                // escalate tail pieces with TOP_PRIORITY + tight deadlines so libtorrent aggressively
                // requests remaining blocks from ALL fast peers in parallel and breaks through 95% stalls!
                if (isOnline && nowMs - lastEndGameBoostMs >= 5_000L) {
                    var boostedAny = false
                    for (item in activeSnapshot) {
                        val meta = resolvedFileMetaMap[item.id] ?: continue
                        val fileSize = meta.fileSize.coerceAtLeast(1L)
                        val done = perItemBytes[item.id] ?: 0L
                        val pct = ((done * 100L) / fileSize).toInt()
                        val missing = perItemMissingPieces[item.id].orEmpty()
                        if (missing.isNotEmpty() && (pct >= 85 || missing.size <= 32 || lowSpeedTicks >= 8)) {
                            boostedAny = true
                            missing.take(24).forEachIndexed { idx, pieceIdx ->
                                runCatching {
                                    validHandle.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                                    validHandle.setPieceDeadline(pieceIdx, 350 + (idx * 55))
                                }
                            }
                        }
                    }
                    if (boostedAny) {
                        lastEndGameBoostMs = nowMs
                        if (nowMs - lastReannounceMs > 18_000L) {
                            lastReannounceMs = nowMs
                            runCatching {
                                validHandle.forceReannounce()
                                validHandle.forceDHTAnnounce()
                            }
                        }
                    }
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
                        isWaitingForNetwork = !isOnline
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

                    // Individual file finished -> flush libtorrent cache & verify full disk size BEFORE export!
                    if (readyToExport && exportingIds.add(item.id)) {
                        // Mark EXPORTING synchronously in DB before removing from activeItems so cleanup never races
                        dao.updateDownloadStatus(item.id, DownloadStatus.EXPORTING, null)
                        runCatching { validHandle.flushCache() }
                        worker.activeItems.remove(item.id)
                        val job = scope.launch {
                            try {
                                // Wait for libtorrent's async disk writer to flush every single cached block to disk
                                var stableChecks = 0
                                var lastLen = -1L
                                repeat(30) { attempt ->
                                    if (attempt == 4 || attempt == 12) {
                                        runCatching {
                                            if (validHandle.isValid) validHandle.flushCache()
                                        }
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
                                delay(250L)
                                exportCompletedDownload(
                                    item = item.copy(totalBytes = fileSize, downloadedBytes = fileSize),
                                    sourceDiskFile = sourceDiskFile,
                                    originalSourceFileName = meta.fileName,
                                    deleteSourceAfterExport = false // swarm cleanup cleans workDir once all done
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
                delay(700L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (scope.isActive && worker.activeItems.isNotEmpty()) {
                Log.e(TAG, "Shared swarm download failed for $hash", t)
                failSwarmItems(worker, t.localizedMessage ?: "تعذر إكمال تنزيل التورنت.")
            }
        } finally {
            withContext(NonCancellable) {
                // CRITICAL: Always wait for all active file exports from this workDir to finish
                // BEFORE removing the libtorrent handle or deleting the staging directory!
                exportJobs.forEach { job -> runCatching { job.join() } }
                if (worker.activeItems.isEmpty()) {
                    activeSwarmWorkers.remove(hash)
                    cleanupSwarmHandle(hash, worker)
                    scope.launch { reconcileQueue() }
                }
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
            if (handle != null && handle.isValid) {
                runCatching { bulkSessionManager?.remove(handle) }
            }
        }
        // Only delete staging folder if NO queued/paused/exporting items remain for this infoHash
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

    /**
     * Multi-Segment Dynamic Work-Stealing HTTP Downloader (2..16 parallel workers, default 8)
     * with automatic per-segment retries, network-drop recovery, instant export-only retry if
     * staging already finished, and resilient single-stream fallback when Range isn't advertised.
     */
    private suspend fun runHttpDownloadWorker(item: DownloadItemEntity) {
        val id = item.id
        try {
            val rawUrl = item.streamUrl
            require(rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                "رابط التنزيل المباشر غير صالح."
            }
            // Reuse cached post-302 direct CDN URL when already probed to skip redirect latency!
            val url = cachedCdnUrlProvider(rawUrl) ?: rawUrl

            val prefs = preferencesManager.preferencesFlow.first()
            val netProfile = NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
            val requestedSegments = netProfile.effectiveHttpSegments(prefs.httpDownloadSegments)

            val stagingDir = File(storageManager.getStagingRoot(), "http").apply { mkdirs() }
            val stagingFile = item.stagingPath?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(stagingDir, "${id.take(16)}.part")
            val sidecarFile = File("${stagingFile.absolutePath}.ranges")

            dao.updateDownloadStagingInfo(id, stagingFile.absolutePath, item.fileName)

            // Instant Export Recovery: if file already finished downloading in staging (e.g. previous run
            // failed ONLY during SAF folder export due to revoked permission), skip downloading & export!
            val alreadyCompleteInStaging = item.totalBytes > 0L &&
                segmentedHttpDownloader.isStagingAlreadyComplete(stagingFile, sidecarFile, item.totalBytes)

            if (!alreadyCompleteInStaging) {
                val freeBytes = storageManager.getAvailableStagingBytes()
                if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                    error("مساحة التخزين غير كافية على الجهاز. يرجى تحرير بعض المساحة ثم المحاولة.")
                }

                // Wait cleanly if offline before probing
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

                // Probe Content-Length & Range support
                var totalBytes = item.totalBytes.coerceAtLeast(0L)
                var supportsRange = false
                runCatching {
                    val headReq = Request.Builder()
                        .url(url)
                        .head()
                        .header("User-Agent", DOWNLOAD_UA)
                        .build()
                    okHttpClient.newCall(headReq).execute().use { resp ->
                        val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (len > 0L) totalBytes = len
                        val acceptRanges = resp.header("Accept-Ranges").orEmpty()
                        supportsRange = acceptRanges.contains("bytes", ignoreCase = true)
                    }
                }

                // If HEAD didn't reveal size/range, try a 1-byte range probe
                if (totalBytes <= 0L || !supportsRange) {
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
                                val contentRange = resp.header("Content-Range").orEmpty()
                                val parsedTotal = contentRange.substringAfter('/', "").toLongOrNull()
                                if (parsedTotal != null && parsedTotal > 0L) {
                                    totalBytes = parsedTotal
                                }
                            } else if (resp.isSuccessful) {
                                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                                if (len > 0L) totalBytes = len
                            }
                        }
                    }
                }

                if (totalBytes > 0L && freeBytes < (totalBytes - stagingFile.length()).coerceAtLeast(0L) + 64L * 1024L * 1024L) {
                    error("مساحة التخزين غير كافية لحجم هذا الملف (${totalBytes / (1024 * 1024)} MB).")
                }

                var lastDbSaveMs = 0L
                val onProgressUpdate: suspend (SegmentProgressSnapshot) -> Unit = { snap ->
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
                        isWaitingForNetwork = snap.isWaitingForNetwork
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

                if (supportsRange && totalBytes >= 4L * 1024L * 1024L) {
                    segmentedHttpDownloader.downloadMultiSegment(
                        url = url,
                        stagingFile = stagingFile,
                        sidecarFile = sidecarFile,
                        totalBytes = totalBytes,
                        requestedSegments = requestedSegments,
                        isNetworkAvailable = { networkAvailable.get() },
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

            // Export completed file to Downloads/Streamer/... or custom SAF folder
            if (exportingIds.add(id)) {
                try {
                    val exportedOk = exportCompletedDownload(
                        item = item.copy(totalBytes = stagingFile.length(), downloadedBytes = stagingFile.length()),
                        sourceDiskFile = stagingFile,
                        originalSourceFileName = item.fileName,
                        deleteSourceAfterExport = true
                    )
                    if (exportedOk) {
                        runCatching { sidecarFile.delete() }
                    }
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

            // Auto-download best Arabic (or user-preferred) subtitle right into the same folder!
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
            // Keep sourceDiskFile intact on export error so user can fix permission/space & retry instantly!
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

    /**
     * Automatically fetches and saves the best Arabic / preferred language subtitle
     * inside the EXACT same folder as the downloaded episode/movie.
     */
    private suspend fun autoDownloadBestSubtitle(
        item: DownloadItemEntity,
        preferredLang: String,
        customTreeUri: String
    ) {
        val lookupId = item.episodeId.ifBlank { item.mediaId }
        if (lookupId.isBlank()) return
        val tracks = runCatching { fetchSubtitlesProvider(item.mediaType, lookupId) }.getOrNull().orEmpty()
        if (tracks.isEmpty()) return

        // Strictly prefer Arabic (or the user's explicit preferred language) — NEVER fall back to
        // random unrelated languages (such as Indonesian) when no Arabic track is available!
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

        if (bestCandidates.isEmpty()) return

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

    /**
     * On-demand download of any additional subtitle into a downloaded item's exact folder.
     */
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

        if (makeDefault) {
            dao.clearDefaultSubtitlesForDownload(item.id)
        }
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
            isWaitingForNetwork = !networkAvailable.get()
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
            // Never crash if Android restricts background FGS launch; downloads proceed in-process.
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

    private fun ensureBulkSessionStarted(profile: AdaptiveNetworkProfile): SessionManager {
        synchronized(sessionLock) {
            val settings = SettingsPack().apply {
                connectionsLimit(profile.bulkDownloadMaxConnections)
                activeDownloads(8)
                activeLimit(14)
                downloadRateLimit(0)
                // Cap upload so mobile/ADSL TCP ACKs stay saturated at max download speed
                uploadRateLimit(256 * 1024)
                runCatching {
                    // Use ephemeral listen port so we NEVER collide with TorrentStreamingEngine's port 6881!
                    setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
                    setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
                    setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
                    setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                    setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                    // Critical multi-tracker & aggressive DHT flags for blazing-fast downloads!
                    setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                    setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                    setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false)
                    setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
                    setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
                    setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), true)
                    setString(
                        settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                        "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
                    )
                    setInteger(settings_pack.int_types.active_tracker_limit.swigValue(), 160)
                    setInteger(settings_pack.int_types.active_dht_limit.swigValue(), 88)
                    setInteger(settings_pack.int_types.active_lsd_limit.swigValue(), 60)
                    setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 3000)
                    setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 3000)
                    setInteger(settings_pack.int_types.connection_speed.swigValue(), profile.bulkDownloadConnectionSpeed)
                    setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 5)
                    setInteger(settings_pack.int_types.request_timeout.swigValue(), 10)
                    setInteger(settings_pack.int_types.peer_timeout.swigValue(), 18)
                    setInteger(settings_pack.int_types.whole_pieces_threshold.swigValue(), 10)
                    setInteger(
                        settings_pack.int_types.mixed_mode_algorithm.swigValue(),
                        settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue()
                    )
                }
            }
            val existing = bulkSessionManager
            if (existing != null && existing.isRunning) {
                runCatching { existing.applySettings(settings) }
                return existing
            }
            val sm = SessionManager()
            runCatching {
                sm.start(SessionParams(settings))
            }.onFailure {
                sm.start()
            }
            bulkSessionManager = sm
            return sm
        }
    }

    private fun extractCachedFileMetas(
        ti: TorrentInfo,
        pieceLen: Long,
        numPieces: Int
    ): List<CachedTorrentFileMeta> {
        val files = ti.files()
        val count = files.numFiles()
        val safePieces = numPieces.coerceAtLeast(1)
        val list = ArrayList<CachedTorrentFileMeta>(count.coerceAtLeast(0))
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
                CachedTorrentFileMeta(
                    fileIdx = i,
                    relPath = relPath,
                    fileName = File(relPath).name,
                    fileSize = size,
                    fileOffset = offset,
                    firstPiece = firstPiece,
                    lastPiece = lastPiece
                )
            )
        }
        return list
    }

    private fun pickTargetVideoFileIndexFromMeta(
        metas: List<CachedTorrentFileMeta>,
        requestedFileIdx: Int?
    ): Int {
        if (requestedFileIdx != null && requestedFileIdx in metas.indices) {
            return requestedFileIdx
        }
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

    private fun buildRichMagnet(
        infoHash: String,
        existingMagnet: String?,
        displayName: String,
        extraSources: List<String>
    ): String {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val encodedName = URLEncoder.encode(displayName.take(80), "UTF-8")
        val trackers = getAllTrackers(extraSources)
        val trackerParams = trackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return if (!existingMagnet.isNullOrBlank() && existingMagnet.startsWith("magnet:", ignoreCase = true)) {
            if (existingMagnet.contains("&tr=")) existingMagnet else "$existingMagnet$trackerParams"
        } else {
            "magnet:?xt=urn:btih:$cleanHash&dn=$encodedName$trackerParams"
        }
    }

    private fun getAllTrackers(extraSources: List<String>): List<String> {
        val fromSources = extraSources
            .filter { it.startsWith("tracker:", ignoreCase = true) }
            .map { it.substringAfter("tracker:") }
        return (fromSources + PUBLIC_TRACKERS).distinct()
    }

    companion object {
        private const val TAG = "DownloadManagerEngine"
        private const val MIN_FREE_STORAGE_BYTES = 150L * 1024L * 1024L
        private const val DOWNLOAD_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val PUBLIC_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker1.bt.moack.co.kr:80/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.bittor.pw:1337/announce",
            "udp://p4p.arenabg.com:1337/announce",
            "udp://tracker.cyberia.is:6969/announce",
            "http://tracker.openbittorrent.com:80/announce",
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.gbitt.info:443/announce"
        )
    }
}
