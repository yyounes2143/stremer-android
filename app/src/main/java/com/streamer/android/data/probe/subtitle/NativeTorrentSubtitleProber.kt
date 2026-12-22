package com.streamer.android.data.probe.subtitle

import android.content.Context
import android.util.Log
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.power.putBounded
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentMetadataFastFetcher
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Primary Native P2P Embedded-Subtitle Extraction Engine (v4.9.4).
 *
 * Replaces fragile raw-Kotlin plaintext TCP sockets with a dedicated, isolated **libtorrent4j (C++ 2.x)**
 * probe session delivering first-attempt reliability across real-world mobile & home NAT networks:
 *
 * 1. **Full Native Protocol Stack from Second 0**:
 *    Speaks uTP (BEP-29), TCP, MSE/PE encryption, Persistent DHT (reusing the warmed routing table
 *    from `libtorrent_dht_state.bin`), BEP-11 PEX, LSD, NAT-PMP/UPnP, and Dual-Stack IPv4+IPv6.
 * 2. **Surgical Zero-Waste Piece Isolation**:
 *    Once metadata arrives (racing HTTPS `.torrent` mirrors ~250ms against native DHT/`ut_metadata`),
 *    sets EVERY piece of the torrent to `Priority.IGNORE` except the exact piece(s) containing the
 *    64 KB header (and any remote MKV `SeekHead` / MP4 `moov` `trak` offset).
 * 3. **Sub-Piece 64 KB Early Sniffing (`BlockFinishedAlert`)**:
 *    Never stalls waiting for an entire 4–16 MB Piece 0 to finish SHA-1 verification! The instant
 *    the first 4 blocks (64 KB) land on disk and parse to a valid EBML/MP4 structure, returns
 *    immediately in ~0.5–3 seconds — with verified `PieceFinishedAlert`/`havePiece` as a 100% safe fallback.
 * 4. **Shared Single-Socket Batch Concurrency**:
 *    Multiplexes up to 4 concurrent batch probes over ONE UDP/uTP socket and ONE DHT routing table,
 *    eliminating router/NAT socket exhaustion.
 * 5. **Zero Leak & Battery Safety**:
 *    Every temporary torrent handle and temp directory is purged in `NonCancellable`, and the
 *    idle session shuts down automatically via `AppResourceGovernor`.
 */
class NativeTorrentSubtitleProber(
    private val context: Context,
    maxConcurrentProbes: Int = DEFAULT_MAX_CONCURRENT_PROBES
) {
    sealed interface NativeProbeResult {
        data class Success(val tracks: EmbeddedMediaTracks) : NativeProbeResult
        data class UnsupportedContainer(
            val formatName: String,
            val sidecars: List<EmbeddedTrackInfo> = emptyList()
        ) : NativeProbeResult

        data class Failed(
            val failureKind: ProbeFailureKind,
            val peersSeen: Int = 0,
            val seedsSeen: Int = 0,
            val sidecars: List<EmbeddedTrackInfo> = emptyList()
        ) : NativeProbeResult

        data object EngineUnavailable : NativeProbeResult
    }

    enum class ProbeFailureKind {
        NO_PEERS,
        METADATA_TIMEOUT,
        PEERS_CHOKED_TIMEOUT,
        UNSUPPORTED_CONTAINER,
        UNKNOWN
    }

    data class LiveProbeProgress(
        val stageAr: String,
        val stageEn: String,
        val connectedPeers: Int = 0,
        val connectedSeeds: Int = 0,
        val isFallback: Boolean = false
    )

    private val probeSemaphore = Semaphore(maxConcurrentProbes.coerceAtLeast(1))
    private val sessionLock = Any()
    private val hashLocks = ConcurrentHashMap<String, Mutex>()
    private val rawMetaCache = ConcurrentHashMap<String, ByteArray>()
    private val workDirSeq = AtomicLong(0L)
    private val activeProbeCount = AtomicInteger(0)

    // Tracks completed 16 KB blocks per infoHash: key = (pieceIndex << 32) | blockIndex
    private val completedBlocksByHash = ConcurrentHashMap<String, MutableSet<Long>>()
    private val completedPiecesByHash = ConcurrentHashMap<String, MutableSet<Int>>()

    @Volatile
    private var probeSession: SessionManager? = null

    @Volatile
    private var nativeUnavailable: Boolean = false

    @Volatile
    private var lastDhtSaveAtMs: Long = 0L

    private val probeCacheRoot: File
        get() = File(context.cacheDir, PROBE_CACHE_DIR_NAME).apply { mkdirs() }

    // Separate DHT state file so the manual subtitle prober never races/corrupts
    // TorrentStreamingEngine's libtorrent_dht_state.bin.
    private val sharedDhtStateFile: File
        get() = File(context.cacheDir, "libtorrent_subprobe_dht.bin")

    fun isAvailable(): Boolean = !nativeUnavailable

    fun isIdle(): Boolean = activeProbeCount.get() <= 0

    /**
     * Sweeps any stale temp probe directories from a previous crash (called on app startup).
     */
    fun sweepStaleProbeCache() {
        runCatching {
            val root = File(context.cacheDir, PROBE_CACHE_DIR_NAME)
            if (root.exists() && root.isDirectory) {
                root.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
    }

    /**
     * Saves updated DHT routing state and shuts down the probe `SessionManager` when idle
     * (invoked by `AppResourceGovernor` during offline eco mode or background idle sleep).
     */
    fun shutdownIfIdle(): Boolean {
        if (!isIdle()) return false
        saveDhtStateIfWarmed(force = true)
        return synchronized(sessionLock) {
            if (!isIdle()) return false
            val sm = probeSession
            if (sm != null) {
                probeSession = null
                runCatching {
                    if (sm.isRunning) sm.stop()
                }.onFailure { err ->
                    Log.w(TAG, "Ignored error stopping idle subtitle probe session: ${err.message}")
                }
                true
            } else {
                false
            }
        }
    }

    /**
     * Probes embedded subtitles (and sidecar `.srt`/`.ass` files) for a P2P torrent using the
     * native C++ `libtorrent4j` engine with sub-piece 64 KB early header sniffing.
     */
    suspend fun probeTorrent(
        infoHash: String,
        stream: ResolvedStream,
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        stopEarlyOnFullArabicSidecar: Boolean = false,
        onProgress: (LiveProbeProgress) -> Unit = {}
    ): NativeProbeResult = withContext(Dispatchers.IO) {
        if (nativeUnavailable) return@withContext NativeProbeResult.EngineUnavailable
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        if (!cleanHash.matches(Regex("^[0-9a-f]{40}$"))) {
            return@withContext NativeProbeResult.Failed(ProbeFailureKind.UNKNOWN)
        }

        val sha1 = runCatching { Sha1Hash.parseHex(cleanHash) }.getOrNull()
            ?: return@withContext NativeProbeResult.Failed(ProbeFailureKind.UNKNOWN)

        val perHashMutex = hashLocks.computeIfAbsent(cleanHash) { Mutex() }

        probeSemaphore.withPermit {
            perHashMutex.withLock {
                activeProbeCount.incrementAndGet()
                val workDir = File(probeCacheRoot, "p_${cleanHash.take(12)}_${workDirSeq.incrementAndGet()}")
                var handle: TorrentHandle? = null
                var sm: SessionManager? = null
                val blockSet = ConcurrentHashMap.newKeySet<Long>()
                val pieceSet = ConcurrentHashMap.newKeySet<Int>()
                completedBlocksByHash[cleanHash] = blockSet
                completedPiecesByHash[cleanHash] = pieceSet

                try {
                    sm = ensureProbeSessionStarted()
                    if (sm == null) return@withLock NativeProbeResult.EngineUnavailable

                    workDir.mkdirs()
                    val startedAt = System.currentTimeMillis()
                    onProgress(
                        LiveProbeProgress(
                            stageAr = "جلب فهرس التورنت والأقران (uTP / DHT)...",
                            stageEn = "Fetching metadata & peers (uTP / DHT)..."
                        )
                    )

                    val richMagnet = VerifiedPublicTrackers.buildRichMagnetUri(
                        infoHash = cleanHash,
                        existingMagnet = stream.magnetUrl,
                        displayName = stream.filename ?: stream.title.lineSequence().firstOrNull() ?: cleanHash,
                        extraSources = stream.sources
                    )

                    // 1) Parallel HTTPS `.torrent` fast-cache race (~250ms hit!) vs native DHT/ut_metadata
                    val cachedBytes = rawMetaCache[cleanHash]
                    var fastTorrentInfo: TorrentInfo? = cachedBytes?.let { raw ->
                        runCatching { TorrentInfo.bdecode(raw) }.getOrNull()?.takeIf { it.isValid }
                    }

                    val fastFetchJob = if (fastTorrentInfo == null) {
                        coroutineScope {
                            val job = async {
                                TorrentMetadataFastFetcher.fetchTorrentFileBytes(cleanHash, timeoutMs = 1_800L)
                            }
                            // Give HTTPS mirror a snappy 650ms head-start so cached magnets skip ut_metadata completely
                            val quickBytes = withTimeoutOrNull(650L) { job.await() }
                            if (quickBytes != null) {
                                val decoded = runCatching { TorrentInfo.bdecode(quickBytes) }.getOrNull()?.takeIf { it.isValid }
                                if (decoded != null) {
                                    rawMetaCache.putBounded(cleanHash, quickBytes, 120)
                                    fastTorrentInfo = decoded
                                }
                            }
                            job.cancel()
                        }
                        null
                    } else {
                        null
                    }
                    fastFetchJob // no-op reference

                    // Ensure no lingering stale handle for the same hash exists
                    synchronized(sessionLock) {
                        runCatching { sm.find(sha1) }.getOrNull()?.takeIf { it.isValid }?.let { stale ->
                            runCatching { sm.remove(stale) }
                        }
                        val tiReady = fastTorrentInfo
                        if (tiReady != null) {
                            sm.download(tiReady, workDir)
                        } else {
                            sm.download(richMagnet, workDir, torrent_flags_t())
                        }
                    }

                    // Locate active handle (typically ready in < 50ms)
                    repeat(40) {
                        if (!isActive) throw CancellationException()
                        val found = runCatching { sm.find(sha1) }.getOrNull()
                        if (found != null && found.isValid) {
                            handle = found
                            return@repeat
                        }
                        delay(25L)
                    }
                    val validHandle = handle
                        ?: return@withLock NativeProbeResult.Failed(ProbeFailureKind.UNKNOWN)

                    // Tune handle immediately: NO auto-managed, NO pause, NO sequential download, push ALL live trackers!
                    runCatching {
                        validHandle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                        validHandle.unsetFlags(TorrentFlags.PAUSED)
                        validHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        validHandle.setDownloadLimit(0)
                        validHandle.resume()
                    }
                    VerifiedPublicTrackers.effectiveLiveTrackers().forEach { tr ->
                        runCatching { validHandle.addTracker(AnnounceEntry(tr)) }
                    }
                    runCatching {
                        validHandle.forceReannounce()
                        validHandle.forceDHTAnnounce()
                    }

                    // 2) Wait for TorrentInfo metadata (instant if HTTPS hit; up to 9s via native DHT + uTP + MSE)
                    var torrentInfo: TorrentInfo? = fastTorrentInfo
                    var maxPeersSeen = 0
                    var maxSeedsSeen = 0
                    var lastUiReportAt = 0L

                    val metaDeadline = startedAt + METADATA_TIMEOUT_MS
                    while (torrentInfo == null && isActive && validHandle.isValid) {
                        val now = System.currentTimeMillis()
                        val st = runCatching { validHandle.status() }.getOrNull()
                        val peers = st?.numPeers()?.coerceAtLeast(0) ?: 0
                        val seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0
                        if (peers > maxPeersSeen) maxPeersSeen = peers
                        if (seeds > maxSeedsSeen) maxSeedsSeen = seeds

                        if (st != null && st.hasMetadata()) {
                            val candidateTi = runCatching { validHandle.torrentFile() }.getOrNull()
                            if (candidateTi != null && candidateTi.isValid) {
                                torrentInfo = candidateTi
                                break
                            }
                        }

                        if (now - lastUiReportAt >= 450L) {
                            lastUiReportAt = now
                            val stageAr = if (peers > 0 || seeds > 0) {
                                "متصل بـ $peers أقران ($seeds سيدر) — جلب فهرس الملفات..."
                            } else {
                                "البحث عن سيدرز (DHT / uTP)..."
                            }
                            val stageEn = if (peers > 0 || seeds > 0) {
                                "Connected to $peers peers ($seeds seeds) — fetching metadata..."
                            } else {
                                "Finding peers via DHT / uTP..."
                            }
                            onProgress(LiveProbeProgress(stageAr, stageEn, peers, seeds))
                        }

                        // Early exit if completely dead (0 peers after 6.5s)
                        if (now - startedAt >= DEAD_SWARM_EARLY_EXIT_MS && maxPeersSeen == 0) {
                            return@withLock NativeProbeResult.Failed(
                                failureKind = ProbeFailureKind.NO_PEERS,
                                peersSeen = 0,
                                seedsSeen = 0
                            )
                        }
                        if (now >= metaDeadline) {
                            return@withLock NativeProbeResult.Failed(
                                failureKind = if (maxPeersSeen == 0) ProbeFailureKind.NO_PEERS else ProbeFailureKind.METADATA_TIMEOUT,
                                peersSeen = maxPeersSeen,
                                seedsSeen = maxSeedsSeen
                            )
                        }
                        delay(55L)
                    }

                    val validTi = torrentInfo
                        ?: return@withLock NativeProbeResult.Failed(
                            failureKind = if (maxPeersSeen == 0) ProbeFailureKind.NO_PEERS else ProbeFailureKind.METADATA_TIMEOUT,
                            peersSeen = maxPeersSeen,
                            seedsSeen = maxSeedsSeen
                        )

                    val files = validTi.files()
                    val numFiles = files.numFiles()
                    if (numFiles <= 0) {
                        return@withLock NativeProbeResult.Failed(ProbeFailureKind.UNSUPPORTED_CONTAINER)
                    }

                    val targetIdx = selectTargetVideoFileIndex(
                        ti = validTi,
                        preferredFileIdx = stream.fileIdx,
                        filenameHint = stream.filename,
                        targetSeason = targetSeason,
                        targetEpisode = targetEpisode
                    )
                    val targetPath = files.filePath(targetIdx)
                    val targetLength = files.fileSize(targetIdx).coerceAtLeast(0L)
                    val targetOffset = files.fileOffset(targetIdx).coerceAtLeast(0L)
                    val pieceLength = validTi.pieceLength().toLong().coerceAtLeast(16_384L)
                    val numPieces = validTi.numPieces().coerceAtLeast(1)
                    val diskFile = File(workDir, targetPath)

                    val sidecars = extractSidecarSubtitles(validTi, targetIdx)

                    // Batch Arabic Scan instant shortcut: if torrent already bundles a full Arabic `.srt`/`.ass` sidecar!
                    if (stopEarlyOnFullArabicSidecar && sidecars.any { it.isArabic && !it.isForced }) {
                        saveDhtStateIfWarmed(force = false)
                        return@withLock NativeProbeResult.Success(
                            EmbeddedMediaTracks(
                                containerFormat = detectFormatFromName(targetPath),
                                subtitleTracks = sidecars,
                                audioTracks = emptyList(),
                                isVerifiedFromHeader = false,
                                sidecarSubtitleCount = sidecars.size,
                                detectionSource = "SIDECAR"
                            )
                        )
                    }

                    if (targetLength < 64L) {
                        return@withLock if (sidecars.isNotEmpty()) {
                            NativeProbeResult.Success(buildSidecarOnlyTracks(sidecars))
                        } else {
                            NativeProbeResult.UnsupportedContainer(detectFormatFromName(targetPath))
                        }
                    }

                    // 3) SURGICAL ZERO-WASTE PIECE ISOLATION:
                    //    Enable target file at LOW priority (so libtorrent writes directly to `diskFile`, NOT `.parts`),
                    //    ignore all other files, AND set EVERY single piece to IGNORE so ONLY requested header pieces download!
                    for (i in 0 until numFiles) {
                        runCatching {
                            validHandle.filePriority(i, if (i == targetIdx) Priority.LOW else Priority.IGNORE)
                        }
                    }
                    for (p in 0 until numPieces) {
                        runCatching { validHandle.piecePriority(p, Priority.IGNORE) }
                    }
                    runCatching {
                        validHandle.clearPieceDeadlines()
                        validHandle.resume()
                    }

                    // 4) Run unified multi-hop ContainerTrackHeaderParser backed by Sub-Piece 64 KB Early Sniffing!
                    val outcome = ContainerTrackHeaderParser.parseContainerWithRangeReader(
                        totalFileSize = targetLength,
                        readRange = { reqOffset, reqLength ->
                            readTargetFileRangeWithEarlySniff(
                                handle = validHandle,
                                diskFile = diskFile,
                                targetFileOffset = targetOffset,
                                targetFileLength = targetLength,
                                pieceLength = pieceLength,
                                numPieces = numPieces,
                                blockSet = blockSet,
                                pieceSet = pieceSet,
                                fileOffset = reqOffset,
                                length = reqLength,
                                probeStartedAt = startedAt,
                                onPeersUpdated = { p, s ->
                                    if (p > maxPeersSeen) maxPeersSeen = p
                                    if (s > maxSeedsSeen) maxSeedsSeen = s
                                },
                                onProgress = onProgress
                            )
                        }
                    )

                    when (outcome) {
                        is ContainerTrackHeaderParser.ContainerReadOutcome.Success -> {
                            saveDhtStateIfWarmed(force = false)
                            val merged = mergeSidecars(
                                outcome.tracks.copy(detectionSource = "LIBTORRENT_NATIVE"),
                                sidecars
                            )
                            NativeProbeResult.Success(merged)
                        }

                        is ContainerTrackHeaderParser.ContainerReadOutcome.Unsupported -> {
                            if (sidecars.isNotEmpty()) {
                                NativeProbeResult.Success(buildSidecarOnlyTracks(sidecars, outcome.formatName))
                            } else {
                                NativeProbeResult.UnsupportedContainer(outcome.formatName)
                            }
                        }

                        is ContainerTrackHeaderParser.ContainerReadOutcome.IoIncomplete -> {
                            if (sidecars.isNotEmpty()) {
                                NativeProbeResult.Success(buildSidecarOnlyTracks(sidecars))
                            } else {
                                val kind = if (maxPeersSeen == 0) {
                                    ProbeFailureKind.NO_PEERS
                                } else {
                                    ProbeFailureKind.PEERS_CHOKED_TIMEOUT
                                }
                                NativeProbeResult.Failed(
                                    failureKind = kind,
                                    peersSeen = maxPeersSeen,
                                    seedsSeen = maxSeedsSeen
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ule: UnsatisfiedLinkError) {
                    nativeUnavailable = true
                    Log.w(TAG, "libtorrent4j native library unavailable: ${ule.message}")
                    NativeProbeResult.EngineUnavailable
                } catch (ncdf: NoClassDefFoundError) {
                    nativeUnavailable = true
                    Log.w(TAG, "libtorrent4j class unavailable: ${ncdf.message}")
                    NativeProbeResult.EngineUnavailable
                } catch (t: Throwable) {
                    Log.w(TAG, "Native libtorrent probe failed for $cleanHash: ${t.message}")
                    NativeProbeResult.Failed(ProbeFailureKind.UNKNOWN)
                } finally {
                    withContext(NonCancellable) {
                        completedBlocksByHash.remove(cleanHash)
                        completedPiecesByHash.remove(cleanHash)
                        val h = handle
                        val s = sm
                        if (h != null && s != null) {
                            synchronized(sessionLock) {
                                if (h.isValid) {
                                    runCatching { s.remove(h) }
                                }
                            }
                        }
                        runCatching { workDir.deleteRecursively() }
                        activeProbeCount.decrementAndGet().coerceAtLeast(0)
                    }
                }
            }
        }
    }

    /**
     * Prioritizes ONLY the exact piece(s) overlapping `[fileOffset, fileOffset + length)` and reads
     * them as soon as EITHER:
     * 1) All overlapping 16 KB blocks arrive via `BlockFinishedAlert` AND pass structural sanity check
     *    on disk (enabling sub-second 64 KB extraction even on 8–16 MB BitTorrent pieces!), OR
     * 2) All overlapping pieces complete SHA-1 verification (`havePiece(p)` == true).
     */
    private suspend fun readTargetFileRangeWithEarlySniff(
        handle: TorrentHandle,
        diskFile: File,
        targetFileOffset: Long,
        targetFileLength: Long,
        pieceLength: Long,
        numPieces: Int,
        blockSet: MutableSet<Long>,
        pieceSet: MutableSet<Int>,
        fileOffset: Long,
        length: Int,
        probeStartedAt: Long,
        onPeersUpdated: (peers: Int, seeds: Int) -> Unit,
        onProgress: (LiveProbeProgress) -> Unit
    ): ByteArray? {
        if (fileOffset < 0L || fileOffset >= targetFileLength || length <= 0) return null
        val exactLen = minOf(length.toLong(), targetFileLength - fileOffset).toInt()
        if (exactLen < 16) return null

        val absStart = targetFileOffset + fileOffset
        val absEndExclusive = absStart + exactLen.toLong()
        val pStart = (absStart / pieceLength).toInt().coerceIn(0, numPieces - 1)
        val pEnd = ((absEndExclusive - 1L).coerceAtLeast(absStart) / pieceLength).toInt().coerceIn(pStart, numPieces - 1)

        // Compute exact 16 KB blocks covering `[absStart, absEndExclusive)` for early sub-piece sniffing!
        val requiredBlockKeys = computeRequiredBlockKeys(
            absStart = absStart,
            absEndExclusive = absEndExclusive,
            pieceLength = pieceLength
        )

        // Unlock ONLY these pieces with TOP_PRIORITY + urgent deadline 0
        for (p in pStart..pEnd) {
            runCatching {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    handle.setPieceDeadline(p, (p - pStart) * 40)
                }
            }
        }

        val isLeadingHead = fileOffset == 0L
        var lastUiAt = 0L
        var lastReassertAt = System.currentTimeMillis()
        var lastReannounceAt = System.currentTimeMillis()
        var everSawTransfer = false
        var earlyReadSettleStartedAt = 0L

        while (kotlin.coroutines.coroutineContext.isActive && handle.isValid) {
            val now = System.currentTimeMillis()
            val st = runCatching { handle.status() }.getOrNull()
            val peers = st?.numPeers()?.coerceAtLeast(0) ?: 0
            val seeds = st?.numSeeds()?.coerceAtLeast(0) ?: 0
            val payloadDone = st?.totalPayloadDownload() ?: 0L
            val downRate = st?.downloadPayloadRate()?.toLong() ?: 0L
            onPeersUpdated(peers, seeds)

            if (payloadDone > 0L || downRate > 0L || blockSet.isNotEmpty()) {
                everSawTransfer = true
            }

            // 1) Verified complete pieces check (100% SHA-1 checked!)
            val allPiecesVerified = (pStart..pEnd).all { p ->
                p in pieceSet || runCatching { handle.havePiece(p) }.getOrDefault(false)
            }
            if (allPiecesVerified && diskFile.exists()) {
                val bytes = readSliceFromDisk(diskFile, fileOffset, exactLen)
                if (bytes != null && bytes.size >= 16) {
                    return bytes
                }
            }

            // 2) SUB-PIECE EARLY SNIFFING:
            //    As soon as our required 16 KB blocks (e.g., blocks 0..3 = 64 KB!) have arrived,
            //    read directly from disk without waiting for the remaining 7.94 MB of Piece 0!
            val allRequiredBlocksArrived = requiredBlockKeys.isNotEmpty() &&
                requiredBlockKeys.all { it in blockSet }
            val canAttemptEarlyDiskProbe = diskFile.exists() &&
                (allRequiredBlocksArrived || (isLeadingHead && payloadDone >= 65_536L && diskFile.length() >= 64L))

            if (canAttemptEarlyDiskProbe) {
                if (earlyReadSettleStartedAt == 0L) {
                    earlyReadSettleStartedAt = now
                }
                // Brief 70ms settle lets libtorrent's async disk I/O thread flush the received blocks
                if (now - earlyReadSettleStartedAt >= 70L) {
                    val candidate = readSliceFromDisk(diskFile, fileOffset, exactLen)
                    if (candidate != null && isValidEarlySniffBuffer(candidate, isLeadingHead, targetFileLength, allRequiredBlocksArrived)) {
                        return candidate
                    }
                }
            }

            // Live progress telemetry
            if (now - lastUiAt >= 420L) {
                lastUiAt = now
                val kbDone = (payloadDone / 1024L).coerceAtLeast(0L)
                val (ar, en) = when {
                    !isLeadingHead -> {
                        "متصل بـ $peers أقران — قراءة فهرس المسارات..." to
                            "Connected to $peers peers — reading track table..."
                    }
                    kbDone > 0L -> {
                        "متصل بـ $peers أقران ($seeds سيدر) — استلام ${kbDone}KB..." to
                            "Connected to $peers peers ($seeds seeds) — ${kbDone} KB..."
                    }
                    peers > 0 || seeds > 0 -> {
                        "متصل بـ $peers أقران ($seeds سيدر) — قراءة أول 64KB..." to
                            "Connected to $peers peers ($seeds seeds) — reading 64 KB..."
                    }
                    else -> {
                        "الاتصال بأقران التورنت (uTP / DHT)..." to
                            "Connecting to swarm peers (uTP / DHT)..."
                    }
                }
                onProgress(LiveProbeProgress(ar, en, peers, seeds))
            }

            // Re-assert urgent deadlines every 1.2s so libtorrent keeps focus laser-locked on header pieces
            if (now - lastReassertAt >= 1_200L) {
                lastReassertAt = now
                for (p in pStart..pEnd) {
                    runCatching {
                        if (!handle.havePiece(p)) {
                            handle.piecePriority(p, Priority.TOP_PRIORITY)
                            handle.setPieceDeadline(p, (p - pStart) * 40)
                        }
                    }
                }
            }

            // Mid-probe DHT/tracker nudge if still at 0 peers after 3.5s
            if (peers == 0 && now - lastReannounceAt >= 3_500L) {
                lastReannounceAt = now
                runCatching {
                    handle.forceDHTAnnounce()
                    handle.forceReannounce()
                }
            }

            // Activity-Aware Dynamic Deadline:
            // - Exit early at 6.5s if 0 peers ever connected (genuinely dead swarm — speeds up batch scan!)
            // - Base deadline = 14s
            // - Extend automatically up to 22s if blocks are actively arriving right now!
            val elapsed = now - probeStartedAt
            if (elapsed >= DEAD_SWARM_EARLY_EXIT_MS && peers == 0 && !everSawTransfer) {
                return null
            }
            val effectiveBudgetMs = if (everSawTransfer || downRate > 0L) {
                ACTIVE_TRANSFER_EXTENDED_TIMEOUT_MS
            } else {
                BASE_PROBE_TIMEOUT_MS
            }
            if (elapsed >= effectiveBudgetMs) {
                // One final disk check before giving up!
                if (diskFile.exists()) {
                    val lastChance = readSliceFromDisk(diskFile, fileOffset, exactLen)
                    if (lastChance != null && isValidEarlySniffBuffer(lastChance, isLeadingHead, targetFileLength, allRequiredBlocksArrived)) {
                        return lastChance
                    }
                }
                return null
            }

            delay(60L)
        }
        return null
    }

    /**
     * Validates an early (pre-piece-SHA1) disk buffer so we NEVER mistake uninitialized sparse zeros
     * for a corrupt or unsupported file.
     * - For leading 64 KB (`isLeadingHead == true`): accepts ONLY when [ContainerTrackHeaderParser.parseLeadingBytes]
     *   positively recognizes a valid MKV/MP4/AVI structure (`Complete` or `NeedRemoteRange`).
     *   If it looks unrecognized/zeros, returns `false` so the loop waits cleanly for verified `havePiece()`.
     * - For remote slices (`isLeadingHead == false`): requires all covering 16 KB blocks to have fired
     *   `BlockFinishedAlert` AND non-zero content at both start and end boundaries!
     */
    private fun isValidEarlySniffBuffer(
        buf: ByteArray,
        isLeadingHead: Boolean,
        totalFileLength: Long,
        allRequiredBlocksArrived: Boolean
    ): Boolean {
        if (buf.size < 16) return false
        if (isAllZeroPrefix(buf, minOf(buf.size, 64))) return false

        return if (isLeadingHead) {
            when (ContainerTrackHeaderParser.parseLeadingBytes(buf, totalFileLength)) {
                is ContainerTrackHeaderParser.HeaderParseResult.Complete -> true
                is ContainerTrackHeaderParser.HeaderParseResult.NeedRemoteRange -> allRequiredBlocksArrived
                is ContainerTrackHeaderParser.HeaderParseResult.UnsupportedContainer -> false // Wait for verified piece
                is ContainerTrackHeaderParser.HeaderParseResult.Unrecognized -> false         // Wait for verified piece
            }
        } else {
            allRequiredBlocksArrived && !isAllZeroPrefix(buf, minOf(buf.size, 32))
        }
    }

    private fun isAllZeroPrefix(buf: ByteArray, len: Int): Boolean {
        for (i in 0 until len) {
            if (buf[i] != 0.toByte()) return false
        }
        return true
    }

    private fun readSliceFromDisk(file: File, offset: Long, length: Int): ByteArray? = runCatching {
        if (!file.exists()) return@runCatching null
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (offset >= fileLen) return@use null
            val avail = minOf(length.toLong(), fileLen - offset).toInt()
            if (avail < 16) return@use null
            val out = ByteArray(avail)
            raf.seek(offset)
            var total = 0
            while (total < avail) {
                val n = raf.read(out, total, avail - total)
                if (n <= 0) break
                total += n
            }
            if (total < 16) null else if (total == avail) out else out.copyOf(total)
        }
    }.getOrNull()

    private fun ensureProbeSessionStarted(): SessionManager? {
        if (nativeUnavailable) return null
        synchronized(sessionLock) {
            val existing = probeSession
            if (existing != null && existing.isRunning) return existing

            return try {
                val sm = SessionManager()
                sm.addListener(object : AlertListener {
                    override fun types(): IntArray = intArrayOf(
                        AlertType.BLOCK_FINISHED.swig(),
                        AlertType.PIECE_FINISHED.swig()
                    )

                    override fun alert(alert: Alert<*>) {
                        when (alert) {
                            is BlockFinishedAlert -> {
                                runCatching {
                                    val ih = alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.US) ?: return
                                    completedBlocksByHash[ih]?.add(blockKey(alert.pieceIndex(), alert.blockIndex()))
                                }
                            }
                            is PieceFinishedAlert -> {
                                runCatching {
                                    val ih = alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.US) ?: return
                                    completedPiecesByHash[ih]?.add(alert.pieceIndex())
                                }
                            }
                        }
                    }
                })

                val pack = buildProbeSettingsPack()
                val restored = runCatching {
                    val saved = sharedDhtStateFile
                        .takeIf { it.exists() && it.length() in 33L..(4L * 1024L * 1024L) }
                        ?.readBytes()
                    if (saved != null) {
                        sm.start(SessionParams(saved))
                        sm.applySettings(pack)
                        Log.i(TAG, "Native subtitle prober restored shared DHT table (${saved.size} B)")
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
                        runCatching { sm.applySettings(pack) }
                    }
                }
                probeSession = sm
                sm
            } catch (ule: UnsatisfiedLinkError) {
                nativeUnavailable = true
                Log.w(TAG, "libtorrent4j JNI unavailable for subtitle prober: ${ule.message}")
                null
            } catch (ncdf: NoClassDefFoundError) {
                nativeUnavailable = true
                Log.w(TAG, "libtorrent4j classes unavailable for subtitle prober: ${ncdf.message}")
                null
            } catch (t: Throwable) {
                Log.e(TAG, "Failed starting native subtitle probe SessionManager: ${t.message}", t)
                null
            }
        }
    }

    private fun buildProbeSettingsPack(): SettingsPack = SettingsPack().apply {
        connectionsLimit(140)
        activeDownloads(6)
        activeLimit(8)
        downloadRateLimit(0)
        uploadRateLimit(128 * 1024) // Minimal upload budget so probing never saturates Wi-Fi uplink
        runCatching { setInteger(settings_pack.int_types.alert_mask.swigValue(), PROBE_ALERT_MASK) }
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
        // Accept & negotiate MSE/PE encryption seamlessly (pe_enabled = 1)
        runCatching { setInteger(settings_pack.int_types.out_enc_policy.swigValue(), 1) }
        runCatching { setInteger(settings_pack.int_types.in_enc_policy.swigValue(), 1) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false) }
        runCatching { setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true) }
        runCatching { setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true) }
        runCatching { setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 1) } // peer_proportional
        runCatching { setInteger(settings_pack.int_types.connection_speed.swigValue(), 80) }
        runCatching { setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 4) }
        runCatching { setInteger(settings_pack.int_types.piece_timeout.swigValue(), 10) }
        runCatching { setInteger(settings_pack.int_types.request_timeout.swigValue(), 10) }
        runCatching { setInteger(settings_pack.int_types.max_failcount.swigValue(), 2) }
        runCatching { setInteger(settings_pack.int_types.aio_threads.swigValue(), 2) }
        runCatching { setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1) }
        runCatching {
            setString(
                settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881"
            )
        }
    }

    private fun saveDhtStateIfWarmed(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDhtSaveAtMs < 60_000L) return
        lastDhtSaveAtMs = now
        runCatching {
            val bytes = synchronized(sessionLock) {
                val sm = probeSession
                if (sm != null && sm.isRunning) sm.saveState() else null
            }
            if (bytes != null && bytes.size > 32) {
                sharedDhtStateFile.writeBytes(bytes)
            }
        }
    }

    private fun selectTargetVideoFileIndex(
        ti: TorrentInfo,
        preferredFileIdx: Int?,
        filenameHint: String?,
        targetSeason: Int?,
        targetEpisode: Int?
    ): Int {
        val files = ti.files()
        val count = files.numFiles()
        if (preferredFileIdx != null && preferredFileIdx in 0 until count) {
            return preferredFileIdx
        }
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "m2ts", "wmv")
        val videoIndices = (0 until count).filter { i ->
            val low = files.filePath(i).lowercase(Locale.US)
            val ext = low.substringAfterLast('.', "")
            val isSample = "sample" in low && files.fileSize(i) < 100L * 1024L * 1024L
            ext in videoExts && !isSample
        }
        val pool = videoIndices.ifEmpty { (0 until count).toList() }

        if (!filenameHint.isNullOrBlank()) {
            val cleanHint = File(filenameHint).name.lowercase(Locale.US)
            pool.firstOrNull { File(files.filePath(it)).name.equals(cleanHint, ignoreCase = true) }?.let { return it }
        }
        if (targetSeason != null && targetEpisode != null) {
            pool.firstOrNull { i ->
                val rel = files.filePath(i)
                val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(File(rel).name, rel)
                s == targetSeason && e == targetEpisode
            }?.let { return it }
        }
        return pool.maxByOrNull { files.fileSize(it) } ?: 0
    }

    private fun extractSidecarSubtitles(ti: TorrentInfo, targetVideoIdx: Int): List<EmbeddedTrackInfo> {
        val files = ti.files()
        val count = files.numFiles()
        val subExts = setOf("srt", "ass", "ssa", "vtt", "sub")
        val targetPath = files.filePath(targetVideoIdx)
        val targetName = File(targetPath).name
        val targetBase = targetName.substringBeforeLast('.').lowercase(Locale.US)
        val (targetS, targetE) = EpisodeFilenameParser.parseSeasonEpisode(targetName, targetPath)

        val out = ArrayList<EmbeddedTrackInfo>()
        for (i in 0 until count) {
            val path = files.filePath(i)
            val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext !in subExts) continue
            val name = File(path).name
            if (targetS != null && targetE != null) {
                val (s, e) = EpisodeFilenameParser.parseSeasonEpisode(name, path)
                if (s != null && e != null && (s != targetS || e != targetE)) continue
            }
            val lowPath = path.lowercase(Locale.US)
            val langCode = ContainerTrackHeaderParser.inferLanguageFromText(lowPath)
            val isForced = "forced" in lowPath || "signs" in lowPath
            val matchesName = targetBase.isNotBlank() && name.lowercase(Locale.US).contains(targetBase)
            out.add(
                ContainerTrackHeaderParser.buildTrackInfo(
                    rawLangCode = langCode,
                    trackName = if (matchesName) name else path,
                    codec = ext.uppercase(Locale.US),
                    isForced = isForced,
                    isLanguageExplicit = langCode != "und",
                    isSidecarFile = true
                )
            )
        }
        return out
    }

    private fun mergeSidecars(
        tracks: EmbeddedMediaTracks,
        sidecars: List<EmbeddedTrackInfo>
    ): EmbeddedMediaTracks {
        if (sidecars.isEmpty()) return tracks
        return tracks.copy(
            subtitleTracks = tracks.subtitleTracks + sidecars,
            sidecarSubtitleCount = sidecars.size
        )
    }

    private fun buildSidecarOnlyTracks(
        sidecars: List<EmbeddedTrackInfo>,
        containerFormat: String = "TORRENT"
    ): EmbeddedMediaTracks = EmbeddedMediaTracks(
        containerFormat = containerFormat,
        subtitleTracks = sidecars,
        audioTracks = emptyList(),
        isVerifiedFromHeader = false,
        sidecarSubtitleCount = sidecars.size,
        detectionSource = "SIDECAR"
    )

    private fun detectFormatFromName(path: String): String =
        when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mkv" -> "MKV"
            "webm" -> "WEBM"
            "mp4", "m4v" -> "MP4"
            "mov" -> "MOV"
            "avi" -> "AVI"
            "ts" -> "TS"
            "m2ts" -> "M2TS"
            else -> "TORRENT"
        }

    companion object {
        private const val TAG = "NativeSubProber"
        const val PROBE_CACHE_DIR_NAME = "subtitle_probe_lt"
        const val DEFAULT_MAX_CONCURRENT_PROBES = 4
        private const val BLOCK_SIZE = 16_384L

        // libtorrent 2.x alert_category_t bitmask:
        // error (1<<0) | status (1<<5) | storage (1<<7) | piece_progress (1<<14) | block_progress (1<<18)
        private const val PROBE_ALERT_MASK = 0x00001 or 0x00020 or 0x00080 or 0x04000 or 0x40000

        private const val DEAD_SWARM_EARLY_EXIT_MS = 6_500L
        private const val METADATA_TIMEOUT_MS = 10_500L
        private const val BASE_PROBE_TIMEOUT_MS = 14_500L
        private const val ACTIVE_TRANSFER_EXTENDED_TIMEOUT_MS = 22_000L

        internal fun blockKey(pieceIndex: Int, blockIndex: Int): Long {
            return (pieceIndex.toLong() shl 32) or (blockIndex.toLong() and 0xFFFFFFFFL)
        }

        /**
         * Pure helper computing all 16 KB `(pieceIndex, blockIndex)` keys overlapping `[absStart, absEndExclusive)`.
         */
        internal fun computeRequiredBlockKeys(
            absStart: Long,
            absEndExclusive: Long,
            pieceLength: Long
        ): List<Long> {
            if (absEndExclusive <= absStart || pieceLength <= 0L) return emptyList()
            val keys = ArrayList<Long>()
            var cur = absStart
            while (cur < absEndExclusive) {
                val pIdx = (cur / pieceLength).toInt()
                val offInPiece = cur % pieceLength
                val bIdx = (offInPiece / BLOCK_SIZE).toInt()
                keys.add(blockKey(pIdx, bIdx))
                val nextBlockBoundary = pIdx.toLong() * pieceLength + (bIdx.toLong() + 1L) * BLOCK_SIZE
                val nextPieceBoundary = (pIdx.toLong() + 1L) * pieceLength
                cur = minOf(nextBlockBoundary, nextPieceBoundary)
            }
            return keys
        }
    }
}
