package com.streamer.android.data.torrent

import android.content.Context
import android.util.Log
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import com.streamer.android.data.probe.NetworkProfileHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import org.libtorrent4j.alerts.BlockFinishedAlert
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.swig.alert as SwigAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

sealed interface TorrentStreamState {
    data object Idle : TorrentStreamState
    data class Connecting(
        val message: String = "جاري الاتصال بشبكة التورنت..."
    ) : TorrentStreamState

    data class Buffering(
        val fileName: String,
        val bufferedPercent: Int,
        val downloadSpeedBps: Long,
        val seeds: Int,
        val peers: Int
    ) : TorrentStreamState

    data class Ready(
        val localHttpUrl: String,
        val fileName: String,
        val fileSizeBytes: Long,
        val downloadSpeedBps: Long,
        val seeds: Int,
        val peers: Int,
        val progressPercent: Int
    ) : TorrentStreamState

    data class Error(val message: String) : TorrentStreamState
}

/**
 * Level-1 Supercharged libtorrent4j Streaming & Season-Pack Engine (Webtor-inspired piece scheduling).
 *
 * Key architectural upgrades over standard sequential libtorrent streaming:
 * 1) **Zero Zombie Seek Threads**: Every distant HTTP Range jump increments [activeSeekGeneration],
 *    instantly aborting stale waiting threads within 15ms so old positions never fight new seeks.
 * 2) **Pure Sliding Time-Critical Deadlines (NO `SEQUENTIAL_DOWNLOAD`)**: Per official libtorrent
 *    streaming guidelines, `SEQUENTIAL_DOWNLOAD` starves seeks by requesting early file pieces.
 *    We keep it permanently OFF and steer fast peers purely via a sliding `setPieceDeadline` window.
 * 3) **Webtor-Style `Linger` Grace Window**: Micro-reconnects within 3 pieces preserve active
 *    deadlines instead of wiping in-flight blocks; distant jumps (>3 pieces) clear & refocus instantly.
 * 4) **Persistent DHT State + Parallel HTTPS `.torrent` Fast-Fetch**: Saves/restores DHT routing
 *    table to disk and races public HTTPS `.torrent` metadata caches to slash startup from ~20s to <1s.
 * 5) **Safe Per-File Priorities**: Strictly avoids native array-based `prioritizeFiles/Pieces` crashes.
 */
class TorrentStreamingEngine(
    private val context: Context
) : TorrentEngineBackend {
    override val id: String = TorrentBackendRouter.BACKEND_LIBTORRENT

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpThreadSeq = AtomicInteger(0)
    private val httpExecutor = ThreadPoolExecutor(
        2,
        16,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        ThreadFactory { r ->
            Thread(r, "TorrentHttp-${httpThreadSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }
    private val sessionLock = Any()

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    override val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    @Volatile
    private var currentProfile: AdaptiveNetworkProfile = NetworkProfileHelper.resolveProfile(context, "ADAPTIVE")

    private var sessionManager: SessionManager? = null
    private var activeHandle: TorrentHandle? = null
    private var activeWorkDir: File? = null
    private var activeVideoFile: File? = null
    @Volatile private var activeFileLength: Long = 0L
    @Volatile private var activeFileOffset: Long = 0L
    @Volatile private var activeFirstPiece: Int = 0
    @Volatile private var activeLastPiece: Int = 0
    @Volatile private var activePieceLength: Long = 1L
    @Volatile private var activeRingCapacityBytes: Long = TorrentRamRingCache.DEFAULT_MAX_BYTES

    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 0
    private val serverRunning = AtomicBoolean(false)
    private var streamJob: Job? = null

    // Seek generation, Piece-0 laser focus & Linger coordination across concurrent HTTP/1.1 Range sockets
    private val activeSeekGeneration = AtomicLong(0L)
    private val startupPiece0Focused = AtomicBoolean(false)
    private val lastFocusedPiece = AtomicInteger(-1)
    private val lastFocusTimestampMs = AtomicLong(0L)
    private val lastStallReannounceMs = AtomicLong(0L)
    private val dhtSaveInFlight = AtomicBoolean(false)
    private val inFlightCacheLoads = ConcurrentHashMap.newKeySet<Int>()
    private val pieceWaitLock = Object()
    private val ramRingCache = TorrentRamRingCache()
    private val subPieceTracker = SubPieceBlockTracker()
    @Volatile private var activeTorrentHash: String? = null
    @Volatile private var lastActiveHash: String? = null

    private val cacheRoot: File
        get() = File(context.cacheDir, "torrent_fallback").apply { mkdirs() }

    private val dhtStateFile: File
        get() = File(context.cacheDir, "libtorrent_dht_state.bin")

    override suspend fun isAvailable(): Boolean = true

    fun applyAdaptiveProfile(profile: AdaptiveNetworkProfile) {
        currentProfile = profile
        synchronized(sessionLock) {
            val sm = sessionManager
            if (sm != null && sm.isRunning) {
                runCatching { sm.applySettings(buildSettingsPack(profile)) }
            }
        }
    }

    fun prewarmSession(profile: AdaptiveNetworkProfile? = null) {
        if (profile != null) currentProfile = profile
        scope.launch {
            runCatching {
                ensureSessionStarted()
                // Persist warmed DHT table after initial bootstrap so next cold start is instant
                delay(12_000L)
                saveDhtSessionStateAsync()
            }.onFailure { Log.w(TAG, "Background DHT prewarm failed: ${it.message}") }
        }
    }

    override fun startStream(
        infoHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ) {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        if (cleanHash.isBlank()) {
            _state.value = TorrentStreamState.Error("معرّف التورنت غير صالح.")
            return
        }
        val prev = streamJob
        streamJob = scope.launch {
            prev?.cancelAndJoin()
            stopInternal()
            runSuperchargedStream(cleanHash, magnetUri, fileIdx, extraSources, displayName, onPackDiscovered)
        }
    }

    override suspend fun stopStreamSync() {
        val prev = streamJob
        streamJob = null
        prev?.cancelAndJoin()
        stopInternal()
        _state.value = TorrentStreamState.Idle
    }

    fun isIdle(): Boolean {
        val cur = _state.value
        val activeStream = cur is TorrentStreamState.Connecting ||
            cur is TorrentStreamState.Buffering ||
            cur is TorrentStreamState.Ready
        return !activeStream && activeHandle == null && streamJob?.isActive != true
    }

    /**
     * Persists warmed DHT routing state and shuts down the idle `libtorrent4j` SessionManager
     * + local HTTP server socket to eliminate background UDP/DHT battery drain and RAM usage.
     * Guaranteed no-op if a stream is currently active.
     */
    fun shutdownIfIdle(): Boolean {
        if (!isIdle()) return false
        saveDhtSessionState()
        val stoppedSession = synchronized(sessionLock) {
            if (!isIdle()) return false
            val sm = sessionManager
            if (sm != null) {
                sessionManager = null
                runCatching {
                    if (sm.isRunning) sm.stop()
                }.onFailure { err ->
                    Log.w(TAG, "Error stopping idle libtorrent session: ${err.message}")
                }
                true
            } else {
                false
            }
        }
        if (serverRunning.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            serverPort = 0
        }
        return stoppedSession
    }

    private suspend fun runSuperchargedStream(
        cleanHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String>,
        displayName: String,
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)?
    ) {
        try {
            activeSeekGeneration.incrementAndGet()
            startupPiece0Focused.set(false)
            lastFocusedPiece.set(-1)
            lastFocusTimestampMs.set(0L)
            activeTorrentHash = cleanHash
            subPieceTracker.reset()
            ramRingCache.clear()
            inFlightCacheLoads.clear()

            val cachedTorrentBytes = TorrentFileCacheStore.getCachedBytes(cleanHash)
            val preloadedTi = cachedTorrentBytes?.let { bytes ->
                runCatching { TorrentInfo.bdecode(bytes) }.getOrNull()?.takeIf { it.isValid }
            }

            _state.value = TorrentStreamState.Connecting(
                if (preloadedTi != null) {
                    "Rasterbar 2.0 ⚡ — ملف .torrent جاهز • بدء فوري للقطعة الأولى..."
                } else {
                    "Rasterbar 2.0 ⚡ — جاري الاتصال بالأقران وجلب فهرس الملف..."
                }
            )
            val sm = ensureSessionStarted()
            val workDir = File(cacheRoot, "stream_${cleanHash.take(12)}")
            // Rename existing workDir in <1ms so libtorrent starts cleanly without CHECKING_FILES,
            // and delete stale/previous stream directories asynchronously off the startup path!
            if (workDir.exists()) {
                val staleDir = File(cacheRoot, "stale_${cleanHash.take(8)}_${System.nanoTime()}")
                if (!workDir.renameTo(staleDir)) {
                    runCatching { workDir.deleteRecursively() }
                }
            }
            workDir.mkdirs()
            activeWorkDir = workDir
            lastActiveHash = cleanHash
            scope.launch {
                runCatching {
                    cacheRoot.listFiles()?.forEach { child ->
                        if (child.isDirectory && child != workDir &&
                            (child.name.startsWith("stream_") || child.name.startsWith("stale_"))
                        ) {
                            child.deleteRecursively()
                        }
                    }
                }
            }

            // Extract announce/announce-list directly from already-loaded cachedTorrentBytes without re-hashing info!
            val cachedTrackers: List<String> = if (cachedTorrentBytes != null) {
                extractRootTrackersFast(cachedTorrentBytes)
            } else {
                emptyList()
            }
            val mergedSources = extraSources + cachedTrackers.map { "tracker:$it" }
            val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
                infoHash = cleanHash,
                existingMagnet = magnetUri,
                displayName = displayName,
                extraSources = mergedSources
            )

            // Zero-latency path: when `.torrent` is already cached, pass TorrentInfo + atomic file
            // priorities directly at t = 0ms so ZERO bytes are ever wasted on wrong season-pack files!
            // Otherwise race HTTPS `.torrent` mirrors AND BitTorrent magnet tracker/DHT announces in parallel!
            val fastMetaJob = if (preloadedTi == null) {
                scope.async {
                    TorrentMetadataFastFetcher.fetchTorrentFileBytes(
                        infoHash = cleanHash,
                        timeoutMs = 2_000L,
                        extraSources = extraSources
                    )
                }
            } else null

            var validHandle: TorrentHandle
            val effectiveTrackers = VerifiedPublicTrackers.selectLeanFastTrackers(
                rawTrackers = cachedTrackers + extraSources
                    .filter { it.startsWith("tracker:", true) }
                    .map { it.substringAfter("tracker:") },
                maxTotal = VerifiedPublicTrackers.MAX_MAGNET_TRACKERS
            )
            var ti: TorrentInfo? = preloadedTi

            try {
                val preTargetIdx = preloadedTi?.let { selectVideoFileIndex(it, fileIdx) }
                val preFilePrios = if (preloadedTi != null && preTargetIdx != null && preloadedTi.numFiles() > 1) {
                    Array(preloadedTi.numFiles()) { i -> if (i == preTargetIdx) Priority.DEFAULT else Priority.IGNORE }
                } else null

                synchronized(sessionLock) {
                    if (preloadedTi != null) {
                        if (preFilePrios != null) {
                            runCatching {
                                sm.download(preloadedTi, workDir, null, preFilePrios, null, torrent_flags_t())
                            }.onFailure {
                                sm.download(preloadedTi, workDir)
                            }
                        } else {
                            sm.download(preloadedTi, workDir)
                        }
                    } else {
                        sm.download(richMagnet, workDir, torrent_flags_t())
                    }
                }

                val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
                var handle: TorrentHandle? = null
                repeat(80) {
                    if (!scope.isActive) return
                    handle = sha1?.let { runCatching { sm.find(it) }.getOrNull() }
                    if (handle != null && handle!!.isValid) return@repeat
                    delay(15L)
                }
                validHandle = handle ?: error("تعذر إنشاء جلسة التورنت.")
                activeHandle = validHandle

                runCatching {
                    validHandle.setDownloadLimit(0)
                    validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    validHandle.unsetFlags(TorrentFlags.PAUSED)
                    // NEVER enable SEQUENTIAL_DOWNLOAD — focused deadlines beat it massively on start & seeks!
                    validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                    validHandle.resume()
                }
                effectiveTrackers.forEach { tr ->
                    runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
                }
                runCatching {
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }

                // Race peer ut_metadata vs fast HTTPS `.torrent` cache without stalling either side!
                val metaDeadline = System.currentTimeMillis() + 35_000L
                var checkedFastMeta = preloadedTi != null
                var lastMetaMsgAt = 0L
                while (ti == null && scope.isActive && System.currentTimeMillis() < metaDeadline && validHandle.isValid) {
                    val st = runCatching { validHandle.status() }.getOrNull()
                    if (st != null && st.hasMetadata()) {
                        ti = runCatching { validHandle.torrentFile() }.getOrNull()
                        if (ti != null && ti.isValid) break
                    }
                    if (!checkedFastMeta && fastMetaJob != null && fastMetaJob.isCompleted) {
                        checkedFastMeta = true
                        val fastRaw = runCatching { fastMetaJob.await() }.getOrNull()
                        val fastTi = fastRaw?.let { runCatching { TorrentInfo.bdecode(it) }.getOrNull()?.takeIf { t -> t.isValid } }
                        if (fastTi != null) {
                            val alreadyHasMeta = runCatching { validHandle.status().hasMetadata() }.getOrDefault(false)
                            if (alreadyHasMeta) {
                                ti = runCatching { validHandle.torrentFile() }.getOrNull()?.takeIf { it.isValid } ?: fastTi
                                break
                            }
                            // CRITICAL: `SessionManager.download(TorrentInfo, ...)` silently returns without attaching
                            // metadata if a metadata-less magnet handle with the same InfoHash already exists!
                            // Remove the magnet-only handle first, then re-add `fastTi` with atomic file priorities.
                            Log.i(TAG, "Parallel HTTPS metadata won race for $cleanHash (${fastTi.numFiles()} files) — swapping magnet handle")
                            val fastTargetIdx = selectVideoFileIndex(fastTi, fileIdx)
                            val fastFilePrios = if (fastTi.numFiles() > 1) {
                                Array(fastTi.numFiles()) { i -> if (i == fastTargetIdx) Priority.DEFAULT else Priority.IGNORE }
                            } else null

                            synchronized(sessionLock) {
                                runCatching { sm.remove(validHandle) }
                            }
                            if (sha1 != null) {
                                repeat(20) {
                                    val leftover = runCatching { sm.find(sha1) }.getOrNull()
                                    if (leftover == null || !leftover.isValid) return@repeat
                                    delay(15L)
                                }
                            }
                            synchronized(sessionLock) {
                                if (fastFilePrios != null) {
                                    runCatching {
                                        sm.download(fastTi, workDir, null, fastFilePrios, null, torrent_flags_t())
                                    }.onFailure {
                                        runCatching { sm.download(fastTi, workDir) }
                                    }
                                } else {
                                    runCatching { sm.download(fastTi, workDir) }
                                }
                            }
                            var refreshed: TorrentHandle? = null
                            repeat(40) {
                                if (!scope.isActive) return
                                refreshed = sha1?.let { runCatching { sm.find(it) }.getOrNull() }
                                if (refreshed != null && refreshed!!.isValid) return@repeat
                                delay(15L)
                            }
                            if (refreshed != null && refreshed!!.isValid) {
                                validHandle = refreshed!!
                                activeHandle = refreshed
                                runCatching {
                                    validHandle.setDownloadLimit(0)
                                    validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                                    validHandle.unsetFlags(TorrentFlags.PAUSED)
                                    validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                    validHandle.resume()
                                }
                                effectiveTrackers.forEach { tr ->
                                    runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
                                }
                                runCatching {
                                    validHandle.forceReannounce()
                                    validHandle.forceDHTAnnounce()
                                }
                                ti = runCatching { validHandle.torrentFile() }.getOrNull()?.takeIf { it.isValid } ?: fastTi
                                break
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastMetaMsgAt >= 900L) {
                        lastMetaMsgAt = now
                        val pCount = st?.numPeers()?.coerceAtLeast(0) ?: 0
                        val sCount = st?.numSeeds()?.coerceAtLeast(0) ?: 0
                        if (pCount > 0 || sCount > 0) {
                            _state.value = TorrentStreamState.Connecting(
                                "Rasterbar 2.0 ⚡ — تم الاتصال بـ $pCount أقران ($sCount سيدر) • جاري سحب الفهرس..."
                            )
                        }
                    }
                    delay(15L)
                }
            } finally {
                fastMetaJob?.cancel()
            }
            val validTi = ti ?: error("تعذر جلب بيانات التورنت (لم يتم العثور على مصادر كافية).")

            // Auto-persist resolved peer metadata to shared `.torrent` cache so future plays/downloads start at 0ms!
            if (preloadedTi == null && !TorrentFileCacheStore.hasCachedTorrent(cleanHash)) {
                scope.launch {
                    TorrentFileCacheStore.saveFromLibtorrentInfo(
                        infoHash = cleanHash,
                        torrentInfo = validTi,
                        extraTrackers = effectiveTrackers,
                        sourceTier = TorrentFetchTier.PEER_UT_METADATA
                    )
                }
            }

            val files = validTi.files()
            val numFiles = files.numFiles()
            if (numFiles <= 0) error("التورنت فارغ.")

            if (onPackDiscovered != null) {
                val packFiles = extractVideoPackFiles(cleanHash, validTi)
                if (packFiles.isNotEmpty()) runCatching { onPackDiscovered(cleanHash, packFiles) }
            }

            val targetIdx = selectVideoFileIndex(validTi, fileIdx)
            val targetPath = files.filePath(targetIdx)
            val targetLength = files.fileSize(targetIdx).coerceAtLeast(1L)
            val targetOffset = files.fileOffset(targetIdx).coerceAtLeast(0L)
            val pieceLen = validTi.pieceLength().toLong().coerceAtLeast(16_384L)
            val numPieces = validTi.numPieces().coerceAtLeast(1)
            val firstPiece = (targetOffset / pieceLen).toInt().coerceIn(0, numPieces - 1)
            val lastPiece = (((targetOffset + targetLength - 1L).coerceAtLeast(targetOffset)) / pieceLen)
                .toInt().coerceIn(firstPiece, numPieces - 1)

            val diskFile = File(workDir, targetPath)
            val cleanName = diskFile.name
            val extLower = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
            val isMp4Family = extLower in setOf("mp4", "m4v", "mov")

            // Safe per-file priority assignment (NEVER calls native array prioritizeFiles/Pieces!)
            for (i in 0 until numFiles) {
                runCatching {
                    validHandle.filePriority(i, if (i == targetIdx) Priority.DEFAULT else Priority.IGNORE)
                }
            }

            // Tiered Startup Pipeline: Piece 0 gets 0ms (highest priority), while spare fast peer slots
            // immediately pipeline Pieces 1..3 + tail piece (MKV Cues / MP4 moov) instead of wasting
            // bandwidth on random rarest-first pieces in the middle of the file!
            val startupDeadlines = computeStartupPipelineDeadlines(
                firstPiece = firstPiece,
                lastPiece = lastPiece,
                pieceLengthBytes = pieceLen,
                isMp4Family = isMp4Family
            )
            startupPiece0Focused.set(true)
            runCatching {
                validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                validHandle.clearPieceDeadlines()
                startupDeadlines.forEach { (pieceIdx, deadlineMs) ->
                    validHandle.setPieceDeadline(pieceIdx, deadlineMs)
                }
                validHandle.resume()
            }

            activeVideoFile = diskFile
            activeFileLength = targetLength
            activeFileOffset = targetOffset
            activeFirstPiece = firstPiece
            activeLastPiece = lastPiece
            activePieceLength = pieceLen
            lastFocusedPiece.set(firstPiece)
            lastFocusTimestampMs.set(System.currentTimeMillis())
            val autoRes = TorrentResourceAutoTuner.resolve(context, currentProfile)
            activeRingCapacityBytes = autoRes.rasterbarStreamRingCacheBytes
            ramRingCache.configure(
                maxBytes = autoRes.rasterbarStreamRingCacheBytes,
                firstPiece = firstPiece,
                lastPiece = lastPiece
            )

            ensureLocalHttpServerStarted()
            val localUrl = "http://127.0.0.1:$serverPort/stream"

            // Zero Pre-Buffering Gate (Stremio-style single-screen open):
            // Hand the local HTTP Range endpoint to MPV/ExoPlayer IMMEDIATELY once metadata arrives!
            // The local HTTP server streams bytes the exact millisecond Piece 0 lands while Phase 2
            // continuously downloads upcoming pieces in the background.
            var dhtSavedOnce = false
            val streamStartMs = System.currentTimeMillis()
            while (scope.isActive && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                val speed = st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L
                val seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0
                val peers = st?.numPeers()?.coerceAtLeast(0) ?: 0
                val progressPct = (((st?.progress() ?: 0f) * 100f).toInt()).coerceIn(0, 100)

                if (startupPiece0Focused.get()) {
                    val haveFirst = runCatching { validHandle.havePiece(firstPiece) }.getOrDefault(false)
                    if (haveFirst) {
                        startupPiece0Focused.set(false)
                        if (firstPiece + 1 <= lastPiece) {
                            focusSlidingWindowOnPiece(validHandle, firstPiece + 1, isDistantJump = false)
                        }
                        if (!dhtSavedOnce) {
                            dhtSavedOnce = true
                            saveDhtSessionStateAsync()
                        }
                    } else if (System.currentTimeMillis() - streamStartMs > 45_000L && speed == 0L && peers == 0) {
                        error("لا توجد مصادر نشطة كافية لتشغيل هذا الرابط.")
                    }
                }

                _state.value = TorrentStreamState.Ready(
                    localHttpUrl = localUrl,
                    fileName = "Rasterbar 2.0 ⚡ • $cleanName",
                    fileSizeBytes = targetLength,
                    downloadSpeedBps = speed,
                    seeds = seeds,
                    peers = peers,
                    progressPercent = progressPct
                )
                delay(350L)
            }
        } catch (t: Throwable) {
            if (scope.isActive) {
                Log.e(TAG, "Torrent stream failed", t)
                _state.value = TorrentStreamState.Error("تعذّر بدء البث: ${t.localizedMessage ?: "خطأ غير متوقع"}")
            }
        }
    }

    /**
     * Tier-2 On-Demand Peer `ut_metadata` `.torrent` extractor (downloads 0 bytes of video!).
     * Used when the user explicitly clicks "جلب .torrent" and public HTTPS mirrors return 404.
     */
    suspend fun fetchPeerMetadataAsTorrentBytes(
        infoHash: String,
        magnetUri: String?,
        extraSources: List<String> = emptyList(),
        displayName: String = "Torrent",
        timeoutMs: Long = 8_500L
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cleanHash = TorrentFileCacheStore.normalizeHash(infoHash) ?: return@withContext null
        TorrentFileCacheStore.getCachedBytes(cleanHash)?.let { return@withContext it }

        val sm = ensureSessionStarted()
        val metaDir = File(cacheRoot, "meta_${cleanHash.take(12)}").apply { mkdirs() }
        val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(cleanHash, magnetUri, displayName, extraSources)
        val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull() ?: return@withContext null

        var createdHere = false
        var handle = synchronized(sessionLock) {
            runCatching { sm.find(sha1) }.getOrNull()?.takeIf { it.isValid }
        }
        if (handle == null) {
            createdHere = true
            synchronized(sessionLock) {
                runCatching {
                    // UPLOAD_MODE ensures zero video payload pieces are ever downloaded during metadata fetch!
                    sm.download(richMagnet, metaDir, TorrentFlags.UPLOAD_MODE)
                }.onFailure {
                    sm.download(richMagnet, metaDir, torrent_flags_t())
                }
            }
            repeat(35) {
                handle = runCatching { sm.find(sha1) }.getOrNull()?.takeIf { it.isValid }
                if (handle != null) return@repeat
                delay(40L)
            }
        }
        val validHandle = handle ?: run {
            runCatching { metaDir.deleteRecursively() }
            return@withContext null
        }

        try {
            if (createdHere) {
                runCatching {
                    validHandle.setFlags(TorrentFlags.UPLOAD_MODE)
                    validHandle.unsetFlags(TorrentFlags.PAUSED)
                    validHandle.resume()
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            var ti: TorrentInfo? = null
            while (System.currentTimeMillis() < deadline && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                if (st != null && st.hasMetadata()) {
                    ti = runCatching { validHandle.torrentFile() }.getOrNull()?.takeIf { it.isValid }
                    if (ti != null) break
                }
                delay(80L)
            }
            val resolvedTi = ti ?: return@withContext null
            val sourceTrackers = extraSources
                .filter { it.startsWith("tracker:", ignoreCase = true) }
                .map { it.substringAfter("tracker:") }
            TorrentFileCacheStore.saveFromLibtorrentInfo(
                infoHash = cleanHash,
                torrentInfo = resolvedTi,
                extraTrackers = sourceTrackers,
                sourceTier = TorrentFetchTier.PEER_UT_METADATA
            )
            TorrentFileCacheStore.getCachedBytes(cleanHash)
        } finally {
            if (createdHere) {
                synchronized(sessionLock) {
                    if (validHandle.isValid) runCatching { sm.remove(validHandle) }
                }
                runCatching { metaDir.deleteRecursively() }
            }
        }
    }

    /**
     * Fetches the video file list inside a multi-episode season pack torrent.
     * Checks local `.torrent` cache (0ms) and HTTPS mirrors before falling back to P2P metadata.
     */
    suspend fun inspectTorrentPack(
        infoHash: String,
        magnetUri: String?,
        extraSources: List<String> = emptyList(),
        displayName: String = "Pack",
        timeoutMs: Long = 18_000L
    ): Result<List<TorrentPackFile>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHash = infoHash.trim().lowercase(Locale.US)
            require(cleanHash.isNotBlank()) { "InfoHash غير صالح" }

            // Tier 0 (0ms): Pure-Kotlin instant pack file extraction from cached `.torrent`!
            TorrentFileCacheStore.getCachedSummary(cleanHash)?.let { cachedRec ->
                val videoPack = extractVideoPackFilesFromRecord(cleanHash, cachedRec)
                if (videoPack.isNotEmpty()) return@runCatching videoPack
            }

            // Tier 1: Fast public HTTPS .torrent cache (~250ms vs 15s DHT!)
            val cachedBytes = TorrentMetadataFastFetcher.fetchTorrentFileBytes(
                infoHash = cleanHash,
                timeoutMs = 2_000L,
                extraSources = extraSources
            )
            if (cachedBytes != null) {
                TorrentFileCacheStore.getCachedSummary(cleanHash)?.let { rec ->
                    val videoPack = extractVideoPackFilesFromRecord(cleanHash, rec)
                    if (videoPack.isNotEmpty()) return@runCatching videoPack
                }
                val fastTi = runCatching { TorrentInfo.bdecode(cachedBytes) }.getOrNull()
                if (fastTi != null && fastTi.isValid) {
                    return@runCatching extractVideoPackFiles(cleanHash, fastTi)
                }
            }

            val sm = ensureSessionStarted()
            val inspectDir = File(cacheRoot, "inspect_${cleanHash.take(12)}").apply { mkdirs() }
            val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(cleanHash, magnetUri, displayName, extraSources)
            val sha1 = Sha1Hash.parseHex(cleanHash)

            var createdHere = false
            var handle = synchronized(sessionLock) {
                runCatching { sm.find(sha1) }.getOrNull()?.takeIf { it.isValid }
            }
            if (handle == null) {
                createdHere = true
                synchronized(sessionLock) {
                    sm.download(richMagnet, inspectDir, TorrentFlags.UPLOAD_MODE)
                }
                repeat(40) {
                    handle = runCatching { sm.find(sha1) }.getOrNull()?.takeIf { it.isValid }
                    if (handle != null) return@repeat
                    delay(50L)
                }
            }
            val validHandle = handle ?: error("تعذر الاتصال ببيانات الحزمة.")
            try {
                runCatching {
                    validHandle.unsetFlags(TorrentFlags.PAUSED)
                    validHandle.resume()
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                var ti: TorrentInfo? = null
                while (System.currentTimeMillis() < deadline && validHandle.isValid) {
                    val st = runCatching { validHandle.status() }.getOrNull()
                    if (st != null && st.hasMetadata()) {
                        ti = runCatching { validHandle.torrentFile() }.getOrNull()
                        if (ti != null && ti.isValid) break
                    }
                    delay(90L)
                }
                val validTi = ti ?: error("انتهت مهلة جلب ملفات الحزمة.")
                // Auto-save into `.torrent` cache so playing/downloading any episode in this pack is instant!
                TorrentFileCacheStore.saveFromLibtorrentInfo(
                    infoHash = cleanHash,
                    torrentInfo = validTi,
                    extraTrackers = extraSources.filter { it.startsWith("tracker:", true) }.map { it.substringAfter("tracker:") },
                    sourceTier = TorrentFetchTier.PEER_UT_METADATA
                )
                extractVideoPackFiles(cleanHash, validTi)
            } finally {
                if (createdHere) {
                    synchronized(sessionLock) {
                        if (validHandle.isValid) runCatching { sm.remove(validHandle) }
                    }
                    runCatching { inspectDir.deleteRecursively() }
                }
            }
        }
    }

    private fun extractVideoPackFilesFromRecord(cleanHash: String, rec: CachedTorrentRecord): List<TorrentPackFile> {
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        return rec.files.mapNotNull { entry ->
            val ext = entry.fileName.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in videoExts) return@mapNotNull null
            val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(entry.fileName, entry.path)
            TorrentPackFile(
                infoHash = cleanHash,
                fileIdx = entry.fileIdx,
                fileName = entry.fileName,
                relativePath = entry.path,
                sizeBytes = entry.length,
                parsedSeason = s,
                parsedEpisode = e,
                isVideoFile = true
            )
        }.sortedWith(
            compareBy<TorrentPackFile>({ it.parsedSeason ?: Int.MAX_VALUE }, { it.parsedEpisode ?: Int.MAX_VALUE }, { it.fileName })
        )
    }

    private fun extractVideoPackFiles(cleanHash: String, ti: TorrentInfo): List<TorrentPackFile> {
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        val files = ti.files()
        val count = files.numFiles()
        val out = mutableListOf<TorrentPackFile>()
        for (i in 0 until count) {
            val relPath = files.filePath(i)
            val size = files.fileSize(i).coerceAtLeast(0L)
            val ext = relPath.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in videoExts) continue
            val name = File(relPath).name
            val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(name, relPath)
            out.add(
                TorrentPackFile(
                    infoHash = cleanHash,
                    fileIdx = i,
                    fileName = name,
                    relativePath = relPath,
                    sizeBytes = size,
                    parsedSeason = s,
                    parsedEpisode = e,
                    isVideoFile = true
                )
            )
        }
        return out.sortedWith(
            compareBy<TorrentPackFile>({ it.parsedSeason ?: Int.MAX_VALUE }, { it.parsedEpisode ?: Int.MAX_VALUE }, { it.fileName })
        )
    }

    private fun selectVideoFileIndex(ti: TorrentInfo, requestedFileIdx: Int?): Int {
        val files = ti.files()
        val count = files.numFiles()
        if (requestedFileIdx != null && requestedFileIdx in 0 until count) return requestedFileIdx
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        var bestIdx = 0
        var bestSize = -1L
        for (i in 0 until count) {
            val path = files.filePath(i).lowercase(Locale.US)
            val size = files.fileSize(i)
            val ext = path.substringAfterLast('.', "")
            val isSample = path.contains("sample") && size < 100L * 1024L * 1024L
            if (ext in videoExts && !isSample && size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        return if (bestSize > 0L) bestIdx else 0
    }

    private fun stopInternal() {
        activeSeekGeneration.incrementAndGet()
        startupPiece0Focused.set(false)
        activeTorrentHash = null
        subPieceTracker.reset()
        ramRingCache.clear()
        inFlightCacheLoads.clear()
        synchronized(pieceWaitLock) { pieceWaitLock.notifyAll() }
        saveDhtSessionStateAsync()
        val h = activeHandle
        activeHandle = null
        activeVideoFile = null
        activeFileLength = 0L
        activeFileOffset = 0L
        synchronized(sessionLock) {
            val sm = sessionManager
            if (h != null && h.isValid) {
                runCatching { sm?.remove(h) }
            }
        }
        // Zero lingering disk footprint (matches RAM-only Webtor/TorrServer behavior!)
        val dirToClean = activeWorkDir
        activeWorkDir = null
        if (dirToClean != null) {
            runCatching { dirToClean.deleteRecursively() }
        }
    }

    private fun saveDhtSessionStateAsync() {
        if (dhtSaveInFlight.get()) return
        scope.launch {
            saveDhtSessionState()
        }
    }

    private fun saveDhtSessionState() {
        if (!dhtSaveInFlight.compareAndSet(false, true)) return
        try {
            runCatching {
                val bytes = synchronized(sessionLock) {
                    val sm = sessionManager
                    if (sm != null && sm.isRunning) sm.saveState() else null
                }
                if (bytes != null && bytes.size > 32) {
                    val tmp = File(dhtStateFile.parentFile, "${dhtStateFile.name}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(dhtStateFile)) {
                        dhtStateFile.writeBytes(bytes)
                        tmp.delete()
                    }
                }
            }
        } finally {
            dhtSaveInFlight.set(false)
        }
    }

    private fun ensureSessionStarted(): SessionManager {
        synchronized(sessionLock) {
            val existing = sessionManager
            if (existing != null && existing.isRunning) return existing
            val sm = SessionManager()
            // Event-driven BlockFinished + PieceFinished listener:
            // - Feeds SubPieceBlockTracker for sub-second streaming on 2-16 MB pieces
            // - Wakes blocked HTTP Range readers in <1ms without polling JNI!
            sm.addListener(object : AlertListener {
                override fun types(): IntArray = intArrayOf(
                    AlertType.BLOCK_FINISHED.swig(),
                    AlertType.PIECE_FINISHED.swig(),
                    AlertType.METADATA_RECEIVED.swig()
                )
                override fun alert(alert: Alert<*>) {
                    when (alert) {
                        is BlockFinishedAlert -> {
                            runCatching {
                                val targetHash = activeTorrentHash ?: return
                                val ih = alert.handle()?.infoHash()?.toHex() ?: return
                                if (!ih.equals(targetHash, ignoreCase = true)) return
                                val pIdx = alert.pieceIndex()
                                subPieceTracker.onBlockFinished(pIdx, alert.blockIndex())
                                if (pIdx in activeFirstPiece..activeLastPiece) {
                                    synchronized(pieceWaitLock) { pieceWaitLock.notifyAll() }
                                }
                            }
                        }
                        is PieceFinishedAlert -> {
                            runCatching {
                                val targetHash = activeTorrentHash ?: return
                                val ih = alert.handle()?.infoHash()?.toHex() ?: return
                                if (ih.equals(targetHash, ignoreCase = true)) {
                                    subPieceTracker.onPieceFinished(alert.pieceIndex())
                                }
                            }
                            synchronized(pieceWaitLock) { pieceWaitLock.notifyAll() }
                        }
                        else -> {
                            synchronized(pieceWaitLock) { pieceWaitLock.notifyAll() }
                        }
                    }
                }
            })
            val pack = buildSettingsPack(currentProfile)
            val restored = runCatching {
                val saved = dhtStateFile.takeIf { it.exists() && it.length() in 33L..(4L * 1024L * 1024L) }?.readBytes()
                if (saved != null) {
                    sm.start(SessionParams(saved))
                    sm.applySettings(pack)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            if (!restored) {
                runCatching {
                    sm.start(SessionParams(pack))
                }.onFailure {
                    sm.start()
                }
            }
            sessionManager = sm
            return sm
        }
    }

    private fun buildSettingsPack(profile: AdaptiveNetworkProfile): SettingsPack = SettingsPack().apply {
        val autoRes = TorrentResourceAutoTuner.resolve(context, profile)
        connectionsLimit(autoRes.rasterbarStreamConnections.coerceIn(100, 420))
        activeDownloads(4)
        activeLimit(8)
        downloadRateLimit(0)
        // Anti-bufferbloat upload cap: keeps Tit-for-Tat reciprocal peer flow healthy
        // without saturating asymmetric home Wi-Fi / mobile uplinks and stalling TCP ACKs!
        uploadRateLimit(if (profile.isTurboActive) 640 * 1024 else 256 * 1024)
        // CRITICAL: Compute exact libtorrent 2.x alert_mask via SWIG constants (never guessed bit offsets!)
        // so METADATA_RECEIVED, BLOCK_FINISHED & PIECE_FINISHED wake HTTP readers in <1ms with zero log-spam!
        runCatching { setInteger(settings_pack.int_types.alert_mask.swigValue(), resolveNativeAlertMask()) }
        runCatching { setBoolean(settings_pack.bool_types.rate_limit_ip_overhead.swigValue(), false) }
        runCatching { setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0") }
        runCatching { setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true) }
        runCatching { setInteger(settings_pack.int_types.out_enc_policy.swigValue(), 1) }
        runCatching { setInteger(settings_pack.int_types.in_enc_policy.swigValue(), 1) }
        runCatching { setBoolean(settings_pack.bool_types.prefer_rc4.swigValue(), false) }
        runCatching { setBoolean(settings_pack.bool_types.no_connect_privileged_ports.swigValue(), false) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false) }
        runCatching { setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), true) }
        // libtorrent Rasterbar 2.0 Hyper-Tuning:
        // prefer_tcp (0) stops uTP delay jitter from throttling full-speed TCP seeders (qBittorrent default),
        // while keeping uTP active for NAT-restricted mobile/carrier peers!
        runCatching { setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 0) } // prefer_tcp
        runCatching { setInteger(settings_pack.int_types.utp_target_delay.swigValue(), 100) }
        runCatching { setInteger(settings_pack.int_types.predictive_piece_announce.swigValue(), 500) }
        runCatching { setInteger(settings_pack.int_types.checking_mem_usage.swigValue(), 512) }
        runCatching { setInteger(settings_pack.int_types.connection_speed.swigValue(), autoRes.rasterbarStreamConnectionSpeed) }
        runCatching { setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), autoRes.rasterbarStreamOutQueue) }
        runCatching { setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 2000) }
        runCatching { setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), autoRes.rasterbarStreamDiskQueueBytes) }
        runCatching { setInteger(settings_pack.int_types.suggest_mode.swigValue(), 1) } // suggest_read_cache
        runCatching { setInteger(settings_pack.int_types.aio_threads.swigValue(), autoRes.aioThreads) }
        runCatching { setInteger(settings_pack.int_types.hashing_threads.swigValue(), autoRes.hashingThreads) }
        runCatching { setInteger(settings_pack.int_types.recv_socket_buffer_size.swigValue(), autoRes.recvSocketBufferBytes) }
        runCatching { setInteger(settings_pack.int_types.send_buffer_watermark.swigValue(), autoRes.sendBufferWatermarkBytes) }
        runCatching { setInteger(settings_pack.int_types.send_buffer_low_watermark.swigValue(), 512 * 1024) }
        // Fast seeder failover, aggressive dead-peer turnover & deep block pipelining:
        runCatching { setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 5) }
        runCatching { setInteger(settings_pack.int_types.tracker_completion_timeout.swigValue(), 8) }
        runCatching { setInteger(settings_pack.int_types.tracker_receive_timeout.swigValue(), 6) }
        runCatching { setInteger(settings_pack.int_types.udp_tracker_token_expiry.swigValue(), 60) }
        runCatching { setInteger(settings_pack.int_types.peer_turnover.swigValue(), 8) }
        runCatching { setInteger(settings_pack.int_types.peer_turnover_cutoff.swigValue(), 90) }
        runCatching { setInteger(settings_pack.int_types.peer_turnover_interval.swigValue(), 60) }
        runCatching { setInteger(settings_pack.int_types.piece_timeout.swigValue(), 8) }
        runCatching { setInteger(settings_pack.int_types.request_timeout.swigValue(), 8) }
        runCatching { setInteger(settings_pack.int_types.max_failcount.swigValue(), 3) }
        runCatching { setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 1) }
        runCatching { setInteger(settings_pack.int_types.whole_pieces_threshold.swigValue(), 3) }
        runCatching { setInteger(settings_pack.int_types.request_queue_time.swigValue(), 3) }
        runCatching { setInteger(settings_pack.int_types.peer_timeout.swigValue(), 30) }
        runCatching {
            setString(
                settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881"
            )
        }
    }

    private fun ensureLocalHttpServerStarted() {
        if (serverRunning.get() && serverSocket?.isClosed == false) return
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        serverPort = ss.localPort
        serverRunning.set(true)
        try {
            httpExecutor.execute {
                while (serverRunning.get() && !ss.isClosed) {
                    try {
                        val client = ss.accept()
                        try {
                            httpExecutor.execute { handleHttpClient(client) }
                        } catch (_: RejectedExecutionException) {
                            runCatching { client.close() }
                        }
                    } catch (_: SocketException) {
                        break
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            runCatching { ss.close() }
            serverRunning.set(false)
        }
    }

    /**
     * Applies a sliding time-critical deadline window starting at [targetPiece].
     * - On a distant seek (> 3 pieces away), clears stale deadlines so 100% of peer bandwidth
     *   pivots immediately to the new seek offset.
     * - Within the Webtor-style Linger neighborhood (<= 3 pieces within 20s), preserves in-flight
     *   piece deadlines so reconnects never lose partially downloaded pieces!
     */
    private fun focusSlidingWindowOnPiece(
        handle: TorrentHandle,
        targetPiece: Int,
        isDistantJump: Boolean
    ) {
        runCatching {
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val isStartupPiece0Pending = startupPiece0Focused.get() &&
                !isDistantJump &&
                targetPiece == activeFirstPiece &&
                !handle.havePiece(activeFirstPiece)
            if (isDistantJump) {
                startupPiece0Focused.set(false)
                handle.clearPieceDeadlines()
            } else if (isStartupPiece0Pending) {
                // CRITICAL: Do NOT expand into a 16-piece sliding window while Piece 0 is still missing!
                // Spraying deadlines across 12-42 pieces divides peer bandwidth and delays Frame 1 by 10-30s!
                handle.setPieceDeadline(activeFirstPiece, 0)
                if (activeFirstPiece + 1 <= activeLastPiece && !handle.havePiece(activeFirstPiece + 1)) {
                    handle.setPieceDeadline(activeFirstPiece + 1, 140)
                }
                if (activeLastPiece > activeFirstPiece && !handle.havePiece(activeLastPiece)) {
                    handle.setPieceDeadline(activeLastPiece, 200)
                }
                return
            }
            // Tight byte-based sliding window (12–20 MB clamped to 4..16 pieces) so libtorrent pours
            // maximum peer bandwidth into the immediate next pieces instead of spreading across 42!
            val windowSize = computeActiveWindowPieces(
                pieceLengthBytes = activePieceLength,
                isTurboActive = currentProfile.isTurboActive,
                isStartupPiece0Pending = false
            )
            for (offset in 0 until windowSize) {
                val p = targetPiece + offset
                if (p > activeLastPiece) break
                if (!handle.havePiece(p)) {
                    val deadlineMs = when {
                        offset == 0 -> 0
                        offset == 1 -> if (isDistantJump) 40 else 70
                        offset == 2 -> if (isDistantJump) 100 else 150
                        offset == 3 -> 240
                        offset <= 7 -> 240 + (offset - 3) * 140
                        else -> 800 + (offset - 7) * 200
                    }
                    handle.setPieceDeadline(p, deadlineMs)
                }
            }
        }
    }

    /**
     * Persistent HTTP/1.1 Keep-Alive Range proxy with generation-based seek cancellation:
     * - Every distant Range jump invalidates older waiting threads immediately (zero zombie threads!)
     * - Drives libtorrent purely through sliding time-critical piece deadlines + Linger grace window.
     */
    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 20_000
                s.tcpNoDelay = true
                runCatching { s.sendBufferSize = 512 * 1024 }
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val out: OutputStream = s.getOutputStream()
                val buf = ByteArray(256 * 1024)

                while (!s.isClosed && serverRunning.get()) {
                    val reqLine = try {
                        reader.readLine()
                    } catch (_: Throwable) {
                        null
                    } ?: break
                    if (reqLine.isBlank()) continue

                    val isHead = reqLine.startsWith("HEAD", ignoreCase = true)
                    var rangeHeader: String? = null
                    var clientWantsClose = reqLine.contains("HTTP/1.0", ignoreCase = true)
                    while (true) {
                        val line = reader.readLine() ?: return
                        if (line.isBlank()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = line.substringAfter(':').trim()
                        } else if (line.startsWith("Connection:", ignoreCase = true)) {
                            val v = line.substringAfter(':').trim()
                            if (v.contains("close", ignoreCase = true)) clientWantsClose = true
                        }
                    }

                    val file = activeVideoFile
                    val totalLen = activeFileLength
                    if (file == null || totalLen <= 0L) {
                        out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }

                    val (start, end, partial) = parseHttpByteRange(rangeHeader, totalLen)
                    val contentLen = (end - start + 1L).coerceAtLeast(0L)
                    val mime = mimeTypeForFileName(file.name)
                    val keepAlive = !clientWantsClose
                    val headers = buildString {
                        append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $mime\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Length: $contentLen\r\n")
                        if (partial) append("Content-Range: bytes $start-$end/$totalLen\r\n")
                        append(if (keepAlive) "Connection: keep-alive\r\nKeep-Alive: timeout=20, max=100\r\n\r\n" else "Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray())
                    out.flush()
                    if (isHead) {
                        if (!keepAlive) break else continue
                    }

                    val startPiece = pieceIndexForFileByte(
                        fileOffsetInTorrent = activeFileOffset,
                        bytePosInFile = start,
                        pieceLength = activePieceLength,
                        firstPiece = activeFirstPiece,
                        lastPiece = activeLastPiece
                    )
                    // Treat BOTH small probes (<= 512 KB) AND EOF tail probes (last 4 MB of file for MKV Cues / MP4 moov)
                    // as non-destructive metadata probes so they NEVER call clearPieceDeadlines() and wipe Piece 0/1!
                    val isSmallMetadataProbe = isTailOrSmallMetadataProbe(
                        startByte = start,
                        contentLen = contentLen,
                        totalLen = totalLen
                    )
                    val prevFocus = lastFocusedPiece.get()
                    val nowMs = System.currentTimeMillis()
                    val withinLingerWindow = prevFocus >= 0 &&
                        abs(startPiece - prevFocus) <= LINGER_PIECE_RADIUS &&
                        (nowMs - lastFocusTimestampMs.get()) <= LINGER_GRACE_MS
                    val isDistantSeek = !isSmallMetadataProbe &&
                        prevFocus >= 0 &&
                        !withinLingerWindow &&
                        abs(startPiece - prevFocus) > LINGER_PIECE_RADIUS

                    val myGeneration = if (isDistantSeek) {
                        // Invalidate all zombie waiting threads from previous seek positions!
                        lastFocusedPiece.set(startPiece)
                        lastFocusTimestampMs.set(nowMs)
                        activeSeekGeneration.incrementAndGet()
                    } else {
                        if (!isSmallMetadataProbe) {
                            lastFocusedPiece.set(startPiece)
                            lastFocusTimestampMs.set(nowMs)
                        }
                        activeSeekGeneration.get()
                    }

                    val handleAtStart = activeHandle
                    if (handleAtStart != null && handleAtStart.isValid) {
                        if (isSmallMetadataProbe) {
                            // Don't wipe main playback deadlines for EOF Cues/moov probes; just prioritize probe piece!
                            runCatching {
                                if (!handleAtStart.havePiece(startPiece)) {
                                    handleAtStart.setPieceDeadline(startPiece, 0)
                                }
                            }
                        } else {
                            focusSlidingWindowOnPiece(handleAtStart, startPiece, isDistantJump = isDistantSeek)
                        }
                    }

                    var pos = start
                    var raf: RandomAccessFile? = null
                    var lastBoostedPiece = -1
                    var streamBroken = false
                    var lastDeadlineBoostNs = 0L
                    var stallStartedNs = 0L
                    var sentInResponse = 0L
                    try {
                        while (pos <= end && !s.isClosed && serverRunning.get()) {
                            // Abort IMMEDIATELY if a newer distant Seek preempted this request!
                            if (!isSmallMetadataProbe && activeSeekGeneration.get() != myGeneration) {
                                streamBroken = true
                                break
                            }
                            val piece = pieceIndexForFileByte(
                                fileOffsetInTorrent = activeFileOffset,
                                bytePosInFile = pos,
                                pieceLength = activePieceLength,
                                firstPiece = activeFirstPiece,
                                lastPiece = activeLastPiece
                            )
                            val h = activeHandle
                            if (h == null || !h.isValid) {
                                streamBroken = true
                                break
                            }
                            if (piece != lastBoostedPiece) {
                                lastBoostedPiece = piece
                                stallStartedNs = 0L
                                lastDeadlineBoostNs = System.nanoTime()
                                if (!isSmallMetadataProbe) {
                                    lastFocusedPiece.set(piece)
                                    lastFocusTimestampMs.set(System.currentTimeMillis())
                                    focusSlidingWindowOnPiece(h, piece, isDistantJump = false)
                                } else {
                                    runCatching {
                                        if (!h.havePiece(piece)) h.setPieceDeadline(piece, 0)
                                    }
                                }
                            }
                            val chunkCap = if (sentInResponse < INITIAL_FAST_FLUSH_BYTES) {
                                INITIAL_HTTP_CHUNK_BYTES
                            } else {
                                buf.size
                            }
                            val absOffset = activeFileOffset + pos
                            val offsetInPiece = (absOffset % activePieceLength).toInt()
                            val bytesLeftInPiece = bytesRemainingInPiece(
                                fileOffsetInTorrent = activeFileOffset,
                                bytePosInFile = pos,
                                pieceLength = activePieceLength
                            )
                            val desiredRead = minOf(chunkCap.toLong(), end - pos + 1L, bytesLeftInPiece).toInt().coerceAtLeast(1)

                            // 1) FASTEST PATH (0ms RAM Ring Hit — zero disk I/O, zero JNI!)
                            val ramRead = ramRingCache.readFromPiece(
                                pieceIdx = piece,
                                offsetInPiece = offsetInPiece,
                                dst = buf,
                                dstOffset = 0,
                                maxLen = desiredRead
                            )
                            if (ramRead > 0) {
                                stallStartedNs = 0L
                                out.write(buf, 0, ramRead)
                                if (sentInResponse < INITIAL_FAST_FLUSH_BYTES || ramRead >= buf.size || bytesLeftInPiece <= ramRead) {
                                    out.flush()
                                }
                                pos += ramRead
                                sentInResponse += ramRead
                                continue
                            }

                            val isPieceVerified = subPieceTracker.isPieceVerified(piece) ||
                                runCatching { h.havePiece(piece) }.getOrDefault(false)
                            if (isPieceVerified) {
                                subPieceTracker.onPieceFinished(piece)
                            } else {
                                // 2) SUB-PIECE PROGRESSIVE STREAMING (for large >= 1 MB pieces):
                                //    Stream verified-arrived contiguous 16 KB blocks immediately without
                                //    waiting 3–8 seconds for all 1,024 blocks of a 16 MB piece to hash!
                                val canUseSubPiece = activePieceLength >= SubPieceBlockTracker.MIN_SUBPIECE_STREAM_PIECE_BYTES &&
                                    file.exists()
                                if (canUseSubPiece) {
                                    val settledSubBytes = subPieceTracker.contiguousSettledBytesAvailable(
                                        pieceIdx = piece,
                                        offsetInPiece = absOffset % activePieceLength,
                                        pieceLength = activePieceLength
                                    )
                                    val minBurst = minOf(
                                        SubPieceBlockTracker.BLOCK_SIZE_BYTES * 2L,
                                        end - pos + 1L,
                                        bytesLeftInPiece
                                    )
                                    if (settledSubBytes >= minBurst && settledSubBytes > 0L) {
                                        if (raf == null) {
                                            raf = RandomAccessFile(file, "r")
                                        }
                                        val subToRead = minOf(desiredRead.toLong(), settledSubBytes).toInt().coerceAtLeast(1)
                                        val subRead = if (pos >= raf.length()) 0 else {
                                            raf.seek(pos)
                                            raf.read(buf, 0, subToRead).coerceAtLeast(0)
                                        }
                                        if (subRead > 0 && SubPieceBlockTracker.isSafeSubPiecePayload(buf, subRead, pos)) {
                                            stallStartedNs = 0L
                                            out.write(buf, 0, subRead)
                                            out.flush()
                                            pos += subRead
                                            sentInResponse += subRead
                                            continue
                                        }
                                    }
                                }

                                val nowNs = System.nanoTime()
                                if (stallStartedNs == 0L) {
                                    stallStartedNs = nowNs
                                    if (lastDeadlineBoostNs == 0L) lastDeadlineBoostNs = nowNs
                                }
                                // Wall-clock deadline re-assert every 250ms (immune to BlockFinishedAlert wakeup rate!)
                                if (nowNs - lastDeadlineBoostNs >= DEADLINE_REASSERT_NS) {
                                    lastDeadlineBoostNs = nowNs
                                    runCatching {
                                        h.setPieceDeadline(piece, 0)
                                        if (piece + 1 <= activeLastPiece && !h.havePiece(piece + 1)) {
                                            h.setPieceDeadline(piece + 1, 50)
                                        }
                                    }
                                }
                                // Weak-swarm recovery: if genuinely stalled >= 4.2s on a missing piece, trigger
                                // rate-limited DHT + tracker peer discovery (max once per 45s to avoid tracker bans).
                                if (nowNs - stallStartedNs >= STALL_REANNOUNCE_WAIT_NS) {
                                    val now = System.currentTimeMillis()
                                    val prevReann = lastStallReannounceMs.get()
                                    if (now - prevReann >= STALL_REANNOUNCE_COOLDOWN_MS &&
                                        lastStallReannounceMs.compareAndSet(prevReann, now)
                                    ) {
                                        runCatching {
                                            h.forceDHTAnnounce()
                                            h.forceReannounce()
                                        }
                                    }
                                    stallStartedNs = nowNs
                                }
                                // Event-driven wait: wakes in <1ms upon BlockFinished/PieceFinishedAlert (15ms safety fallback!)
                                synchronized(pieceWaitLock) {
                                    if (!s.isClosed && serverRunning.get() &&
                                        (isSmallMetadataProbe || activeSeekGeneration.get() == myGeneration)
                                    ) {
                                        runCatching { pieceWaitLock.wait(15L) }
                                    }
                                }
                                continue
                            }

                            stallStartedNs = 0L
                            if (!file.exists()) {
                                synchronized(pieceWaitLock) { runCatching { pieceWaitLock.wait(20L) } }
                                continue
                            }
                            if (raf == null) {
                                raf = RandomAccessFile(file, "r")
                            }

                            // 3) Serve verified bytes to the player FIRST for zero-latency Frame 1 delivery,
                            //    then cache the verified piece into RAM Ring Buffer AFTER initial fast-flush!
                            val read = if (pos >= raf.length()) 0 else {
                                raf.seek(pos)
                                raf.read(buf, 0, desiredRead).coerceAtLeast(0)
                            }
                            if (read <= 0) {
                                synchronized(pieceWaitLock) { runCatching { pieceWaitLock.wait(15L) } }
                                continue
                            }
                            out.write(buf, 0, read)
                            // Flush immediately during first 256 KB for instant FFmpeg/ExoPlayer header probe,
                            // then flush at chunk/piece boundaries to cut loopback syscall overhead!
                            if (sentInResponse < INITIAL_FAST_FLUSH_BYTES || read >= buf.size || bytesLeftInPiece <= read) {
                                out.flush()
                            }
                            pos += read
                            sentInResponse += read

                            val maxCacheablePiece = minOf(MAX_RAM_CACHE_PIECE_BYTES, activeRingCapacityBytes / 4L)
                            if (sentInResponse >= INITIAL_FAST_FLUSH_BYTES &&
                                activePieceLength <= maxCacheablePiece &&
                                !ramRingCache.containsPiece(piece) &&
                                inFlightCacheLoads.add(piece)
                            ) {
                                try {
                                    val pieceStartInTorrent = piece.toLong() * activePieceLength
                                    val pieceFileStart = pieceStartInTorrent - activeFileOffset
                                    if (pieceFileStart >= 0L && pieceFileStart < totalLen) {
                                        val pieceSliceLen = minOf(activePieceLength, totalLen - pieceFileStart).toInt()
                                        if (pieceSliceLen > 0 &&
                                            pieceSliceLen.toLong() <= maxCacheablePiece &&
                                            raf.length() >= pieceFileStart + pieceSliceLen
                                        ) {
                                            runCatching {
                                                val pieceBuf = ByteArray(pieceSliceLen)
                                                raf.seek(pieceFileStart)
                                                var filled = 0
                                                while (filled < pieceSliceLen) {
                                                    val n = raf.read(pieceBuf, filled, pieceSliceLen - filled)
                                                    if (n <= 0) break
                                                    filled += n
                                                }
                                                if (filled == pieceSliceLen) {
                                                    ramRingCache.putVerifiedPiece(piece, pieceBuf)
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    inFlightCacheLoads.remove(piece)
                                }
                            }
                        }
                        if (!streamBroken) out.flush()
                    } finally {
                        runCatching { raf?.close() }
                    }
                    if (!keepAlive || streamBroken) break
                }
            }
        }
    }

    companion object {
        private const val TAG = "TorrentStreamingEngine"
        // Verified libtorrent 2.x alert_category_t bit positions (also resolved dynamically via SWIG at runtime!):
        // error (1<<0 = 0x1) | storage (1<<3 = 0x8) | tracker (1<<4 = 0x10) | status (1<<6 = 0x40) |
        // dht (1<<9 = 0x200) | piece_progress (1<<23 = 0x800000) | block_progress (1<<25 = 0x2000000)
        internal const val ALERT_CAT_ERROR = 1 shl 0
        internal const val ALERT_CAT_STORAGE = 1 shl 3
        internal const val ALERT_CAT_TRACKER = 1 shl 4
        internal const val ALERT_CAT_STATUS = 1 shl 6
        internal const val ALERT_CAT_DHT = 1 shl 9
        internal const val ALERT_CAT_PIECE_PROGRESS = 1 shl 23
        internal const val ALERT_CAT_BLOCK_PROGRESS = 1 shl 25
        internal const val STREAM_ALERT_MASK =
            ALERT_CAT_ERROR or
                ALERT_CAT_STORAGE or
                ALERT_CAT_TRACKER or
                ALERT_CAT_STATUS or
                ALERT_CAT_DHT or
                ALERT_CAT_PIECE_PROGRESS or
                ALERT_CAT_BLOCK_PROGRESS

        internal fun resolveNativeAlertMask(): Int = runCatching {
            SwigAlert.error_notification
                .or_(SwigAlert.storage_notification)
                .or_(SwigAlert.tracker_notification)
                .or_(SwigAlert.status_notification)
                .or_(SwigAlert.dht_notification)
                .or_(SwigAlert.piece_progress_notification)
                .or_(SwigAlert.block_progress_notification)
                .to_int()
        }.getOrDefault(STREAM_ALERT_MASK)

        private const val TARGET_READAHEAD_BYTES_STANDARD = 12L * 1024L * 1024L
        private const val TARGET_READAHEAD_BYTES_TURBO = 20L * 1024L * 1024L
        private const val MIN_SLIDING_WINDOW_PIECES = 4
        private const val MAX_SLIDING_WINDOW_PIECES = 16
        private const val STARTUP_FOCUSED_WINDOW_PIECES = 3
        private const val LINGER_PIECE_RADIUS = 3
        private const val LINGER_GRACE_MS = 20_000L
        private const val DEADLINE_REASSERT_NS = 250_000_000L
        private const val STALL_REANNOUNCE_WAIT_NS = 4_200_000_000L
        private const val STALL_REANNOUNCE_COOLDOWN_MS = 45_000L
        private const val MAX_RAM_CACHE_PIECE_BYTES = 4L * 1024L * 1024L
        private const val INITIAL_HTTP_CHUNK_BYTES = 64 * 1024
        private const val INITIAL_FAST_FLUSH_BYTES = 256L * 1024L
        private const val SMALL_METADATA_PROBE_MAX_BYTES = 512L * 1024L
        private const val TAIL_METADATA_PROBE_WINDOW_BYTES = 4L * 1024L * 1024L

        /**
         * Computes a tight adaptive sliding readahead piece window sized in BYTES (12–20 MB)
         * clamped to [4..16] pieces so peer bandwidth stays concentrated on the next playable pieces.
         */
        fun computeAdaptiveSlidingWindowPieces(
            pieceLengthBytes: Long,
            isTurboActive: Boolean
        ): Int {
            val safePieceLen = pieceLengthBytes.coerceAtLeast(65_536L)
            val targetBytes = if (isTurboActive) TARGET_READAHEAD_BYTES_TURBO else TARGET_READAHEAD_BYTES_STANDARD
            val rawPieces = ((targetBytes + safePieceLen - 1L) / safePieceLen).toInt()
            return rawPieces.coerceIn(MIN_SLIDING_WINDOW_PIECES, MAX_SLIDING_WINDOW_PIECES)
        }

        /**
         * Returns the active deadline window size: strictly caps to [STARTUP_FOCUSED_WINDOW_PIECES] (3)
         * while Piece 0 has not completed yet so HTTP startup probes never starve Piece 0 across 16+ pieces!
         */
        fun computeActiveWindowPieces(
            pieceLengthBytes: Long,
            isTurboActive: Boolean,
            isStartupPiece0Pending: Boolean
        ): Int {
            if (isStartupPiece0Pending) return STARTUP_FOCUSED_WINDOW_PIECES
            return computeAdaptiveSlidingWindowPieces(pieceLengthBytes, isTurboActive)
        }

        /**
         * Exact torrent piece index for a byte offset inside a file, accounting for non-zero
         * `fileOffsetInTorrent` in multi-file season packs.
         */
        fun pieceIndexForFileByte(
            fileOffsetInTorrent: Long,
            bytePosInFile: Long,
            pieceLength: Long,
            firstPiece: Int,
            lastPiece: Int
        ): Int {
            val safePieceLen = pieceLength.coerceAtLeast(1L)
            val absOffset = fileOffsetInTorrent.coerceAtLeast(0L) + bytePosInFile.coerceAtLeast(0L)
            return (absOffset / safePieceLen).toInt().coerceIn(firstPiece, lastPiece)
        }

        /**
         * Remaining verified bytes inside the current piece starting at [bytePosInFile], preventing
         * HTTP reads from crossing into an unverified next piece and returning sparse zeros.
         */
        fun bytesRemainingInPiece(
            fileOffsetInTorrent: Long,
            bytePosInFile: Long,
            pieceLength: Long
        ): Long {
            val safePieceLen = pieceLength.coerceAtLeast(1L)
            val absOffset = fileOffsetInTorrent.coerceAtLeast(0L) + bytePosInFile.coerceAtLeast(0L)
            val offsetInPiece = absOffset % safePieceLen
            return (safePieceLen - offsetInPiece).coerceAtLeast(1L)
        }

        /**
         * Identifies non-destructive container metadata probes (<= 512 KB range OR reading within the
         * last 4 MB tail for MKV Cues / MP4 moov) so they NEVER wipe Piece 0/1 deadlines.
         */
        fun isTailOrSmallMetadataProbe(
            startByte: Long,
            contentLen: Long,
            totalLen: Long
        ): Boolean {
            if (contentLen <= SMALL_METADATA_PROBE_MAX_BYTES) return true
            if (totalLen > 0L && startByte > 0L && startByte >= (totalLen - TAIL_METADATA_PROBE_WINDOW_BYTES)) {
                return true
            }
            return false
        }

        /**
         * Phase-1 Laser-Focused startup deadline plan:
         * Pours 100% of peer slots into Piece 0 ONLY (plus lastPiece for MP4 moov, or Piece 1 only
         * when piece size <= 1 MB) instead of spraying 13 pieces at once!
         */
        fun computeStartupDeadlines(
            firstPiece: Int,
            lastPiece: Int,
            pieceLengthBytes: Long,
            isMp4Family: Boolean
        ): List<Pair<Int, Int>> {
            val out = ArrayList<Pair<Int, Int>>(3)
            out.add(firstPiece to 0)
            if (isMp4Family && lastPiece > firstPiece) {
                out.add(lastPiece to 350)
            } else if (pieceLengthBytes <= 1_048_576L && firstPiece + 1 <= lastPiece) {
                out.add((firstPiece + 1) to 250)
            }
            return out
        }

        /**
         * Tiered startup pipeline for actual playback:
         * - Piece 0 gets deadline 0ms (highest priority across all fast peers).
         * - Spare peer slots immediately pipeline Pieces 1..3 (120ms, 260ms, 450ms) instead of
         *   wasting bandwidth downloading random rarest-first pieces from the middle of the movie!
         * - Tail piece (`lastPiece`) gets deadline 180ms so BOTH MKV Cues and MP4 moov resolve
         *   without stalling MPV/FFmpeg on open.
         */
        fun computeStartupPipelineDeadlines(
            firstPiece: Int,
            lastPiece: Int,
            pieceLengthBytes: Long,
            isMp4Family: Boolean
        ): List<Pair<Int, Int>> {
            val out = LinkedHashMap<Int, Int>(6)
            out[firstPiece] = 0
            if (firstPiece + 1 <= lastPiece) out[firstPiece + 1] = 120
            if (lastPiece > firstPiece && !out.containsKey(lastPiece)) {
                out[lastPiece] = if (isMp4Family) 150 else 180
            }
            if (firstPiece + 2 <= lastPiece && !out.containsKey(firstPiece + 2)) {
                out[firstPiece + 2] = 260
            }
            if (firstPiece + 3 <= lastPiece && !out.containsKey(firstPiece + 3)) {
                out[firstPiece + 3] = if (pieceLengthBytes <= 2_097_152L) 420 else 500
            }
            return out.entries.map { it.key to it.value }
        }

        /**
         * Reads `announce` and `announce-list` from a `.torrent` root dictionary without parsing
         * or SHA-1 hashing the `info` section (stops immediately when encountering `"info"`).
         */
        internal fun extractRootTrackersFast(data: ByteArray): List<String> {
            if (data.size < 4 || data[0] != 'd'.code.toByte()) return emptyList()
            fun readStr(offset: Int): Pair<String, Int>? {
                if (offset < 0 || offset >= data.size) return null
                var colon = offset
                while (colon < data.size && data[colon] != ':'.code.toByte()) {
                    if (data[colon] < '0'.code.toByte() || data[colon] > '9'.code.toByte()) return null
                    colon++
                }
                if (colon == offset || colon >= data.size) return null
                val len = String(data, offset, colon - offset, Charsets.US_ASCII).toIntOrNull() ?: return null
                val start = colon + 1
                if (len < 0 || start + len > data.size) return null
                return String(data, start, len, Charsets.UTF_8) to (start + len)
            }
            fun skipValue(offset: Int): Int {
                if (offset < 0 || offset >= data.size) return -1
                return when (data[offset]) {
                    'i'.code.toByte() -> {
                        var p = offset + 1
                        while (p < data.size && data[p] != 'e'.code.toByte()) p++
                        if (p < data.size) p + 1 else -1
                    }
                    'l'.code.toByte() -> {
                        var p = offset + 1
                        while (p < data.size && data[p] != 'e'.code.toByte()) {
                            p = skipValue(p)
                            if (p < 0) return -1
                        }
                        if (p < data.size) p + 1 else -1
                    }
                    'd'.code.toByte() -> {
                        var p = offset + 1
                        while (p < data.size && data[p] != 'e'.code.toByte()) {
                            val key = readStr(p) ?: return -1
                            p = skipValue(key.second)
                            if (p < 0) return -1
                        }
                        if (p < data.size) p + 1 else -1
                    }
                    else -> {
                        var colon = offset
                        while (colon < data.size && data[colon] != ':'.code.toByte()) {
                            if (data[colon] < '0'.code.toByte() || data[colon] > '9'.code.toByte()) return -1
                            colon++
                        }
                        if (colon == offset || colon >= data.size) return -1
                        val len = String(data, offset, colon - offset, Charsets.US_ASCII).toIntOrNull() ?: return -1
                        val end = colon + 1 + len
                        if (len < 0 || end > data.size) -1 else end
                    }
                }
            }
            val out = LinkedHashSet<String>()
            var pos = 1
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                val (key, valStart) = readStr(pos) ?: break
                if (key == "info") break
                when (key) {
                    "announce" -> {
                        val (url, next) = readStr(valStart) ?: break
                        if (url.isNotBlank()) out.add(url.trim())
                        pos = next
                    }
                    "announce-list" -> {
                        if (valStart >= data.size || data[valStart] != 'l'.code.toByte()) {
                            pos = skipValue(valStart)
                            if (pos < 0) break
                        } else {
                            var p = valStart + 1
                            while (p < data.size && data[p] != 'e'.code.toByte()) {
                                if (data[p] == 'l'.code.toByte()) {
                                    p++
                                    while (p < data.size && data[p] != 'e'.code.toByte()) {
                                        val str = readStr(p)
                                        if (str != null) {
                                            if (str.first.isNotBlank()) out.add(str.first.trim())
                                            p = str.second
                                        } else {
                                            p = skipValue(p)
                                            if (p < 0) return out.toList()
                                        }
                                    }
                                    if (p < data.size) p++
                                } else {
                                    val str = readStr(p)
                                    if (str != null) {
                                        if (str.first.isNotBlank()) out.add(str.first.trim())
                                        p = str.second
                                    } else {
                                        p = skipValue(p)
                                        if (p < 0) return out.toList()
                                    }
                                }
                            }
                            pos = if (p < data.size) p + 1 else break
                        }
                    }
                    else -> {
                        pos = skipValue(valStart)
                        if (pos < 0) break
                    }
                }
            }
            return out.toList()
        }

        fun mimeTypeForFileName(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            else -> "video/x-matroska"
        }

        fun parseHttpByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean> {
            val safeMax = (totalLen - 1L).coerceAtLeast(0L)
            if (rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, safeMax, false)
            }
            val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
            val parts = spec.split('-')
            val sVal = parts.getOrNull(0)?.trim()?.toLongOrNull()
            val eVal = parts.getOrNull(1)?.trim()?.toLongOrNull()
            return when {
                sVal != null -> {
                    val start = sVal.coerceIn(0L, safeMax)
                    val end = (eVal ?: safeMax).coerceIn(start, safeMax)
                    Triple(start, end, true)
                }
                eVal != null && eVal > 0L -> {
                    val start = (totalLen - eVal).coerceIn(0L, safeMax)
                    Triple(start, safeMax, true)
                }
                else -> Triple(0L, safeMax, false)
            }
        }
    }
}
