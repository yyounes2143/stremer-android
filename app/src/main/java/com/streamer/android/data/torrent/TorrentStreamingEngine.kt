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
import java.util.concurrent.Executors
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
    private val httpExecutor = Executors.newCachedThreadPool()
    private val sessionLock = Any()

    private val _state = MutableStateFlow<TorrentStreamState>(TorrentStreamState.Idle)
    override val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    @Volatile
    private var currentProfile: AdaptiveNetworkProfile = NetworkProfileHelper.resolveProfile(context, "ADAPTIVE")

    private var sessionManager: SessionManager? = null
    private var activeHandle: TorrentHandle? = null
    private var activeWorkDir: File? = null
    private var activeVideoFile: File? = null
    private var activeFileLength: Long = 0L
    private var activeFirstPiece: Int = 0
    private var activeLastPiece: Int = 0
    private var activePieceLength: Long = 1L

    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 0
    private val serverRunning = AtomicBoolean(false)
    private var streamJob: Job? = null

    // Seek generation & Linger coordination across concurrent HTTP/1.1 Range sockets
    private val activeSeekGeneration = AtomicLong(0L)
    private val lastFocusedPiece = AtomicInteger(-1)
    private val lastFocusTimestampMs = AtomicLong(0L)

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
                saveDhtSessionState()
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
            lastFocusedPiece.set(-1)
            lastFocusTimestampMs.set(0L)

            _state.value = TorrentStreamState.Connecting("جاري الاتصال بأقران التورنت وجلب البيانات...")
            val sm = ensureSessionStarted()
            val workDir = File(cacheRoot, "stream_${cleanHash.take(12)}").apply {
                if (exists()) deleteRecursively()
                mkdirs()
            }
            activeWorkDir = workDir

            val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
                infoHash = cleanHash,
                existingMagnet = magnetUri,
                displayName = displayName,
                extraSources = extraSources
            )

            // Race 1: Parallel HTTPS `.torrent` metadata fast-cache (resolves in ~250ms when cached!)
            val fastMetaJob = scope.async {
                TorrentMetadataFastFetcher.fetchTorrentFileBytes(cleanHash, timeoutMs = 2_000L)
            }

            // Try fast-cached .torrent first for up to 1.4s; if found, add full TorrentInfo directly
            // without waiting 15–30s on DHT ut_metadata!
            val fastBytes = kotlinx.coroutines.withTimeoutOrNull(1_400L) { fastMetaJob.await() }
            val fastTorrentInfo = fastBytes?.let { raw ->
                runCatching { TorrentInfo.bdecode(raw) }.getOrNull()?.takeIf { it.isValid }
            }

            if (fastTorrentInfo != null) {
                Log.i(TAG, "Instant HTTPS metadata hit for $cleanHash (${fastTorrentInfo.numFiles()} files)")
                synchronized(sessionLock) {
                    sm.download(fastTorrentInfo, workDir)
                }
            } else {
                synchronized(sessionLock) {
                    sm.download(richMagnet, workDir, torrent_flags_t())
                }
            }

            val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
            var handle: TorrentHandle? = null
            repeat(80) {
                if (!scope.isActive) return
                handle = sha1?.let { runCatching { sm.find(it) }.getOrNull() }
                if (handle != null && handle!!.isValid) return@repeat
                delay(35L)
            }
            val validHandle = handle ?: error("تعذر إنشاء جلسة التورنت.")
            activeHandle = validHandle

            runCatching {
                validHandle.setDownloadLimit(0)
                validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                validHandle.unsetFlags(TorrentFlags.PAUSED)
                // NEVER enable SEQUENTIAL_DOWNLOAD — sliding setPieceDeadline beats it massively on seeks!
                validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                validHandle.resume()
            }
            VerifiedPublicTrackers.ALL_LIVE_TRACKERS.forEach { tr ->
                runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
            }
            runCatching {
                validHandle.forceReannounce()
                validHandle.forceDHTAnnounce()
            }

            // Wait up to 35s for metadata while showing live peer discovery count
            val metaDeadline = System.currentTimeMillis() + 35_000L
            var ti: TorrentInfo? = fastTorrentInfo
            var lastMetaMsgAt = 0L
            while (ti == null && scope.isActive && System.currentTimeMillis() < metaDeadline && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                if (st != null && st.hasMetadata()) {
                    ti = runCatching { validHandle.torrentFile() }.getOrNull()
                    if (ti != null && ti.isValid) break
                }
                val now = System.currentTimeMillis()
                if (now - lastMetaMsgAt >= 1_200L) {
                    lastMetaMsgAt = now
                    val pCount = st?.numPeers()?.coerceAtLeast(0) ?: 0
                    val sCount = st?.numSeeds()?.coerceAtLeast(0) ?: 0
                    if (pCount > 0 || sCount > 0) {
                        _state.value = TorrentStreamState.Connecting(
                            "تم العثور على $pCount أقران ($sCount سيدر) — جاري سحب فهرس الملفات..."
                        )
                    }
                }
                delay(60L)
            }
            fastMetaJob.cancel()
            val validTi = ti ?: error("تعذر جلب بيانات التورنت (لم يتم العثور على مصادر كافية).")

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

            // Safe per-file priority assignment (NEVER calls native array prioritizeFiles/Pieces!)
            for (i in 0 until numFiles) {
                runCatching {
                    validHandle.filePriority(i, if (i == targetIdx) Priority.DEFAULT else Priority.IGNORE)
                }
            }
            runCatching {
                validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                validHandle.clearPieceDeadlines()
                // Webtor-style Warmup: prioritize BOTH head (header + Cluster 0) AND tail (MKV Cues / MP4 moov)!
                validHandle.setPieceDeadline(firstPiece, 0)
                if (lastPiece > firstPiece) validHandle.setPieceDeadline(lastPiece, 60)
                if (firstPiece + 1 <= lastPiece) validHandle.setPieceDeadline(firstPiece + 1, 120)
                if (lastPiece - 1 > firstPiece + 1) validHandle.setPieceDeadline(lastPiece - 1, 200)
                for (offset in 2..8) {
                    val p = firstPiece + offset
                    if (p < lastPiece) validHandle.setPieceDeadline(p, 160 * offset)
                }
                validHandle.resume()
            }

            val diskFile = File(workDir, targetPath)
            val cleanName = diskFile.name
            val extLower = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
            val isMp4Family = extLower in setOf("mp4", "m4v", "mov")

            activeVideoFile = diskFile
            activeFileLength = targetLength
            activeFirstPiece = firstPiece
            activeLastPiece = lastPiece
            activePieceLength = pieceLen
            lastFocusedPiece.set(firstPiece)
            lastFocusTimestampMs.set(System.currentTimeMillis())

            ensureLocalHttpServerStarted()
            val localUrl = "http://127.0.0.1:$serverPort/stream"

            val readyStartMs = System.currentTimeMillis()
            var emittedReady = false
            var checkedFaststartHead = false
            var mp4NeedsTailMoov = isMp4Family

            while (scope.isActive && validHandle.isValid) {
                val st = runCatching { validHandle.status() }.getOrNull()
                val speed = st?.downloadPayloadRate()?.toLong()?.coerceAtLeast(0L) ?: 0L
                val seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0
                val peers = st?.numPeers()?.coerceAtLeast(0) ?: 0
                val progressPct = (((st?.progress() ?: 0f) * 100f).toInt()).coerceIn(0, 100)

                if (!emittedReady) {
                    val haveFirst = runCatching { validHandle.havePiece(firstPiece) }.getOrDefault(false)
                    val diskReady = diskFile.exists() && diskFile.length() > 0L
                    if (haveFirst && diskReady && isMp4Family && !checkedFaststartHead) {
                        checkedFaststartHead = true
                        mp4NeedsTailMoov = !hasMp4MoovInHead(diskFile)
                    }
                    val haveLast = if (isMp4Family && mp4NeedsTailMoov && lastPiece > firstPiece) {
                        runCatching { validHandle.havePiece(lastPiece) }.getOrDefault(false)
                    } else {
                        true
                    }
                    val elapsed = System.currentTimeMillis() - readyStartMs

                    if (VerifiedPublicTrackers.isStreamPiece0Ready(
                            haveFirstPiece = haveFirst,
                            diskFileExistsAndNonEmpty = diskReady,
                            isMp4Family = isMp4Family,
                            mp4NeedsTailMoov = mp4NeedsTailMoov,
                            haveLastPiece = haveLast,
                            firstPiece = firstPiece,
                            lastPiece = lastPiece,
                            elapsedMs = elapsed
                        )
                    ) {
                        emittedReady = true
                        // Deliberately keep SEQUENTIAL_DOWNLOAD OFF! Sliding piece deadlines drive
                        // playback & instant seeks cleanly without early-piece bandwidth starvation.
                        runCatching { validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) }
                        saveDhtSessionState()
                    } else {
                        val estPct = if (diskReady) {
                            ((diskFile.length() * 100L) / pieceLen.coerceAtLeast(1L)).toInt().coerceIn(5, 95)
                        } else {
                            progressPct.coerceIn(2, 95)
                        }
                        _state.value = TorrentStreamState.Buffering(
                            fileName = cleanName,
                            bufferedPercent = estPct,
                            downloadSpeedBps = speed,
                            seeds = seeds,
                            peers = peers
                        )
                        if (elapsed > 45_000L && speed == 0L && peers == 0) {
                            error("لا توجد مصادر نشطة كافية لتشغيل هذا الرابط.")
                        }
                        delay(60L)
                        continue
                    }
                }

                _state.value = TorrentStreamState.Ready(
                    localHttpUrl = localUrl,
                    fileName = cleanName,
                    fileSizeBytes = targetLength,
                    downloadSpeedBps = speed,
                    seeds = seeds,
                    peers = peers,
                    progressPercent = progressPct
                )
                delay(450L)
            }
        } catch (t: Throwable) {
            if (scope.isActive) {
                Log.e(TAG, "Torrent stream failed", t)
                _state.value = TorrentStreamState.Error("تعذّر بدء البث: ${t.localizedMessage ?: "خطأ غير متوقع"}")
            }
        }
    }

    private fun hasMp4MoovInHead(file: File): Boolean = runCatching {
        val head = ByteArray(65_536)
        val n = RandomAccessFile(file, "r").use { it.read(head, 0, head.size) }
        if (n <= 8) return@runCatching false
        for (i in 0 until (n - 4)) {
            if (head[i] == 'm'.code.toByte() &&
                head[i + 1] == 'o'.code.toByte() &&
                head[i + 2] == 'o'.code.toByte() &&
                head[i + 3] == 'v'.code.toByte()
            ) {
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    /**
     * Fetches the video file list inside a multi-episode season pack torrent.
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

            // Fast path: check public HTTPS .torrent cache first (~250ms vs 15s DHT!)
            val cachedBytes = TorrentMetadataFastFetcher.fetchTorrentFileBytes(cleanHash, timeoutMs = 2_000L)
            if (cachedBytes != null) {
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
                    sm.download(richMagnet, inspectDir, torrent_flags_t())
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
                    delay(100L)
                }
                val validTi = ti ?: error("انتهت مهلة جلب ملفات الحزمة.")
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
        saveDhtSessionState()
        val h = activeHandle
        activeHandle = null
        activeVideoFile = null
        activeFileLength = 0L
        synchronized(sessionLock) {
            val sm = sessionManager
            if (h != null && h.isValid) {
                runCatching { sm?.remove(h) }
            }
        }
        activeWorkDir?.let { runCatching { it.deleteRecursively() } }
        activeWorkDir = null
    }

    private fun saveDhtSessionState() {
        runCatching {
            val bytes = synchronized(sessionLock) {
                val sm = sessionManager
                if (sm != null && sm.isRunning) sm.saveState() else null
            }
            if (bytes != null && bytes.size > 32) {
                dhtStateFile.writeBytes(bytes)
            }
        }
    }

    private fun ensureSessionStarted(): SessionManager {
        synchronized(sessionLock) {
            val existing = sessionManager
            if (existing != null && existing.isRunning) return existing
            val sm = SessionManager()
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
        connectionsLimit(profile.streamingMaxConnections.coerceIn(100, 380))
        activeDownloads(4)
        activeLimit(8)
        downloadRateLimit(0)
        uploadRateLimit(if (profile.isTurboActive) 0 else 512 * 1024)
        runCatching { setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false) }
        runCatching { setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true) }
        // Balanced TCP + uTP so NAT-restricted mobile carriers can connect via uTP hole punching!
        runCatching { setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 1) } // peer_proportional
        runCatching { setInteger(settings_pack.int_types.connection_speed.swigValue(), profile.streamingConnectionSpeed.coerceIn(50, 150)) }
        runCatching { setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1500) }
        runCatching { setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 10) }
        runCatching { setInteger(settings_pack.int_types.piece_timeout.swigValue(), 20) }
        runCatching { setInteger(settings_pack.int_types.request_timeout.swigValue(), 20) }
        runCatching { setInteger(settings_pack.int_types.peer_timeout.swigValue(), 45) }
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
        httpExecutor.execute {
            while (serverRunning.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    httpExecutor.execute { handleHttpClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                }
            }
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
            if (isDistantJump) {
                handle.clearPieceDeadlines()
            }
            val windowSize = SLIDING_WINDOW_PIECES
            for (offset in 0 until windowSize) {
                val p = targetPiece + offset
                if (p > activeLastPiece) break
                if (!handle.havePiece(p)) {
                    val deadlineMs = when (offset) {
                        0 -> 0
                        1 -> 80
                        2 -> 170
                        3 -> 280
                        else -> 280 + (offset - 3) * 180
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

                    val startPiece = (activeFirstPiece + (start / activePieceLength).toInt())
                        .coerceIn(activeFirstPiece, activeLastPiece)
                    val isSmallMetadataProbe = contentLen <= 262_144L // <= 256KB tail/head probe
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
                            // Don't wipe main playback deadlines for small EOF Cues/moov probes; just prioritize probe piece!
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
                    var waitSpins = 0
                    try {
                        while (pos <= end && !s.isClosed && serverRunning.get()) {
                            // Abort IMMEDIATELY if a newer distant Seek preempted this request!
                            if (!isSmallMetadataProbe && activeSeekGeneration.get() != myGeneration) {
                                streamBroken = true
                                break
                            }
                            val piece = (activeFirstPiece + (pos / activePieceLength).toInt())
                                .coerceIn(activeFirstPiece, activeLastPiece)
                            val h = activeHandle
                            if (h == null || !h.isValid) {
                                streamBroken = true
                                break
                            }
                            if (piece != lastBoostedPiece) {
                                lastBoostedPiece = piece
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
                            if (!runCatching { h.havePiece(piece) }.getOrDefault(false)) {
                                waitSpins++
                                // Re-assert urgent deadline every ~600ms (40 * 15ms), NOT every 15ms!
                                if (waitSpins % 40 == 0) {
                                    runCatching {
                                        h.setPieceDeadline(piece, 0)
                                        if (piece + 1 <= activeLastPiece && !h.havePiece(piece + 1)) {
                                            h.setPieceDeadline(piece + 1, 90)
                                        }
                                    }
                                }
                                Thread.sleep(15L)
                                continue
                            }
                            waitSpins = 0
                            if (!file.exists()) {
                                Thread.sleep(15L)
                                continue
                            }
                            if (raf == null) {
                                raf = RandomAccessFile(file, "r")
                            }
                            val toRead = minOf(buf.size.toLong(), end - pos + 1L).toInt()
                            val read = if (pos >= raf.length()) 0 else {
                                raf.seek(pos)
                                raf.read(buf, 0, toRead).coerceAtLeast(0)
                            }
                            if (read <= 0) {
                                Thread.sleep(15L)
                                continue
                            }
                            out.write(buf, 0, read)
                            pos += read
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
        private const val SLIDING_WINDOW_PIECES = 12
        private const val LINGER_PIECE_RADIUS = 3
        private const val LINGER_GRACE_MS = 20_000L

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
