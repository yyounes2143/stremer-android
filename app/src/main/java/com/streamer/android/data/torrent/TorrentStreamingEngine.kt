package com.streamer.android.data.torrent

import android.content.Context
import android.util.Log
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import com.streamer.android.data.probe.MediaContainerHeaderParser
import com.streamer.android.data.probe.NetworkProfileHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

sealed interface TorrentStreamState {
    data object Idle : TorrentStreamState
    data class Connecting(
        val message: String = "Connecting to BitTorrent swarm..."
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
 * High-speed embedded P2P BitTorrent sequential streaming engine powered by libtorrent4j
 * paired with an in-process HTTP/1.1 206 Partial Content server on 127.0.0.1.
 *
 * v3.1.0 Turbo Architecture:
 * - Warm Persistent DHT Session initialized at app startup so DHT routing tables are hot before Play.
 * - `announce_to_all_trackers=true`, `announce_to_all_tiers=true`, `use_dht_as_fallback=false`,
 *   `dht_aggressive_lookups=true`, `allow_multiple_connections_per_ip=true`, and 4 DHT bootstrap nodes.
 * - Zero-Peer-Drop Direct Magnet Add (`TorrentFlags.DEFAULT_DONT_DOWNLOAD` + `hasMetadata()`):
 *   NEVER drops connected peers between metadata fetch and piece downloading!
 * - Shared `TorrentInfo` cache + Warm-Handle Handoff Pool (`warmPool`):
 *   Top auto-probed P2P streams stay pre-warmed (Piece 0 on disk, paused at 0 B/s) for 1-2s Play start!
 * - Adaptive 2.2 MB pre-buffer + 40 MB focused lookahead sliding window + atomic piece priority swaps.
 */
class TorrentStreamingEngine(
    private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpExecutor = Executors.newCachedThreadPool()

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    private val sessionLock = Any()
    private val priorityLock = Any()

    @Volatile
    private var currentProfile: AdaptiveNetworkProfile = NetworkProfileHelper.resolveProfile(context, "ADAPTIVE")

    private var sessionManager: SessionManager? = null
    private var activeHandle: TorrentHandle? = null
    private var activeTorrentInfo: TorrentInfo? = null
    private var activeInfoHash: String? = null
    private var activeWorkDir: File? = null
    private var activeVideoFile: File? = null
    private var activeFileOffset: Long = 0L
    private var activeFileLength: Long = 0L
    private var activeFirstPiece: Int = 0
    private var activeLastPiece: Int = 0
    private var activePieceLength: Long = 1L

    private var lastWindowStartPiece: Int = -1
    private var lastWindowEndPiece: Int = -1
    private var lastReannounceMs: Long = 0L

    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 0
    private val serverRunning = AtomicBoolean(false)
    private val currentReadOffset = AtomicLong(0L)
    private val latestMainRequestId = AtomicLong(0L)
    private val fileSwitchEpoch = AtomicLong(0L)
    private var streamJob: Job? = null

    /** Shared in-memory TorrentInfo cache reused by streaming, probing, and DownloadManagerEngine! */
    private val torrentInfoCache = ConcurrentHashMap<String, TorrentInfo>()

    private data class WarmProbeEntry(
        val infoHash: String,
        val handle: TorrentHandle,
        val torrentInfo: TorrentInfo,
        val workDir: File,
        val fileIdx: Int,
        val piece0Ready: Boolean,
        val createdAtMs: Long
    )

    /** Keeps up to 2 freshly probed P2P handles parked (0 B/s paused, Piece 0 on disk) for instant Play! */
    private val warmPool = ConcurrentHashMap<String, WarmProbeEntry>()

    private val cacheRoot: File
        get() = File(context.cacheDir, "torrent_stream").apply { mkdirs() }

    /**
     * Pre-warms the libtorrent4j SessionManager and DHT routing table at app launch
     * so P2P probing & playback avoid the 4-10s cold DHT bootstrap penalty.
     */
    fun prewarmSession(profile: AdaptiveNetworkProfile) {
        currentProfile = profile
        scope.launch {
            runCatching {
                ensureSessionStarted()
                Log.d(TAG, "libtorrent4j DHT session pre-warmed (turbo=${profile.isTurboActive})")
            }.onFailure { err ->
                Log.w(TAG, "Prewarm session failed: ${err.message}")
            }
        }
    }

    /**
     * Dynamically updates live libtorrent4j session limits when network switches between Wi-Fi and cellular.
     */
    fun applyAdaptiveProfile(profile: AdaptiveNetworkProfile) {
        currentProfile = profile
        synchronized(sessionLock) {
            val sm = sessionManager
            if (sm != null && sm.isRunning) {
                runCatching { sm.applySettings(buildStreamingSettingsPack(profile)) }
            }
        }
    }

    fun getCachedTorrentInfo(infoHash: String): TorrentInfo? =
        torrentInfoCache[infoHash.trim().lowercase(Locale.US)]

    fun isHashWarmReady(infoHash: String): Boolean {
        val clean = infoHash.trim().lowercase(Locale.US)
        if (clean.isBlank()) return false
        if (activeInfoHash == clean && activeHandle?.isValid == true) return true
        val warm = warmPool[clean] ?: return false
        val expired = System.currentTimeMillis() - warm.createdAtMs > WARM_POOL_TTL_MS
        if (expired || !warm.handle.isValid) {
            evictWarmEntry(clean)
            return false
        }
        return warm.piece0Ready
    }

    fun clearWarmPool() {
        val keys = warmPool.keys.toList()
        keys.forEach { evictWarmEntry(it) }
    }

    private fun evictWarmEntry(cleanHash: String) {
        val entry = warmPool.remove(cleanHash) ?: return
        if (activeInfoHash == cleanHash && activeHandle == entry.handle) return
        synchronized(sessionLock) {
            if (entry.handle.isValid) {
                runCatching { sessionManager?.remove(entry.handle) }
            }
        }
        runCatching { entry.workDir.deleteRecursively() }
    }

    private fun evictExpiredWarmEntries() {
        val now = System.currentTimeMillis()
        warmPool.entries.toList().forEach { (hash, entry) ->
            if (!entry.handle.isValid || now - entry.createdAtMs > WARM_POOL_TTL_MS) {
                evictWarmEntry(hash)
            }
        }
    }

    private fun parkInWarmPool(
        cleanHash: String,
        handle: TorrentHandle,
        ti: TorrentInfo,
        workDir: File,
        fileIdx: Int,
        piece0Ready: Boolean
    ) {
        evictExpiredWarmEntries()
        // Never overwrite an active streaming handle
        if (activeInfoHash == cleanHash) return
        // Park cleanly at 0 B/s background traffic while retaining Piece 0 on disk + warm peer cache
        runCatching {
            val numPieces = ti.numPieces()
            if (numPieces > 0) {
                handle.clearPieceDeadlines()
                handle.prioritizePieces(Array(numPieces) { Priority.IGNORE })
            }
            handle.pause()
        }
        warmPool[cleanHash]?.let { old ->
            if (old.handle != handle) evictWarmEntry(cleanHash)
        }
        warmPool[cleanHash] = WarmProbeEntry(
            infoHash = cleanHash,
            handle = handle,
            torrentInfo = ti,
            workDir = workDir,
            fileIdx = fileIdx,
            piece0Ready = piece0Ready,
            createdAtMs = System.currentTimeMillis()
        )
        // Enforce strict max 2 warm handles to protect RAM & battery
        if (warmPool.size > MAX_WARM_POOL_SIZE) {
            val oldest = warmPool.values
                .filter { it.infoHash != cleanHash }
                .minByOrNull { it.createdAtMs }
            if (oldest != null) evictWarmEntry(oldest.infoHash)
        }
    }

    private data class DirectMagnetResult(
        val handle: TorrentHandle,
        val torrentInfo: TorrentInfo,
        val ownHandle: Boolean,
        val handshakeRttMs: Long,
        val effectiveWorkDir: File
    )

    /**
     * Zero-Peer-Drop magnet loader:
     * Adds magnet directly with `TorrentFlags.DEFAULT_DONT_DOWNLOAD` and waits for `hasMetadata()`,
     * keeping EVERY connected peer alive when transitioning into header probing or streaming!
     */
    private suspend fun addMagnetDirectAndAwaitMetadata(
        sm: SessionManager,
        cleanHash: String,
        magnetUri: String?,
        extraSources: List<String>,
        displayName: String,
        workDir: File,
        timeoutMs: Long
    ): DirectMagnetResult {
        val t0 = System.nanoTime()
        var firstPeerRttMs = -1L

        // 1) Reuse warm pool entry if still valid
        val warm = warmPool[cleanHash]
        if (warm != null && warm.handle.isValid) {
            runCatching { warm.handle.resume() }
            return DirectMagnetResult(
                handle = warm.handle,
                torrentInfo = warm.torrentInfo,
                ownHandle = false,
                handshakeRttMs = 25L,
                effectiveWorkDir = warm.workDir
            )
        }

        // 2) Reuse existing handle in SessionManager if already present
        val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
        val existing = sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
        if (existing != null) {
            val existingTi = torrentInfoCache[cleanHash]
                ?: runCatching { if (existing.status().hasMetadata()) existing.torrentFile() else null }.getOrNull()
            if (existingTi != null) {
                torrentInfoCache[cleanHash] = existingTi
                return DirectMagnetResult(
                    handle = existing,
                    torrentInfo = existingTi,
                    ownHandle = false,
                    handshakeRttMs = 35L,
                    effectiveWorkDir = if (activeInfoHash == cleanHash && activeWorkDir != null) activeWorkDir!! else workDir
                )
            }
        }

        // 3) If TorrentInfo is already cached in memory, add directly (0ms metadata!)
        val cachedTi = torrentInfoCache[cleanHash]
        if (cachedTi != null) {
            synchronized(sessionLock) {
                sm.download(cachedTi, workDir)
            }
            var h: TorrentHandle? = null
            repeat(30) {
                h = runCatching { sm.find(cachedTi.infoHash()) }.getOrNull()?.takeIf { it.isValid }
                if (h != null) return@repeat
                delay(50L)
            }
            val validH = h ?: error("تعذر تهيئة جلسة التورنت من الذاكرة المؤقتة.")
            getAllTrackers(extraSources).forEach { tr -> runCatching { validH.addTracker(AnnounceEntry(tr)) } }
            runCatching {
                validH.forceReannounce()
                validH.forceDHTAnnounce()
            }
            val rtt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            return DirectMagnetResult(
                handle = validH,
                torrentInfo = cachedTi,
                ownHandle = true,
                handshakeRttMs = rtt,
                effectiveWorkDir = workDir
            )
        }

        // 4) Zero-Peer-Drop Direct Magnet Add with DEFAULT_DONT_DOWNLOAD
        val fullMagnet = buildRichMagnet(cleanHash, magnetUri, displayName, extraSources)
        synchronized(sessionLock) {
            sm.download(fullMagnet, workDir, TorrentFlags.DEFAULT_DONT_DOWNLOAD)
        }

        var handle: TorrentHandle? = null
        val findDeadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < findDeadline) {
            val found = sha1?.let { runCatching { sm.find(it) }.getOrNull() }?.takeIf { it.isValid }
            if (found != null) {
                handle = found
                break
            }
            delay(50L)
        }

        val validHandle = handle ?: error("تعذر تسجيل رابط المغناطيس في جلسة التورنت.")
        getAllTrackers(extraSources).forEach { tr ->
            runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
        }
        runCatching {
            validHandle.resume()
            validHandle.forceReannounce()
            validHandle.forceDHTAnnounce()
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var reannouncedOnce = false
        while (System.currentTimeMillis() < deadline && validHandle.isValid) {
            val st = runCatching { validHandle.status() }.getOrNull()
            if (firstPeerRttMs < 0L && st != null && (st.numPeers() > 0 || st.numSeeds() > 0)) {
                firstPeerRttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            }
            if (st != null && st.hasMetadata()) {
                val ti = runCatching { validHandle.torrentFile() }.getOrNull()
                if (ti != null && ti.isValid) {
                    torrentInfoCache[cleanHash] = ti
                    val finalRtt = if (firstPeerRttMs > 0L) firstPeerRttMs else ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    return DirectMagnetResult(
                        handle = validHandle,
                        torrentInfo = ti,
                        ownHandle = true,
                        handshakeRttMs = finalRtt,
                        effectiveWorkDir = workDir
                    )
                }
            }
            if (!reannouncedOnce && System.currentTimeMillis() - (deadline - timeoutMs) > 4_000L) {
                reannouncedOnce = true
                runCatching {
                    validHandle.forceReannounce()
                    validHandle.forceDHTAnnounce()
                }
            }
            delay(100L)
        }

        // Cleanup handle on metadata timeout
        synchronized(sessionLock) {
            if (validHandle.isValid) runCatching { sm.remove(validHandle) }
        }
        error("تعذر جلب بيانات التورنت من الشبكة — السيدرز غير متصلين حالياً.")
    }

    /**
     * Metadata-only inspection of a torrent's video files (downloads 0 bytes of video).
     * Uses `torrentInfoCache` (0ms) or Zero-Peer-Drop direct magnet add!
     */
    suspend fun inspectTorrentPack(
        infoHash: String,
        magnetUri: String?,
        extraSources: List<String> = emptyList(),
        displayName: String = "pack"
    ): Result<List<TorrentPackFile>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHash = infoHash.trim().lowercase(Locale.US)
            val cached = activeTorrentInfo?.takeIf { activeInfoHash == cleanHash } ?: torrentInfoCache[cleanHash]
            if (cached != null) {
                return@runCatching extractVideoPackFiles(cleanHash, cached)
            }

            val sm = ensureSessionStarted()
            val metaDir = File(cacheRoot, "meta_${cleanHash.take(12)}_${System.currentTimeMillis() % 10000}").apply { mkdirs() }
            var ownedHandle: TorrentHandle? = null
            try {
                val res = addMagnetDirectAndAwaitMetadata(
                    sm = sm,
                    cleanHash = cleanHash,
                    magnetUri = magnetUri,
                    extraSources = extraSources,
                    displayName = displayName,
                    workDir = metaDir,
                    timeoutMs = 20_000L
                )
                if (res.ownHandle) ownedHandle = res.handle
                extractVideoPackFiles(cleanHash, res.torrentInfo)
            } finally {
                ownedHandle?.let { h ->
                    synchronized(sessionLock) {
                        if (h.isValid) runCatching { sm.remove(h) }
                    }
                }
                runCatching { metaDir.deleteRecursively() }
            }
        }
    }

    data class TorrentHeaderProbeBytes(
        val headBytes: ByteArray,
        val targetedBytes: ByteArray? = null,
        val clusterSampleBytes: ByteArray? = null,
        val sidecarSubtitleTracks: List<EmbeddedTrackInfo> = emptyList(),
        val containerHint: String? = null,
        val fileName: String = "",
        val fileSize: Long = -1L,
        val verifiedPeerCount: Int = 0,
        val verifiedSeedCount: Int = 0,
        val handshakeRttMs: Long = -1L,
        val probeSpeedBps: Long = 0L,
        val piece0Verified: Boolean = false,
        val isWarmReady: Boolean = false
    )

    /**
     * Zero-Peer-Drop Surgical P2P Container & Live-Speed Probe:
     * 1) Adds magnet directly with `DEFAULT_DONT_DOWNLOAD` (NEVER drops peers after metadata!).
     * 2) Immediately scans `TorrentInfo.files()` for sidecar `.srt`/`.ass`/`.vtt` files (0 video bytes!).
     * 3) Downloads Piece 0 (+ 1 piece if <512 KB), measuring real handshake RTT, live peers, and Piece-0 speed.
     * 4) Parses MKV/MP4 header live while peers are hot:
     *    - Follows chained `SeekHead` (depth 2) -> `Tracks`
     *    - Follows `mkvTracksRange` / `mp4MoovRange` / MP4 tail `moov`
     *    - Captures up to 256 KB of first MKV Cluster if any subtitle track is `und` or implicit `eng`!
     * 5) If `keepWarm = true`, parks the handle in `warmPool` (paused at 0 B/s with Piece 0 on disk)
     *    so clicking Play launches the video in 1-2 seconds!
     */
    suspend fun probeTorrentFileHeaderBytes(
        infoHash: String,
        fileIdx: Int?,
        magnetUri: String?,
        extraSources: List<String> = emptyList(),
        displayName: String = "probe",
        timeoutMs: Long = 16_000L,
        keepWarm: Boolean = false
    ): Result<TorrentHeaderProbeBytes> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHash = infoHash.trim().lowercase(Locale.US)
            val sm = ensureSessionStarted()
            evictExpiredWarmEntries()

            // Fast path A: already active stream or warm pool entry with head pieces on disk
            val warmEntry = warmPool[cleanHash]?.takeIf { it.handle.isValid }
            val fastHandle = when {
                activeInfoHash == cleanHash && activeHandle?.isValid == true -> activeHandle
                warmEntry != null -> warmEntry.handle
                else -> null
            }
            val fastTi = when {
                activeInfoHash == cleanHash && activeTorrentInfo != null -> activeTorrentInfo
                warmEntry != null -> warmEntry.torrentInfo
                else -> null
            }
            val fastWorkDir = when {
                activeInfoHash == cleanHash && activeWorkDir != null -> activeWorkDir
                warmEntry != null -> warmEntry.workDir
                else -> null
            }

            if (fastHandle != null && fastTi != null && fastWorkDir != null) {
                val chosenIdx = pickTargetVideoFileIndex(fastTi, fileIdx)
                val files = fastTi.files()
                val relPath = files.filePath(chosenIdx)
                val fileOffset = files.fileOffset(chosenIdx)
                val fileSize = files.fileSize(chosenIdx)
                val pieceLen = fastTi.pieceLength().toLong().coerceAtLeast(16_384L)
                val sidecars = extractSidecarSubtitlesForFile(fastTi, chosenIdx)
                val headPieces = computePiecesForFileRange(fileOffset, 0L, minOf(512 * 1024L, fileSize), pieceLen, fastTi.numPieces())
                val diskFile = File(fastWorkDir, relPath)
                if (headPieces.isNotEmpty() && headPieces.first().let { fastHandle.havePiece(it) } && diskFile.exists() && diskFile.length() >= 4096L) {
                    val avail = computeContiguousHeadBytes(fileOffset, pieceLen, headPieces, fastHandle, fileSize)
                    val head = readFileSlice(diskFile, 0L, minOf(512 * 1024L, avail, diskFile.length()).toInt())
                    val headCheck = MediaContainerHeaderParser.parseContainerHeader(head, fileSize, isTailChunk = false)
                    val st = runCatching { fastHandle.status() }.getOrNull()
                    val clusterBytes = extractLocalClusterSampleIfNeeded(diskFile, headCheck, fileSize)
                    if (headCheck.tracks != null) {
                        return@runCatching TorrentHeaderProbeBytes(
                            headBytes = head,
                            clusterSampleBytes = clusterBytes,
                            sidecarSubtitleTracks = sidecars,
                            containerHint = headCheck.containerHint,
                            fileName = File(relPath).name,
                            fileSize = fileSize,
                            verifiedPeerCount = st?.numPeers()?.coerceAtLeast(1) ?: 1,
                            verifiedSeedCount = st?.numSeeds()?.coerceAtLeast(0) ?: 0,
                            handshakeRttMs = 30L,
                            probeSpeedBps = st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L,
                            piece0Verified = true,
                            isWarmReady = true
                        )
                    }
                    val secRange = headCheck.mkvTracksRange ?: headCheck.mp4MoovRange
                    if (secRange != null) {
                        val secPieces = computePiecesForFileRange(fileOffset, secRange.start, secRange.length.toLong(), pieceLen, fastTi.numPieces())
                        if (secPieces.isNotEmpty() && secPieces.all { fastHandle.havePiece(it) } && diskFile.length() >= secRange.start + 64L) {
                            val secLen = minOf(secRange.length.toLong(), (fileSize - secRange.start).coerceAtLeast(0L)).toInt()
                            val targeted = readFileSlice(diskFile, secRange.start, secLen)
                            return@runCatching TorrentHeaderProbeBytes(
                                headBytes = head,
                                targetedBytes = targeted,
                                clusterSampleBytes = clusterBytes,
                                sidecarSubtitleTracks = sidecars,
                                containerHint = headCheck.containerHint,
                                fileName = File(relPath).name,
                                fileSize = fileSize,
                                verifiedPeerCount = st?.numPeers()?.coerceAtLeast(1) ?: 1,
                                verifiedSeedCount = st?.numSeeds()?.coerceAtLeast(0) ?: 0,
                                handshakeRttMs = 30L,
                                probeSpeedBps = st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L,
                                piece0Verified = true,
                                isWarmReady = true
                            )
                        }
                    }
                }
            }

            // Full Zero-Peer-Drop Direct Probe
            val probeDir = File(cacheRoot, "warm_${cleanHash.take(12)}_${System.currentTimeMillis() % 10000}").apply { mkdirs() }
            var tempHandle: TorrentHandle? = null
            var ownHandle = false
            var parkedInWarm = false

            try {
                val metaTimeout = (timeoutMs * 45L / 100L).coerceIn(5_500L, 10_000L)
                val direct = addMagnetDirectAndAwaitMetadata(
                    sm = sm,
                    cleanHash = cleanHash,
                    magnetUri = magnetUri,
                    extraSources = extraSources,
                    displayName = displayName,
                    workDir = probeDir,
                    timeoutMs = metaTimeout
                )
                val handle = direct.handle
                val ti = direct.torrentInfo
                tempHandle = handle
                ownHandle = direct.ownHandle

                val files = ti.files()
                val numFiles = files.numFiles()
                val numPieces = ti.numPieces()
                if (numFiles <= 0 || numPieces <= 0) error("ملف التورنت غير صالح.")

                val chosenIdx = pickTargetVideoFileIndex(ti, fileIdx)
                val relPath = files.filePath(chosenIdx)
                val fileOffset = files.fileOffset(chosenIdx)
                val fileSize = files.fileSize(chosenIdx)
                val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
                val sidecarTracks = extractSidecarSubtitlesForFile(ti, chosenIdx)

                val headTargetBytes = minOf(512 * 1024L, fileSize)
                val headPieces = computePiecesForFileRange(fileOffset, 0L, headTargetBytes, pieceLen, numPieces)
                    .take(2) // Fast micro-probe: Piece 0 (+ Piece 1 only if pieceLen < 512 KB)

                if (ownHandle) {
                    val filePrios = Array(numFiles) { idx -> if (idx == chosenIdx) Priority.DEFAULT else Priority.IGNORE }
                    handle.prioritizeFiles(filePrios)
                    val headSet = headPieces.toSet()
                    val piecePrios = Array(numPieces) { p ->
                        if (p in headSet) Priority.TOP_PRIORITY else Priority.IGNORE
                    }
                    handle.prioritizePieces(piecePrios)
                    headPieces.forEachIndexed { idx, p ->
                        runCatching { handle.setPieceDeadline(p, idx * 60) }
                    }
                    runCatching { handle.resume() }
                } else {
                    headPieces.forEachIndexed { idx, p ->
                        runCatching {
                            handle.piecePriority(p, Priority.TOP_PRIORITY)
                            handle.setPieceDeadline(p, idx * 60)
                        }
                    }
                    runCatching { handle.resume() }
                }

                val targetFile = File(direct.effectiveWorkDir, relPath)
                val pieceStartNs = System.nanoTime()
                val stage1Budget = (timeoutMs * 55L / 100L).coerceIn(5_500L, 12_000L)
                val stage1Deadline = System.currentTimeMillis() + stage1Budget
                var peakSpeedBps = 0L
                var maxPeersSeen = 0
                var maxSeedsSeen = 0

                while (System.currentTimeMillis() < stage1Deadline && handle.isValid) {
                    val st = runCatching { handle.status() }.getOrNull()
                    if (st != null) {
                        peakSpeedBps = maxOf(peakSpeedBps, st.downloadPayloadRate().toLong().coerceAtLeast(0L))
                        maxPeersSeen = maxOf(maxPeersSeen, st.numPeers().coerceAtLeast(0))
                        maxSeedsSeen = maxOf(maxSeedsSeen, st.numSeeds().coerceAtLeast(0))
                    }
                    if (headPieces.isNotEmpty() && headPieces.all { handle.havePiece(it) } &&
                        targetFile.exists() && targetFile.length() >= 4096L
                    ) {
                        break
                    }
                    // Even if piece 1 is still downloading, if Piece 0 >= 128 KB is ready and > 3.5s elapsed, check it!
                    if (headPieces.size > 1 && handle.havePiece(headPieces.first()) &&
                        targetFile.exists() && targetFile.length() >= 131_072L &&
                        System.currentTimeMillis() > stage1Deadline - 2_000L
                    ) {
                        break
                    }
                    delay(120L)
                }

                val piece0Ready = headPieces.firstOrNull()?.let { handle.havePiece(it) } == true &&
                    targetFile.exists() && targetFile.length() >= 1024L

                val pieceElapsedSec = ((System.nanoTime() - pieceStartNs).coerceAtLeast(50_000_000L)) / 1_000_000_000.0
                val peerInfoCount = runCatching { handle.peerInfo().size }.getOrDefault(0)
                val verifiedPeers = maxOf(maxPeersSeen, peerInfoCount)

                if (!piece0Ready) {
                    // If torrent had sidecar .srt/.ass files, return them cleanly instead of failing!
                    if (sidecarTracks.isNotEmpty()) {
                        return@runCatching TorrentHeaderProbeBytes(
                            headBytes = ByteArray(0),
                            sidecarSubtitleTracks = sidecarTracks,
                            fileName = File(relPath).name,
                            fileSize = fileSize,
                            verifiedPeerCount = verifiedPeers,
                            verifiedSeedCount = maxSeedsSeen,
                            handshakeRttMs = direct.handshakeRttMs,
                            probeSpeedBps = peakSpeedBps,
                            piece0Verified = false,
                            isWarmReady = false
                        )
                    }
                    error("انتهت مهلة قراءة رأس الملف — السيدرز بطيئون أو غير متصلين حالياً.")
                }

                val availableHeadBytes = computeContiguousHeadBytes(fileOffset, pieceLen, headPieces, handle, fileSize)
                val estimatedPieceSpeed = (availableHeadBytes.toDouble() / pieceElapsedSec).toLong().coerceAtLeast(0L)
                val finalSpeedBps = maxOf(peakSpeedBps, estimatedPieceSpeed)

                val readHeadLen = minOf(512 * 1024L, availableHeadBytes, targetFile.length()).toInt()
                val headBytes = readFileSlice(targetFile, 0L, readHeadLen)

                // Stage 2: Parse head RIGHT NOW while peers are hot!
                var headOutcome = MediaContainerHeaderParser.parseContainerHeader(
                    bytes = headBytes,
                    totalFileSize = fileSize,
                    isTailChunk = false
                )

                // Stage 2A: Chained Secondary MKV SeekHead (depth 2) if Tracks was referenced inside a secondary SeekHead
                var effectiveSecondaryRange = headOutcome.mkvTracksRange
                    ?: headOutcome.mp4MoovRange
                    ?: if (headOutcome.needsMp4TailMoov && fileSize > 262_144L) {
                        val tailLen = minOf(1_572_864L, fileSize).toInt()
                        MediaContainerHeaderParser.ByteRangeRequest(
                            start = (fileSize - tailLen).coerceAtLeast(0L),
                            length = tailLen
                        )
                    } else null

                if (headOutcome.tracks == null && effectiveSecondaryRange == null && headOutcome.chainedSeekHeadRange != null) {
                    val chainedRange = headOutcome.chainedSeekHeadRange!!
                    val chainedBytes = fetchRangeFromLiveHandle(
                        handle = handle,
                        targetFile = targetFile,
                        fileOffset = fileOffset,
                        fileSize = fileSize,
                        rangeStart = chainedRange.start,
                        rangeLen = chainedRange.length.toLong(),
                        pieceLen = pieceLen,
                        numPieces = numPieces,
                        budgetMs = 4_500L
                    )
                    if (chainedBytes != null && chainedBytes.size >= 16) {
                        val chainedParsed = MediaContainerHeaderParser.parseContainerHeader(chainedBytes, fileSize, isTailChunk = true)
                        if (chainedParsed.tracks != null) {
                            headOutcome = chainedParsed
                        } else if (chainedParsed.mkvTracksRange != null) {
                            effectiveSecondaryRange = chainedParsed.mkvTracksRange
                        }
                    }
                }

                // Stage 2B: Fetch targeted Tracks/moov slice if needed
                var targetedBytes: ByteArray? = null
                if (headOutcome.tracks == null && effectiveSecondaryRange != null && effectiveSecondaryRange.start < fileSize) {
                    targetedBytes = fetchRangeFromLiveHandle(
                        handle = handle,
                        targetFile = targetFile,
                        fileOffset = fileOffset,
                        fileSize = fileSize,
                        rangeStart = effectiveSecondaryRange.start,
                        rangeLen = effectiveSecondaryRange.length.toLong().coerceAtMost(2L * 1024L * 1024L),
                        pieceLen = pieceLen,
                        numPieces = numPieces,
                        budgetMs = 6_500L
                    )
                }

                // Stage 2C: If MKV has any `und` or implicit `eng` text subtitle track, grab Cluster sample
                val resolvedTracksForSniff = headOutcome.tracks
                    ?: targetedBytes?.let {
                        MediaContainerHeaderParser.parseTargetedSlice(
                            it,
                            headOutcome.containerHint,
                            headOutcome.durationSeconds
                        )
                    }
                val needsClusterSniff = resolvedTracksForSniff?.subtitleTracks?.any { sub ->
                    sub.trackNumber != null &&
                        (sub.languageCode == "und" || (!sub.isLanguageExplicit && sub.languageCode == "eng"))
                } == true

                var clusterSampleBytes: ByteArray? = null
                if (needsClusterSniff) {
                    val clusterOffset = headOutcome.firstClusterOffset
                    if (clusterOffset != null && clusterOffset < fileSize) {
                        // Fast check if already inside our downloaded Piece 0/1 on disk!
                        if (targetFile.length() > clusterOffset + 8192L &&
                            computePiecesForFileRange(fileOffset, clusterOffset, 64_000L, pieceLen, numPieces)
                                .firstOrNull()?.let { handle.havePiece(it) } == true
                        ) {
                            val len = minOf(262_144L, targetFile.length() - clusterOffset).toInt()
                            if (len > 1024) {
                                clusterSampleBytes = readFileSlice(targetFile, clusterOffset, len)
                            }
                        } else {
                            clusterSampleBytes = fetchRangeFromLiveHandle(
                                handle = handle,
                                targetFile = targetFile,
                                fileOffset = fileOffset,
                                fileSize = fileSize,
                                rangeStart = clusterOffset,
                                rangeLen = 262_144L,
                                pieceLen = pieceLen,
                                numPieces = numPieces,
                                budgetMs = 3_000L
                            )
                        }
                    } else if (headBytes.size >= 8192) {
                        clusterSampleBytes = headBytes
                    }
                }

                // Park top probed handle in warmPool for 1-2s instant Play!
                if (keepWarm && ownHandle && handle.isValid && piece0Ready) {
                    parkInWarmPool(
                        cleanHash = cleanHash,
                        handle = handle,
                        ti = ti,
                        workDir = probeDir,
                        fileIdx = chosenIdx,
                        piece0Ready = true
                    )
                    parkedInWarm = true
                }

                TorrentHeaderProbeBytes(
                    headBytes = headBytes,
                    targetedBytes = targetedBytes,
                    clusterSampleBytes = clusterSampleBytes,
                    sidecarSubtitleTracks = sidecarTracks,
                    containerHint = headOutcome.containerHint,
                    fileName = File(relPath).name,
                    fileSize = fileSize,
                    verifiedPeerCount = verifiedPeers,
                    verifiedSeedCount = maxSeedsSeen,
                    handshakeRttMs = direct.handshakeRttMs,
                    probeSpeedBps = finalSpeedBps,
                    piece0Verified = true,
                    isWarmReady = parkedInWarm || warmEntry != null || activeInfoHash == cleanHash
                )
            } finally {
                if (ownHandle && !parkedInWarm) {
                    val h = tempHandle
                    synchronized(sessionLock) {
                        if (h != null && h.isValid) {
                            runCatching { sm.remove(h) }
                        }
                    }
                    runCatching { probeDir.deleteRecursively() }
                }
            }
        }
    }

    private suspend fun fetchRangeFromLiveHandle(
        handle: TorrentHandle,
        targetFile: File,
        fileOffset: Long,
        fileSize: Long,
        rangeStart: Long,
        rangeLen: Long,
        pieceLen: Long,
        numPieces: Int,
        budgetMs: Long
    ): ByteArray? {
        if (rangeStart >= fileSize || rangeLen <= 0L) return null
        val fetchLen = minOf(rangeLen, fileSize - rangeStart)
        val pieces = computePiecesForFileRange(fileOffset, rangeStart, fetchLen, pieceLen, numPieces).take(3)
        if (pieces.isEmpty()) return null
        pieces.forEachIndexed { idx, p ->
            runCatching {
                handle.piecePriority(p, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(p, idx * 70)
            }
        }
        val deadline = System.currentTimeMillis() + budgetMs
        while (System.currentTimeMillis() < deadline && handle.isValid) {
            if (pieces.all { handle.havePiece(it) } && targetFile.length() >= rangeStart + 64L) {
                break
            }
            delay(130L)
        }
        if (pieces.firstOrNull()?.let { handle.havePiece(it) } == true && targetFile.length() > rangeStart) {
            val safeLen = minOf(fetchLen, targetFile.length() - rangeStart).toInt()
            if (safeLen >= 32) {
                return readFileSlice(targetFile, rangeStart, safeLen)
            }
        }
        return null
    }

    private fun extractLocalClusterSampleIfNeeded(
        diskFile: File,
        headOutcome: MediaContainerHeaderParser.ContainerParseOutcome,
        fileSize: Long
    ): ByteArray? {
        val tracks = headOutcome.tracks ?: return null
        val needsSniff = tracks.subtitleTracks.any { sub ->
            sub.trackNumber != null &&
                (sub.languageCode == "und" || (!sub.isLanguageExplicit && sub.languageCode == "eng"))
        }
        if (!needsSniff) return null
        val offset = headOutcome.firstClusterOffset ?: return null
        if (offset >= fileSize || diskFile.length() <= offset + 1024L) return null
        val len = minOf(262_144L, diskFile.length() - offset).toInt()
        return readFileSlice(diskFile, offset, len)
    }

    /**
     * Scans `TorrentInfo.files()` for sidecar `.srt`/`.ass`/`.vtt` subtitles matching the target
     * video file (same folder, `Subs/` subfolder, or matching SxxExx tag in season packs) with 0 video bytes downloaded!
     */
    private fun extractSidecarSubtitlesForFile(ti: TorrentInfo, targetFileIdx: Int): List<EmbeddedTrackInfo> {
        val files = ti.files()
        val count = files.numFiles()
        if (count <= 1) return emptyList()

        val targetPath = files.filePath(targetFileIdx)
        val targetName = File(targetPath).name
        val targetStem = targetName.substringBeforeLast('.').lowercase(Locale.US)
        val targetParent = targetPath.substringBeforeLast('/', "").lowercase(Locale.US)
        val (targetSeason, targetEp) = EpisodeFilenameParser.parseSeasonEpisode(targetName, targetPath)

        val result = mutableListOf<EmbeddedTrackInfo>()
        for (i in 0 until count) {
            if (i == targetFileIdx) continue
            val relPath = files.filePath(i)
            val ext = relPath.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in setOf("srt", "ass", "ssa", "vtt")) continue
            val lowerPath = relPath.lowercase(Locale.US)
            val subName = File(relPath).name
            val subParent = relPath.substringBeforeLast('/', "").lowercase(Locale.US)

            val matchesTarget = when {
                // Exact stem match (e.g. Movie.2024.ar.srt or Subs/Movie.2024/Arabic.srt)
                lowerPath.contains(targetStem.take(24)) -> true
                // Season pack: match exact SxxExx
                targetSeason != null && targetEp != null -> {
                    val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(subName, relPath)
                    s == targetSeason && e == targetEp
                }
                // Single-movie torrent: any subtitle in same folder or Subs/ subfolder
                subParent == targetParent || lowerPath.contains("/subs/") || lowerPath.startsWith("subs/") -> true
                else -> false
            }

            if (matchesTarget) {
                MediaContainerHeaderParser.extractSidecarSubtitleTrack(relPath)?.let { result.add(it) }
            }
        }
        return result.distinctBy { "${it.languageCode}_${it.isForced}_${it.codec}" }
    }

    private fun computePiecesForFileRange(
        fileOffset: Long,
        rangeStartInFile: Long,
        rangeLength: Long,
        pieceLen: Long,
        numPieces: Int
    ): List<Int> {
        if (rangeLength <= 0L || numPieces <= 0) return emptyList()
        val absStart = fileOffset + rangeStartInFile
        val absEnd = (absStart + rangeLength - 1L).coerceAtLeast(absStart)
        val firstP = (absStart / pieceLen).toInt().coerceIn(0, numPieces - 1)
        val lastP = (absEnd / pieceLen).toInt().coerceIn(firstP, numPieces - 1)
        return (firstP..lastP).toList()
    }

    private fun computeContiguousHeadBytes(
        fileOffset: Long,
        pieceLen: Long,
        headPieces: List<Int>,
        handle: TorrentHandle,
        fileSize: Long
    ): Long {
        var coveredEndAbs = fileOffset
        for (p in headPieces) {
            if (!handle.havePiece(p)) break
            val pieceEndAbs = (p.toLong() + 1L) * pieceLen
            if (pieceEndAbs > coveredEndAbs) {
                coveredEndAbs = pieceEndAbs
            }
        }
        return (coveredEndAbs - fileOffset).coerceIn(0L, fileSize)
    }

    private fun readFileSlice(file: File, offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buf = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset.coerceAtLeast(0L))
            var total = 0
            while (total < length) {
                val read = raf.read(buf, total, length - total)
                if (read <= 0) break
                total += read
            }
            return if (total == length) buf else buf.copyOf(total)
        }
    }

    private fun extractVideoPackFiles(cleanHash: String, ti: TorrentInfo): List<TorrentPackFile> {
        val files = ti.files()
        val count = files.numFiles()
        val result = mutableListOf<TorrentPackFile>()
        for (idx in 0 until count) {
            val relPath = files.filePath(idx)
            val size = files.fileSize(idx)
            if (!EpisodeFilenameParser.isVideoFile(relPath, size)) continue
            val name = File(relPath).name
            val (season, episode) = EpisodeFilenameParser.parseSeasonEpisode(name, relPath)
            result.add(
                TorrentPackFile(
                    infoHash = cleanHash,
                    fileIdx = idx,
                    fileName = name,
                    relativePath = relPath,
                    sizeBytes = size,
                    parsedSeason = season,
                    parsedEpisode = episode,
                    isVideoFile = true,
                    downloadStatus = "NONE"
                )
            )
        }
        return result.sortedWith(
            compareBy<TorrentPackFile>(
                { it.parsedSeason ?: Int.MAX_VALUE },
                { it.parsedEpisode ?: Int.MAX_VALUE },
                { it.fileName.lowercase(Locale.US) }
            )
        )
    }

    fun startTorrentStream(
        infoHash: String,
        magnetUri: String?,
        fileIdx: Int?,
        extraSources: List<String> = emptyList(),
        displayName: String = "video",
        onPackDiscovered: ((String, List<TorrentPackFile>) -> Unit)? = null
    ) {
        scope.launch {
            val cleanHash = infoHash.trim().lowercase(Locale.US)
            val canReuseLiveSwarm = activeInfoHash == cleanHash &&
                activeHandle?.isValid == true &&
                activeTorrentInfo != null &&
                activeWorkDir != null

            // Check Warm-Handle Pool BEFORE stopping old active stream!
            val promotedWarm = if (!canReuseLiveSwarm) {
                warmPool.remove(cleanHash)?.takeIf { it.handle.isValid }
            } else null

            if (canReuseLiveSwarm) {
                streamJob?.cancelAndJoin()
                streamJob = null
                latestMainRequestId.incrementAndGet()
                _state.value = TorrentStreamState.Connecting("جاري التبديل السريع للحلقة داخل نفس الحزمة...")
            } else if (promotedWarm != null) {
                stopInternal(preserveHash = cleanHash)
                _state.value = TorrentStreamState.Connecting("التشغيل الفوري ⚡ — الرابط مُسخّن وجاهز...")
            } else {
                stopInternal()
                _state.value = TorrentStreamState.Connecting("جاري الاتصال بشبكة التورنت وجلب البيانات...")
            }

            streamJob = launch {
                try {
                    val sm = ensureSessionStarted()
                    val workDir: File
                    val ti: TorrentInfo
                    val validHandle: TorrentHandle

                    if (canReuseLiveSwarm && activeTorrentInfo != null && activeHandle?.isValid == true && activeWorkDir != null) {
                        ti = activeTorrentInfo!!
                        validHandle = activeHandle!!
                        workDir = activeWorkDir!!
                        runCatching { validHandle.clearPieceDeadlines() }
                    } else if (promotedWarm != null) {
                        // INSTANT WARM-HANDLE HANDOFF (0ms metadata, Piece 0 already on disk!)
                        ti = promotedWarm.torrentInfo
                        validHandle = promotedWarm.handle
                        workDir = promotedWarm.workDir
                        runCatching {
                            validHandle.clearPieceDeadlines()
                            validHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            validHandle.resume()
                        }
                        onPackDiscovered?.let { callback ->
                            runCatching {
                                val packFiles = extractVideoPackFiles(cleanHash, ti)
                                if (packFiles.isNotEmpty()) callback(cleanHash, packFiles)
                            }
                        }
                    } else {
                        workDir = File(cacheRoot, cleanHash.take(16)).apply { mkdirs() }
                        val direct = addMagnetDirectAndAwaitMetadata(
                            sm = sm,
                            cleanHash = cleanHash,
                            magnetUri = magnetUri,
                            extraSources = extraSources,
                            displayName = displayName,
                            workDir = workDir,
                            timeoutMs = 26_000L
                        )
                        if (!isActive) return@launch
                        ti = direct.torrentInfo
                        validHandle = direct.handle

                        if (ti.files().numFiles() <= 0 || ti.numPieces() <= 0) {
                            _state.value = TorrentStreamState.Error("ملف التورنت لا يحتوي على ملفات فيديو صالحة.")
                            return@launch
                        }

                        onPackDiscovered?.let { callback ->
                            runCatching {
                                val packFiles = extractVideoPackFiles(cleanHash, ti)
                                if (packFiles.isNotEmpty()) callback(cleanHash, packFiles)
                            }
                        }
                        runCatching { validHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) }
                    }

                    val files = ti.files()
                    val numFiles = files.numFiles()
                    val numPieces = ti.numPieces()

                    val chosenIdx = pickTargetVideoFileIndex(ti, fileIdx)
                    val filePath = files.filePath(chosenIdx)
                    val fileOffset = files.fileOffset(chosenIdx)
                    val fileSize = files.fileSize(chosenIdx)
                    val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)
                    val firstPiece = (fileOffset / pieceLen).toInt().coerceIn(0, numPieces - 1)
                    val lastPiece = (((fileOffset + fileSize - 1L).coerceAtLeast(fileOffset)) / pieceLen)
                        .toInt()
                        .coerceIn(firstPiece, numPieces - 1)

                    activeTorrentInfo = ti
                    activeHandle = validHandle
                    activeInfoHash = cleanHash
                    activeWorkDir = workDir
                    activeVideoFile = File(workDir, filePath)
                    activeFileOffset = fileOffset
                    activeFileLength = fileSize
                    activeFirstPiece = firstPiece
                    activeLastPiece = lastPiece
                    activePieceLength = pieceLen
                    currentReadOffset.set(0L)
                    lastReannounceMs = System.currentTimeMillis()

                    val lookaheadPieces = computeLookaheadPieceCount(pieceLen)
                    val initialWindowEnd = (firstPiece + lookaheadPieces).coerceAtMost(lastPiece)

                    synchronized(priorityLock) {
                        val filePriorities = Array(numFiles) { idx ->
                            if (idx == chosenIdx) Priority.DEFAULT else Priority.IGNORE
                        }
                        validHandle.prioritizeFiles(filePriorities)

                        val atomicPiecePriorities = Array(numPieces) { p ->
                            when {
                                p in firstPiece..initialWindowEnd -> {
                                    val delta = p - firstPiece
                                    when {
                                        delta <= 2 -> Priority.TOP_PRIORITY
                                        delta <= 7 -> Priority.SIX
                                        delta <= 14 -> Priority.FIVE
                                        else -> Priority.DEFAULT
                                    }
                                }
                                p == lastPiece || (lastPiece - 1 > initialWindowEnd && p == lastPiece - 1) ->
                                    Priority.TOP_PRIORITY
                                else -> Priority.IGNORE
                            }
                        }
                        validHandle.prioritizePieces(atomicPiecePriorities)

                        runCatching { validHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) }
                        runCatching { validHandle.resume() }

                        val urgentEnd = (firstPiece + 3).coerceAtMost(lastPiece)
                        for (p in firstPiece..urgentEnd) {
                            if (!validHandle.havePiece(p)) {
                                runCatching { validHandle.setPieceDeadline(p, (p - firstPiece) * 60) }
                            }
                        }
                        if (lastPiece > urgentEnd && !validHandle.havePiece(lastPiece)) {
                            runCatching { validHandle.setPieceDeadline(lastPiece, 100) }
                        }

                        lastWindowStartPiece = firstPiece
                        lastWindowEndPiece = initialWindowEnd
                    }

                    if (canReuseLiveSwarm || promotedWarm != null) {
                        val st = runCatching { validHandle.status() }.getOrNull()
                        if (st != null && st.numSeeds() < 2) {
                            runCatching { validHandle.forceReannounce() }
                            runCatching { validHandle.forceDHTAnnounce() }
                        }
                    }

                    val port = ensureHttpServerRunning()
                    val ext = filePath.substringAfterLast('.', "mkv").lowercase(Locale.US)
                    val isMp4Family = ext == "mp4" || ext == "m4v" || ext == "mov"
                    val epoch = fileSwitchEpoch.incrementAndGet()
                    val localUrl = "http://127.0.0.1:$port/stream_${chosenIdx}_${epoch}.$ext"
                    val cleanFileName = File(filePath).name

                    // Ultra-snappy 2.2 MB adaptive startup cushion (1..3 pieces) -> 1-2s start when warm!
                    val targetStartupBytes = minOf(
                        2_200_000L,
                        (fileSize / 16L).coerceAtLeast(768_000L)
                    )
                    val startupPieceCount = ((targetStartupBytes + pieceLen - 1L) / pieceLen)
                        .toInt()
                        .coerceIn(1, 3)
                    val startupPieces = (firstPiece..(firstPiece + startupPieceCount - 1).coerceAtMost(lastPiece)).toList()

                    var readyEmitted = false
                    val bufferingStartedAtMs = System.currentTimeMillis()
                    var lowSpeedTicks = 0

                    while (isActive && validHandle.isValid) {
                        val status = validHandle.status()
                        val speedBps = status.downloadPayloadRate().toLong().coerceAtLeast(0L)
                        val seeds = status.numSeeds().coerceAtLeast(0)
                        val peers = status.numPeers().coerceAtLeast(0)
                        val overallPercent = (status.progress() * 100f).toInt().coerceIn(0, 100)

                        if (speedBps < 32_768L && overallPercent < 100) {
                            lowSpeedTicks++
                            val threshold = if (!readyEmitted) 12 else 10
                            val now = System.currentTimeMillis()
                            if (lowSpeedTicks >= threshold && now - lastReannounceMs > 12_000L) {
                                lastReannounceMs = now
                                lowSpeedTicks = 0
                                runCatching { validHandle.resume() }
                                runCatching { validHandle.forceReannounce() }
                                runCatching { validHandle.forceDHTAnnounce() }
                                prioritizeFocusedWindow(validHandle, currentReadOffset.get(), forceReset = false)
                            }
                        } else {
                            lowSpeedTicks = 0
                        }

                        if (!readyEmitted) {
                            val haveFirst = validHandle.havePiece(firstPiece)
                            val haveStartupCount = startupPieces.count { validHandle.havePiece(it) }
                            val haveTail = validHandle.havePiece(lastPiece)
                            val elapsedMs = System.currentTimeMillis() - bufferingStartedAtMs
                            val tailSatisfied = haveTail ||
                                lastPiece <= firstPiece + 1 ||
                                (!isMp4Family && elapsedMs > 1_200L) ||
                                (isMp4Family && elapsedMs > 5_000L)

                            val totalNeeded = startupPieces.size + if (lastPiece > firstPiece + 1 && isMp4Family) 1 else 0
                            val haveTotal = haveStartupCount + if (lastPiece > firstPiece + 1 && isMp4Family && haveTail) 1 else 0
                            val pct = ((haveTotal * 100) / totalNeeded.coerceAtLeast(1)).coerceIn(0, 99)

                            val diskFileReady = activeVideoFile?.let { it.exists() && it.length() > 0L } == true
                            if (haveFirst && haveStartupCount == startupPieces.size && tailSatisfied && diskFileReady) {
                                readyEmitted = true
                                prioritizeFocusedWindow(validHandle, currentReadOffset.get(), forceReset = false)
                                _state.value = TorrentStreamState.Ready(
                                    localHttpUrl = localUrl,
                                    fileName = cleanFileName,
                                    fileSizeBytes = fileSize,
                                    downloadSpeedBps = speedBps,
                                    seeds = seeds,
                                    peers = peers,
                                    progressPercent = overallPercent
                                )
                            } else {
                                _state.value = TorrentStreamState.Buffering(
                                    fileName = cleanFileName,
                                    bufferedPercent = pct,
                                    downloadSpeedBps = speedBps,
                                    seeds = seeds,
                                    peers = peers
                                )
                            }
                            delay(160L)
                        } else {
                            prioritizeFocusedWindow(validHandle, currentReadOffset.get(), forceReset = false)
                            _state.value = TorrentStreamState.Ready(
                                localHttpUrl = localUrl,
                                fileName = cleanFileName,
                                fileSizeBytes = fileSize,
                                downloadSpeedBps = speedBps,
                                seeds = seeds,
                                peers = peers,
                                progressPercent = overallPercent
                            )
                            delay(550L)
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.e(TAG, "Torrent streaming failed", e)
                        _state.value = TorrentStreamState.Error(
                            e.localizedMessage ?: "تعذر تشغيل رابط التورنت. جرّب رابطاً آخر."
                        )
                    }
                }
            }
        }
    }

    fun stopAndCleanup() {
        scope.launch {
            stopInternal()
            _state.value = TorrentStreamState.Idle
        }
    }

    private suspend fun stopInternal(preserveHash: String? = null) {
        streamJob?.cancelAndJoin()
        streamJob = null
        stopHttpServer()

        val handle = activeHandle
        val oldHash = activeInfoHash
        activeHandle = null
        activeTorrentInfo = null
        activeInfoHash = null
        activeWorkDir = null
        activeVideoFile = null
        synchronized(priorityLock) {
            lastWindowStartPiece = -1
            lastWindowEndPiece = -1
        }

        if (handle != null && oldHash != preserveHash) {
            synchronized(sessionLock) {
                if (handle.isValid) {
                    runCatching { sessionManager?.remove(handle) }
                }
            }
        }
        cleanupOldCacheDirs()
    }

    private fun ensureSessionStarted(): SessionManager {
        synchronized(sessionLock) {
            val existing = sessionManager
            if (existing != null && existing.isRunning) return existing
            val sm = SessionManager()
            val settings = buildStreamingSettingsPack(currentProfile)
            runCatching {
                sm.start(SessionParams(settings))
            }.onFailure { err ->
                Log.w(TAG, "Custom SettingsPack start fallback: ${err.message}")
                sm.start()
            }
            sessionManager = sm
            return sm
        }
    }

    private fun buildStreamingSettingsPack(profile: AdaptiveNetworkProfile): SettingsPack {
        return SettingsPack().apply {
            connectionsLimit(profile.streamingMaxConnections)
            activeDownloads(6)
            activeLimit(12)
            downloadRateLimit(0)
            // Cap upload to 256 KB/s so uplink saturation never chokes TCP ACKs on mobile/ADSL networks
            uploadRateLimit(256 * 1024)
            runCatching {
                setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                // Critical multi-tracker & DHT acceleration flags (5-10x faster peer discovery!)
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
                setInteger(settings_pack.int_types.active_tracker_limit.swigValue(), 140)
                setInteger(settings_pack.int_types.active_dht_limit.swigValue(), 88)
                setInteger(settings_pack.int_types.active_lsd_limit.swigValue(), 60)
                setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 2000)
                setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 2000)
                setInteger(settings_pack.int_types.connection_speed.swigValue(), profile.streamingConnectionSpeed)
                setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 5)
                setInteger(settings_pack.int_types.piece_timeout.swigValue(), 6)
                setInteger(settings_pack.int_types.request_timeout.swigValue(), 8)
                setInteger(settings_pack.int_types.peer_timeout.swigValue(), 15)
                setInteger(
                    settings_pack.int_types.mixed_mode_algorithm.swigValue(),
                    settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue()
                )
            }
        }
    }

    private fun computeLookaheadPieceCount(pieceLen: Long): Int {
        // Wide ~40 MB lookahead window (between 10 and 32 pieces) absorbs internet dips smoothly
        return ((40L * 1024L * 1024L) / pieceLen.coerceAtLeast(16_384L)).toInt().coerceIn(10, 32)
    }

    /**
     * Strict sliding-window piece scheduler:
     * - ALWAYS prioritizes the NEW lookahead window FIRST before setting old out-of-window pieces
     *   to Priority.IGNORE, so wanted pieces never drop to 0 and seeders never disconnect!
     * - Keeps ~40 MB ahead of active playback/seek offset enabled with a steep urgency gradient.
     */
    private fun prioritizeFocusedWindow(
        handle: TorrentHandle,
        readByteOffset: Long,
        forceReset: Boolean
    ) {
        synchronized(priorityLock) {
            if (!handle.isValid) return
            val pieceLen = activePieceLength.coerceAtLeast(16_384L)
            val absPos = activeFileOffset + readByteOffset.coerceIn(0L, activeFileLength)
            val targetPiece = (absPos / pieceLen).toInt().coerceIn(activeFirstPiece, activeLastPiece)

            val lookaheadPieces = computeLookaheadPieceCount(pieceLen)
            val newEnd = (targetPiece + lookaheadPieces).coerceAtMost(activeLastPiece)
            val keepBehind = (targetPiece - 1).coerceAtLeast(activeFirstPiece)

            val isJumpSeek = forceReset ||
                (lastWindowStartPiece >= 0 && abs(targetPiece - lastWindowStartPiece) > 3)

            if (isJumpSeek) {
                // Cancel stale deadlines immediately so libtorrent drops old piece requests!
                runCatching { handle.clearPieceDeadlines() }
            }

            // STEP 1: Prioritize the NEW focused window FIRST (never drop wanted pieces to 0!)
            for (p in targetPiece..newEnd) {
                if (handle.havePiece(p)) continue
                val delta = p - targetPiece
                val prio = when {
                    delta <= 2 -> Priority.TOP_PRIORITY
                    delta <= 7 -> Priority.SIX
                    delta <= 14 -> Priority.FIVE
                    else -> Priority.DEFAULT
                }
                runCatching {
                    handle.piecePriority(p, prio)
                    if (delta <= 4) {
                        handle.setPieceDeadline(p, delta * 90)
                    }
                }
            }

            // Ensure tail piece stays ready for container cues / seeking index
            if (!handle.havePiece(activeLastPiece)) {
                runCatching {
                    handle.piecePriority(activeLastPiece, Priority.SIX)
                    handle.setPieceDeadline(activeLastPiece, 350)
                }
            }

            // STEP 2: Now safely de-prioritize old uncompleted pieces outside the new window
            if (lastWindowStartPiece >= 0 && lastWindowEndPiece >= lastWindowStartPiece) {
                for (oldP in lastWindowStartPiece..lastWindowEndPiece) {
                    if (oldP in keepBehind..newEnd) continue
                    if (oldP == activeFirstPiece || oldP == activeLastPiece) continue
                    if (!handle.havePiece(oldP)) {
                        runCatching { handle.piecePriority(oldP, Priority.IGNORE) }
                    }
                }
            }

            lastWindowStartPiece = targetPiece
            lastWindowEndPiece = newEnd
        }
    }

    private fun ensureHttpServerRunning(): Int {
        if (serverRunning.get() && serverSocket?.isClosed == false && serverPort > 0) {
            return serverPort
        }
        stopHttpServer()
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        serverPort = ss.localPort
        serverRunning.set(true)

        httpExecutor.execute {
            while (serverRunning.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    httpExecutor.execute { handleHttpClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "HTTP accept error", e)
                }
            }
        }
        return serverPort
    }

    private fun stopHttpServer() {
        serverRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverPort = 0
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 30_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.firstOrNull()?.uppercase(Locale.US) ?: "GET"

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                val file = activeVideoFile
                val totalLength = activeFileLength
                if (file == null || totalLength <= 0L) {
                    val err = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().write(err.toByteArray())
                    return
                }

                var start = 0L
                var end = totalLength - 1L
                var isPartial = false

                if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                    isPartial = true
                    val spec = rangeHeader.removePrefix("bytes=").substringBefore(",")
                    val dashParts = spec.split("-")
                    val startVal = dashParts.getOrNull(0)?.trim()?.toLongOrNull()
                    val endVal = dashParts.getOrNull(1)?.trim()?.toLongOrNull()
                    if (startVal != null) {
                        start = startVal.coerceIn(0L, totalLength - 1L)
                        end = (endVal ?: (totalLength - 1L)).coerceIn(start, totalLength - 1L)
                    } else if (endVal != null) {
                        start = (totalLength - endVal).coerceIn(0L, totalLength - 1L)
                        end = totalLength - 1L
                    }
                }

                val contentLength = (end - start + 1L).coerceAtLeast(0L)
                val mime = detectVideoMime(file.name)
                val out = client.getOutputStream()

                val headers = buildString {
                    if (isPartial) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes $start-$end/$totalLength\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: $mime\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray())
                out.flush()

                if (method == "HEAD") return

                // Small metadata probe (e.g., MKV cues / MP4 moov <= 2 MB) vs Main Playback/Seek stream
                val isSmallProbe = contentLength <= 2L * 1024L * 1024L
                val myReqId = if (!isSmallProbe) latestMainRequestId.incrementAndGet() else -1L

                streamByteRangeToOutput(
                    file = file,
                    startOffset = start,
                    endOffset = end,
                    out = out,
                    mainRequestId = myReqId
                )
            } catch (_: SocketException) {
                // Client (ExoPlayer) closed connection on seek or stop — expected
            } catch (e: Exception) {
                Log.w(TAG, "Local HTTP stream client error: ${e.message}")
            }
        }
    }

    private fun streamByteRangeToOutput(
        file: File,
        startOffset: Long,
        endOffset: Long,
        out: OutputStream,
        mainRequestId: Long
    ) {
        val handle = activeHandle ?: return
        var pos = startOffset

        if (mainRequestId >= 0L) {
            val prevOffset = currentReadOffset.getAndSet(pos)
            val isSeek = abs(pos - prevOffset) > activePieceLength * 2L
            prioritizeFocusedWindow(handle, pos, forceReset = isSeek)
        } else {
            // Small probe: boost just the exact probed piece(s) without destroying main window
            val pStart = ((activeFileOffset + startOffset) / activePieceLength)
                .toInt().coerceIn(activeFirstPiece, activeLastPiece)
            val pEnd = ((activeFileOffset + endOffset) / activePieceLength)
                .toInt().coerceIn(pStart, activeLastPiece)
            for (p in pStart..pEnd) {
                if (!handle.havePiece(p)) {
                    runCatching {
                        handle.piecePriority(p, Priority.TOP_PRIORITY)
                        handle.setPieceDeadline(p, 0)
                    }
                }
            }
        }

        // Wait up to 15s for disk file to materialize
        var waitTicks = 0
        while (!file.exists() && serverRunning.get() && waitTicks < 300) {
            if (mainRequestId >= 0L && latestMainRequestId.get() != mainRequestId) return
            Thread.sleep(50)
            waitTicks++
        }
        if (!file.exists()) return

        // 256 KB read buffer for high-bitrate 4K/1080p streaming with minimal syscall overhead
        val buffer = ByteArray(256 * 1024)
        RandomAccessFile(file, "r").use { raf ->
            while (pos <= endOffset && serverRunning.get() && handle.isValid) {
                // Immediately yield if ExoPlayer already issued a newer seek request
                if (mainRequestId >= 0L && latestMainRequestId.get() != mainRequestId) return

                val pieceIdx = ((activeFileOffset + pos) / activePieceLength)
                    .toInt()
                    .coerceIn(activeFirstPiece, activeLastPiece)

                if (!handle.havePiece(pieceIdx)) {
                    if (mainRequestId >= 0L) {
                        currentReadOffset.set(pos)
                        prioritizeFocusedWindow(handle, pos, forceReset = false)
                    }
                    runCatching {
                        handle.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                        handle.setPieceDeadline(pieceIdx, 0)
                        if (pieceIdx + 1 <= activeLastPiece && !handle.havePiece(pieceIdx + 1)) {
                            handle.piecePriority(pieceIdx + 1, Priority.TOP_PRIORITY)
                            handle.setPieceDeadline(pieceIdx + 1, 80)
                        }
                    }
                    var pieceWaits = 0
                    while (!handle.havePiece(pieceIdx) && serverRunning.get() && handle.isValid && pieceWaits < 1000) {
                        if (mainRequestId >= 0L && latestMainRequestId.get() != mainRequestId) return
                        // Every ~1.5s, re-assert urgent deadline so slow peers get preempted immediately
                        if (pieceWaits > 0 && pieceWaits % 45 == 0) {
                            runCatching {
                                handle.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                                handle.setPieceDeadline(pieceIdx, 0)
                            }
                        }
                        Thread.sleep(30)
                        pieceWaits++
                    }
                    if (!handle.havePiece(pieceIdx)) return
                }

                // Read up to end of current piece or endOffset
                val pieceEndInFile = ((pieceIdx + 1L) * activePieceLength) - activeFileOffset - 1L
                val safeEnd = minOf(endOffset, pieceEndInFile)
                val toRead = minOf(buffer.size.toLong(), (safeEnd - pos + 1L).coerceAtLeast(1L)).toInt()

                if (raf.length() <= pos) {
                    Thread.sleep(25)
                    continue
                }
                raf.seek(pos)
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) {
                    Thread.sleep(25)
                    continue
                }
                out.write(buffer, 0, read)
                pos += read
                if (mainRequestId >= 0L) {
                    currentReadOffset.set(pos)
                }
            }
            out.flush()
        }
    }

    private fun pickTargetVideoFileIndex(ti: TorrentInfo, requestedFileIdx: Int?): Int {
        val files = ti.files()
        val count = files.numFiles()
        if (requestedFileIdx != null && requestedFileIdx in 0 until count) {
            return requestedFileIdx
        }
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        var bestIdx = 0
        var bestSize = -1L
        for (i in 0 until count) {
            val path = files.filePath(i).lowercase(Locale.US)
            val ext = path.substringAfterLast('.', "")
            val isSample = path.contains("sample") && files.fileSize(i) < 100L * 1024L * 1024L
            val size = files.fileSize(i)
            if (ext in videoExts && !isSample && size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        if (bestSize > 0L) return bestIdx
        return (0 until count).maxByOrNull { files.fileSize(it) } ?: 0
    }

    private fun cleanupOldCacheDirs() {
        runCatching {
            val root = cacheRoot
            val protectedPaths = buildSet {
                activeWorkDir?.absolutePath?.let { add(it) }
                warmPool.values.forEach { add(it.workDir.absolutePath) }
            }
            val children = root.listFiles()?.filter { it.absolutePath !in protectedPaths } ?: return
            if (children.size > 2) {
                children.sortedBy { it.lastModified() }
                    .dropLast(1)
                    .forEach { it.deleteRecursively() }
            }
        }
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

    private fun detectVideoMime(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    companion object {
        private const val TAG = "TorrentStreamingEngine"
        private const val MAX_WARM_POOL_SIZE = 2
        private const val WARM_POOL_TTL_MS = 95_000L

        private val PUBLIC_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker1.bt.moack.co.kr:80/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://tracker.filemail.com:6969/announce",
            "udp://tracker.nyaa.vc:6969/announce",
            "http://tracker.openbittorrent.com:80/announce",
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.gbitt.info:443/announce"
        )
    }
}
