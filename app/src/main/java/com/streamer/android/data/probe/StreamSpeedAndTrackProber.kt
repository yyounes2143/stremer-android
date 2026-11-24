package com.streamer.android.data.probe

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.MetadataRetriever
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.EmbeddedTrackInfo
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.StreamSpeedTier
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.torrent.TorrentStreamingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * v3.1.0 Multi-Stage Stream Speed, Live Swarm Verification & Container Subtitle Prober.
 *
 * Architecture:
 * 1) Stage 1 (< 2.2s for all links):
 *    - P2P: BEP-15 UDP Batch Tracker Scrape (74 infoHashes/packet, 12 public + stream trackers)
 *      + automatic BEP-48 HTTP/HTTPS `/scrape` fallback + Qiu-Srikant Swarm Headroom + Fixed-Ideal TOPSIS.
 *    - HTTP / Debrid: Quick 64 KB Server-TTFB probe (`EventListener`) with `[RD download]` uncached guard
 *      and 302 CDN URL caching.
 * 2) Stage 2 (Auto Smart Deep Live Probe on top 3-5 links):
 *    - P2P (concurrency 2): Zero-Peer-Drop libtorrent live handshake RTT + Piece-0 verification +
 *      sidecar `.srt`/`.ass` detection + MKV/MP4 header parsing + Tier-2 offline Cluster dialogue sniffing
 *      + Warm-Handle Handoff (`keepWarm = true` for top 2 so Play starts in 1-2s!).
 *    - HTTP / Debrid (sequential across distinct CDN hosts to eliminate self-congestion):
 *      Single-request joint probe (1 MB Wi-Fi / 512 KB Metered) discarding first 256 KB/128 KB TCP Slow Start
 *      for true Tail Goodput + header parsing + Peak EWMA / DS-TS telemetry update + Stage-2 TOPSIS.
 * 3) On-Demand 4-Tier Subtitle Cascade:
 *    - Tier 0: Sidecar `.srt`/`.ass` in torrent tree + Real-Debrid `mediaInfos` (with 429 breaker).
 *    - Tier 1: Structural MKV (chained SeekHead depth-2, Info duration, FlagEnabled/SDH) + MP4 (`elng`, `udta`, `tx3g`).
 *    - Tier 2: Offline MKV Cluster SimpleBlock Unicode/Stopword dialogue sniffing for `und`/implicit-`eng`.
 *    - Tier 3: Media3 `MetadataRetriever` fallback for exotic direct HTTP streams.
 */
class StreamSpeedAndTrackProber(
    private val context: Context,
    baseOkHttpClient: OkHttpClient,
    private val torrentEngine: TorrentStreamingEngine,
    private val telemetry: AdaptiveTelemetryAndTopsis,
    private val resolverClient: ResolverAndTraktClient? = null,
    private val preferencesManager: PreferencesManager? = null
) {
    private val probeHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Maps original addon/redirect stream URL -> final resolved CDN URL after 302 redirects. */
    private val finalCdnUrlCache = ConcurrentHashMap<String, String>()

    fun getCachedFinalCdnUrl(originalUrl: String?): String? {
        if (originalUrl.isNullOrBlank()) return null
        return finalCdnUrlCache[originalUrl]
    }

    private data class TrackerScrapeStats(
        val seeders: Int,
        val completed: Int,
        val leechers: Int,
        val latencyMs: Long
    )

    private class ServerTtfbCollector : EventListener() {
        val requestHeadersEndNs = AtomicLong(0L)
        val responseHeadersStartNs = AtomicLong(0L)

        override fun requestHeadersEnd(call: Call, request: Request) {
            requestHeadersEndNs.set(System.nanoTime())
        }

        override fun responseHeadersStart(call: Call) {
            if (responseHeadersStartNs.get() == 0L) {
                responseHeadersStartNs.set(System.nanoTime())
            }
        }

        fun computeServerTtfbMs(fallbackStartNs: Long): Long {
            val reqEnd = requestHeadersEndNs.get()
            val respStart = responseHeadersStartNs.get()
            return if (reqEnd > 0L && respStart >= reqEnd) {
                ((respStart - reqEnd) / 1_000_000L).coerceAtLeast(1L)
            } else {
                ((System.nanoTime() - fallbackStartNs) / 1_000_000L).coerceAtLeast(1L)
            }
        }
    }

    /** Backwards-compatible entry point delegating to [runSmartProgressiveProbe]. */
    suspend fun runBatchSpeedProbe(
        streams: List<ResolvedStream>,
        onStreamProbed: (StreamSpeedProbeResult) -> Unit
    ): Map<String, StreamSpeedProbeResult> {
        val prefs = runCatching { preferencesManager?.preferencesFlow?.first() }.getOrNull()
        val profile = NetworkProfileHelper.resolveProfile(context, prefs?.turboNetworkMode)
        return runSmartProgressiveProbe(
            streams = streams,
            profile = profile,
            isMovie = false,
            cachedTracksByKey = emptyMap(),
            runDeepTopProbe = true,
            onStreamProbed = onStreamProbed
        )
    }

    /**
     * 2-Stage Smart Progressive Speed & Subtitle Pipeline:
     * - Stage 1 (< 2.2s): Ranks ALL streams via BEP-15/48 Scrape + Quick HTTP TTFB + Qiu-Srikant + Fixed-Ideal TOPSIS.
     * - Stage 2 (Auto Deep Live Probe): Verifies top `profile.autoProbeTopCount` (5 Wi-Fi / 3 Metered) links with
     *   live P2P Piece-0 / peer handshake + subtitle extraction (keeping top 2 warm!) and sequential HTTP Tail Goodput.
     */
    suspend fun runSmartProgressiveProbe(
        streams: List<ResolvedStream>,
        profile: AdaptiveNetworkProfile,
        isMovie: Boolean = false,
        cachedTracksByKey: Map<String, EmbeddedMediaTracks> = emptyMap(),
        runDeepTopProbe: Boolean = true,
        onStreamProbed: (StreamSpeedProbeResult) -> Unit,
        onDeepTracksDiscovered: (ResolvedStream, EmbeddedMediaTracks) -> Unit = { _, _ -> },
        onDeepProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Map<String, StreamSpeedProbeResult> = withContext(Dispatchers.IO) {
        if (streams.isEmpty()) return@withContext emptyMap()
        telemetry.ensureLoaded()
        torrentEngine.applyAdaptiveProfile(profile)

        val results = ConcurrentHashMap<String, StreamSpeedProbeResult>()

        val uncachedDebridStreams = streams.filter { it.isUncachedDebridDownload }
        val directHttpStreams = streams.filter { !it.isUncachedDebridDownload && isDirectHttpStream(it) }
        val torrentStreams = streams.filter { !it.isUncachedDebridDownload && !isDirectHttpStream(it) && !it.infoHash.isNullOrBlank() }
        val otherStreams = streams.filter { !it.isUncachedDebridDownload && !isDirectHttpStream(it) && it.infoHash.isNullOrBlank() }

        // ==================== STAGE 1: FAST BROAD SCAN (< 2.2s) ====================
        coroutineScope {
            // 1A: Never probe uncached `[RD download]` links (prevents wasting Debrid quota & triggering downloads!)
            val uncachedJob = async {
                for (stream in uncachedDebridStreams) {
                    val res = StreamSpeedProbeResult(
                        streamId = stream.id,
                        isDirectHttp = true,
                        tier = StreamSpeedTier.FAIR,
                        score = 18.0,
                        topsisScore = 18.0,
                        errorNote = "يتطلب كاش Debrid",
                        probeStage = 1
                    )
                    results[stream.id] = res
                    onStreamProbed(res)
                }
            }

            // 1B: Quick HTTP 64 KB Server-TTFB + Header scan (concurrency 4 -> clean TTFB without congestion)
            val httpQuickSem = Semaphore(4)
            val httpJobs = directHttpStreams.map { stream ->
                async {
                    val res = httpQuickSem.withPermit {
                        probeDirectHttpStream(
                            stream = stream,
                            rangeBytes = 65_536, // 64 KB quick Stage-1 probe
                            warmupDiscardBytes = 0,
                            isMovie = isMovie,
                            cachedTracks = cachedTracksByKey[stream.trackCacheKey],
                            stage = 1
                        )
                    }
                    results[stream.id] = res
                    onStreamProbed(res)
                    res.discoveredTracks?.let { tracks ->
                        onDeepTracksDiscovered(stream, tracks)
                    }
                }
            }

            // 1C: BEP-15 UDP Batch Tracker Scrape (74 hashes/pkt) + BEP-48 HTTP/HTTPS fallback
            val torrentJob = async {
                if (torrentStreams.isNotEmpty()) {
                    val hashToLive = batchScrapeTorrentsCombined(torrentStreams)
                    for (stream in torrentStreams) {
                        val hashLower = stream.infoHash.orEmpty().trim().lowercase(Locale.US)
                        val live = hashToLive[hashLower]
                        val res = buildStage1TorrentProbeResult(
                            stream = stream,
                            live = live,
                            isMovie = isMovie,
                            cachedTracks = cachedTracksByKey[stream.trackCacheKey]
                        )
                        results[stream.id] = res
                        onStreamProbed(res)
                    }
                }
            }

            // 1D: External/web streams
            val otherJob = async {
                for (stream in otherStreams) {
                    val res = StreamSpeedProbeResult(
                        streamId = stream.id,
                        isDirectHttp = false,
                        tier = StreamSpeedTier.FAIR,
                        score = 15.0,
                        topsisScore = 15.0,
                        errorNote = "رابط خارجي",
                        probeStage = 1
                    )
                    results[stream.id] = res
                    onStreamProbed(res)
                }
            }

            uncachedJob.await()
            httpJobs.awaitAll()
            torrentJob.await()
            otherJob.await()
        }

        if (!runDeepTopProbe) return@withContext results.toMap()

        // ==================== STAGE 2: AUTO DEEP LIVE PROBE ON TOP 3-5 LINKS ====================
        val topCandidates = streams
            .filter { !it.isUncachedDebridDownload }
            .mapNotNull { s -> results[s.id]?.let { r -> s to r } }
            .filter { (_, r) -> r.tier != StreamSpeedTier.DEAD && r.topsisScore > 5.0 }
            .sortedByDescending { (_, r) -> r.topsisScore }
            .take(profile.autoProbeTopCount)

        if (topCandidates.isEmpty()) return@withContext results.toMap()

        val deepTotal = topCandidates.size
        val deepDone = AtomicInteger(0)
        onDeepProgress(0, deepTotal)

        val topHttp = topCandidates.filter { (s, _) -> isDirectHttpStream(s) }
        val topP2p = topCandidates.filter { (s, _) -> !isDirectHttpStream(s) && !s.infoHash.isNullOrBlank() }

        coroutineScope {
            // 2A: Sequential HTTP Tail-Goodput + Header + Cluster Sniff (zero self-congestion!)
            val deepHttpJob = async {
                val measuredHosts = HashSet<String>()
                for ((stream, stage1Res) in topHttp) {
                    val hostKey = telemetry.extractHostKey(stage1Res.finalCdnUrl ?: stream.url)
                    val shouldMeasureFullTail = hostKey == null || measuredHosts.add(hostKey) || measuredHosts.size <= 3
                    val targetBytes = if (shouldMeasureFullTail) profile.httpProbeBytes else 262_144
                    val warmupDiscard = if (shouldMeasureFullTail) profile.httpWarmupDiscardBytes else 65_536

                    val deepRes = probeDirectHttpStream(
                        stream = stream,
                        rangeBytes = targetBytes,
                        warmupDiscardBytes = warmupDiscard,
                        isMovie = isMovie,
                        cachedTracks = cachedTracksByKey[stream.trackCacheKey] ?: stage1Res.discoveredTracks,
                        stage = 2,
                        doFollowSecondaryHeader = true
                    )
                    results[stream.id] = deepRes
                    onStreamProbed(deepRes)
                    deepRes.discoveredTracks?.let { tracks ->
                        onDeepTracksDiscovered(stream, tracks)
                    }
                    onDeepProgress(deepDone.incrementAndGet(), deepTotal)
                }
            }

            // 2B: Live P2P Surgical Piece-0 + Peer Verification + Subtitle Probe (concurrency 2, top 2 kept WARM!)
            val p2pSem = Semaphore(2)
            val deepP2pJobs = topP2p.mapIndexed { rankIdx, (stream, stage1Res) ->
                async {
                    p2pSem.withPermit {
                        val keepWarm = rankIdx < 2 // Keep top 2 P2P handles warm for 1-2s instant Play!
                        val deepRes = runDeepP2pVerification(
                            stream = stream,
                            stage1Res = stage1Res,
                            isMovie = isMovie,
                            cachedTracks = cachedTracksByKey[stream.trackCacheKey],
                            keepWarm = keepWarm,
                            onTracksFound = { tracks -> onDeepTracksDiscovered(stream, tracks) }
                        )
                        results[stream.id] = deepRes
                        onStreamProbed(deepRes)
                        onDeepProgress(deepDone.incrementAndGet(), deepTotal)
                    }
                }
            }

            deepHttpJob.await()
            deepP2pJobs.awaitAll()
        }

        results.toMap()
    }

    /**
     * Stage-2 Live P2P verification:
     * Executes zero-peer-drop Piece-0 probe, measures real handshake RTT + connected peers + Piece-0 speed,
     * extracts container & sidecar subtitles + Tier-2 Cluster language sniff, and updates Stage-2 TOPSIS!
     */
    private suspend fun runDeepP2pVerification(
        stream: ResolvedStream,
        stage1Res: StreamSpeedProbeResult,
        isMovie: Boolean,
        cachedTracks: EmbeddedMediaTracks?,
        keepWarm: Boolean,
        onTracksFound: (EmbeddedMediaTracks) -> Unit
    ): StreamSpeedProbeResult {
        val hash = stream.infoHash ?: return stage1Res
        val probeAttempt = torrentEngine.probeTorrentFileHeaderBytes(
            infoHash = hash,
            fileIdx = stream.fileIdx,
            magnetUri = stream.magnetUrl,
            extraSources = stream.sources,
            displayName = stream.filename ?: stream.title.lineSequence().firstOrNull()?.take(60) ?: "stream",
            timeoutMs = 14_000L,
            keepWarm = keepWarm
        )

        val trackerHostKey = "p2p_${hash.take(12)}"

        if (probeAttempt.isFailure) {
            // Live verification failed (slow/ghost seeders despite tracker scrape!) -> demote honestly!
            telemetry.recordHostFailure(trackerHostKey, 3_500L)
            val penalizedScore = (stage1Res.topsisScore * 0.42).coerceAtMost(36.0)
            return stage1Res.copy(
                tier = if (stage1Res.liveSeeders == 0) StreamSpeedTier.DEAD else StreamSpeedTier.SLOW,
                score = penalizedScore,
                topsisScore = penalizedScore,
                verifiedPeerCount = 0,
                piece0Verified = false,
                isWarmReady = false,
                errorNote = "بطيء في التحقق الحي",
                probeStage = 2
            )
        }

        val probe = probeAttempt.getOrThrow()
        val extractedTracks = assembleTracksFromTorrentProbe(probe)
        val effectiveTracks = extractedTracks ?: cachedTracks
        if (extractedTracks != null) {
            onTracksFound(extractedTracks)
        }

        val effectiveRtt = if (probe.handshakeRttMs > 0L) probe.handshakeRttMs else stage1Res.latencyMs
        if (probe.piece0Verified) {
            telemetry.recordHostSuccess(trackerHostKey, effectiveRtt.coerceAtLeast(30L), probe.probeSpeedBps)
        }

        val effectiveSeeds = maxOf(stage1Res.liveSeeders ?: stream.seeders, probe.verifiedSeedCount, probe.verifiedPeerCount)
        val effectiveLeechers = stage1Res.liveLeechers ?: 0
        val fileSize = if (probe.fileSize > 0L) probe.fileSize else stream.sizeBytes
        val reqBitrate = telemetry.estimateRequiredBitrateBps(
            sizeBytes = fileSize,
            durationSeconds = effectiveTracks?.durationSeconds,
            isMovie = isMovie
        )
        val headroom = telemetry.computeP2pSwarmHeadroom(
            seeders = effectiveSeeds,
            leechers = effectiveLeechers,
            verifiedLivePeers = probe.verifiedPeerCount,
            piece0Verified = probe.piece0Verified,
            measuredProbeSpeedBps = probe.probeSpeedBps,
            requiredBitrateBps = reqBitrate
        )
        val topsis = telemetry.computeTopsisSpeedFirstScore(
            stream = stream,
            headroomRatio = headroom,
            latencyMs = effectiveRtt,
            isDirectHttp = false,
            hostKey = trackerHostKey,
            trackerResponded = stage1Res.trackerResponded || probe.verifiedPeerCount > 0,
            verifiedPeers = probe.verifiedPeerCount,
            piece0Verified = probe.piece0Verified,
            isWarmReady = probe.isWarmReady,
            verifiedTracks = effectiveTracks,
            isDead = !probe.piece0Verified && probe.verifiedPeerCount == 0
        )

        val tier = when {
            probe.piece0Verified && headroom >= 3.2 -> StreamSpeedTier.EXCELLENT
            probe.piece0Verified && headroom >= 1.6 -> StreamSpeedTier.GOOD
            probe.piece0Verified || probe.verifiedPeerCount >= 2 -> StreamSpeedTier.FAIR
            else -> StreamSpeedTier.SLOW
        }

        return stage1Res.copy(
            tier = tier,
            score = topsis,
            topsisScore = topsis,
            headroomRatio = headroom,
            latencyMs = effectiveRtt,
            speedBps = probe.probeSpeedBps,
            liveSeeders = maxOf(stage1Res.liveSeeders ?: 0, probe.verifiedSeedCount).takeIf { it > 0 } ?: stage1Res.liveSeeders,
            verifiedPeerCount = probe.verifiedPeerCount,
            piece0Verified = probe.piece0Verified,
            isWarmReady = probe.isWarmReady,
            discoveredTracks = effectiveTracks,
            probeStage = 2
        )
    }

    /**
     * On-demand 4-Tier Embedded Subtitles Inspector (Direct HTTP/Debrid or P2P Torrent).
     * Never returns fake empty "verified" results if container Tracks/moov could not be read.
     */
    suspend fun inspectStreamEmbeddedTracks(stream: ResolvedStream): Result<EmbeddedMediaTracks> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (stream.isUncachedDebridDownload) {
                    error("هذا الرابط غير مخزّن مسبقاً على خادم Debrid ولا يمكن فحص ترجمته قبل التنزيل.")
                }

                val directUrl = stream.url?.takeIf {
                    it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
                }

                if (directUrl != null) {
                    val effectiveUrl = finalCdnUrlCache[directUrl] ?: directUrl
                    // Tier 1 + Tier 2: Binary container header + chained SeekHead + Cluster dialogue sniff
                    val binaryAttempt = runCatching {
                        inspectDirectHttpContainer(effectiveUrl, stream.proxyHeaders)
                    }
                    if (binaryAttempt.isSuccess) {
                        return@runCatching binaryAttempt.getOrThrow()
                    }

                    // Tier 0C: Real-Debrid `/streaming/mediaInfos/{id}` fallback if RD API key is configured
                    val rdTracks = tryRealDebridMediaInfosFallback(effectiveUrl)
                    if (rdTracks != null) {
                        return@runCatching rdTracks
                    }

                    // Tier 3: Media3 MetadataRetriever fallback for exotic HTTP containers
                    val media3Tracks = tryMedia3MetadataRetrieverFallback(effectiveUrl)
                    if (media3Tracks != null) {
                        return@runCatching media3Tracks
                    }

                    throw binaryAttempt.exceptionOrNull()
                        ?: IllegalStateException("تعذر قراءة جدول المسارات المدمجة من هذا الرابط.")
                } else if (!stream.infoHash.isNullOrBlank()) {
                    // Zero-Peer-Drop P2P inspection with keepWarm=true so tapping Play right after is instant!
                    val probeRes = torrentEngine.probeTorrentFileHeaderBytes(
                        infoHash = stream.infoHash,
                        fileIdx = stream.fileIdx,
                        magnetUri = stream.magnetUrl,
                        extraSources = stream.sources,
                        displayName = stream.filename ?: stream.title.lineSequence().firstOrNull()?.take(60) ?: "stream",
                        timeoutMs = 18_000L,
                        keepWarm = true
                    ).getOrThrow()

                    val assembled = assembleTracksFromTorrentProbe(probeRes)
                    if (assembled != null) {
                        return@runCatching assembled
                    }

                    val ext = probeRes.fileName.substringAfterLast('.', "").uppercase(Locale.US)
                    if (ext in setOf("AVI", "WMV", "FLV", "TS", "M2TS", "MPG", "MPEG")) {
                        error("صيغة الملف ($ext) لا تحتوي فهرس ترجمات مدمج في الترويسة — استخدم الترجمات الخارجية.")
                    } else {
                        error("تعذر تحديد جدول المسارات في رأس الملف ($ext). جرّب إعادة الفحص أو رابطاً آخر.")
                    }
                } else {
                    error("هذا الرابط خارجي ولا يدعم فحص الترويسة المباشر.")
                }
            }
        }

    /**
     * Merges container-parsed MKV/MP4 tracks + Tier-2 Cluster content sniffing + Tier-0B sidecar `.srt`/`.ass`
     * tracks into one authoritative [EmbeddedMediaTracks] result!
     */
    private fun assembleTracksFromTorrentProbe(
        probeRes: TorrentStreamingEngine.TorrentHeaderProbeBytes
    ): EmbeddedMediaTracks? {
        var containerTracks: EmbeddedMediaTracks? = null
        var durationSec: Double? = null

        if (probeRes.headBytes.size >= 16) {
            val headOutcome = MediaContainerHeaderParser.parseContainerHeader(
                bytes = probeRes.headBytes,
                totalFileSize = probeRes.fileSize,
                isTailChunk = false
            )
            durationSec = headOutcome.durationSeconds
            containerTracks = headOutcome.tracks
            if (containerTracks == null && probeRes.targetedBytes != null) {
                containerTracks = MediaContainerHeaderParser.parseTargetedSlice(
                    bytes = probeRes.targetedBytes,
                    containerHint = probeRes.containerHint ?: headOutcome.containerHint,
                    durationSeconds = durationSec
                )
            }
            if (containerTracks != null) {
                // Tier-2 Offline Cluster dialogue sniffing for `und` or implicit `eng` subtitle tracks
                val clusterBytes = probeRes.clusterSampleBytes ?: probeRes.headBytes
                containerTracks = MediaContainerHeaderParser.enrichUndeterminedTracksWithClusterSample(
                    tracks = containerTracks,
                    clusterBytes = clusterBytes
                )
            }
        }

        val sidecars = probeRes.sidecarSubtitleTracks
        if (containerTracks == null && sidecars.isEmpty()) return null

        val mergedSubs = ((containerTracks?.subtitleTracks.orEmpty()) + sidecars)
            .sortedWith(
                compareByDescending<EmbeddedTrackInfo> { it.isArabic && !it.isForced }
                    .thenByDescending { it.isArabic }
                    .thenBy { if (it.languageCode == "eng") 0 else 1 }
                    .thenBy { it.isForced }
                    .thenBy { it.languageNameEn }
            )

        val base = containerTracks ?: EmbeddedMediaTracks(
            containerFormat = probeRes.containerHint ?: "SIDECAR",
            subtitleTracks = emptyList(),
            audioTracks = emptyList(),
            isVerifiedFromHeader = true,
            durationSeconds = durationSec,
            detectionSource = "SIDECAR"
        )

        return base.copy(
            subtitleTracks = mergedSubs,
            sidecarSubtitleCount = sidecars.size,
            durationSeconds = base.durationSeconds ?: durationSec,
            detectionSource = when {
                containerTracks == null -> "SIDECAR"
                base.detectionSource == "CONTENT_SNIFF" -> "CONTENT_SNIFF"
                sidecars.isNotEmpty() -> "HEADER+SIDECAR"
                else -> "HEADER"
            }
        )
    }

    // ==================== DIRECT HTTP / DEBRID SINGLE-REQUEST JOINT PROBING ====================

    private fun isDirectHttpStream(stream: ResolvedStream): Boolean {
        val u = stream.url ?: return false
        return (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) &&
            !stream.isWebEmbed
    }

    private suspend fun probeDirectHttpStream(
        stream: ResolvedStream,
        rangeBytes: Int,
        warmupDiscardBytes: Int,
        isMovie: Boolean,
        cachedTracks: EmbeddedMediaTracks?,
        stage: Int,
        doFollowSecondaryHeader: Boolean = false
    ): StreamSpeedProbeResult {
        val origUrl = stream.url ?: return StreamSpeedProbeResult(
            streamId = stream.id,
            isDirectHttp = true,
            tier = StreamSpeedTier.DEAD,
            score = 0.0,
            topsisScore = 0.0,
            errorNote = "No URL",
            probeStage = stage
        )
        val effectiveUrl = finalCdnUrlCache[origUrl] ?: origUrl
        val rangeEnd = (rangeBytes - 1).coerceAtLeast(4095)
        val collector = ServerTtfbCollector()
        val clientWithEvents = probeHttpClient.newBuilder()
            .eventListener(collector)
            .build()

        val tStart = System.nanoTime()
        val reqBuilder = Request.Builder()
            .url(effectiveUrl)
            .header("Range", "bytes=0-$rangeEnd")
            .header("User-Agent", BROWSER_UA)
            .get()
        stream.proxyHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val call = clientWithEvents.newCall(reqBuilder.build())
        return try {
            call.execute().use { response ->
                val serverTtfbMs = collector.computeServerTtfbMs(tStart)
                val finalUrl = response.request.url.toString()
                val hostKey = telemetry.extractHostKey(finalUrl)
                val code = response.code
                val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)

                if (!response.isSuccessful && code != 206) {
                    if (hostKey != null) telemetry.recordHostFailure(hostKey, serverTtfbMs)
                    return StreamSpeedProbeResult(
                        streamId = stream.id,
                        isDirectHttp = true,
                        tier = StreamSpeedTier.DEAD,
                        score = 0.0,
                        topsisScore = 0.0,
                        latencyMs = serverTtfbMs,
                        serverTtfbMs = serverTtfbMs,
                        httpStatusCode = code,
                        errorNote = "HTTP $code",
                        probeStage = stage
                    )
                }

                if ("text/html" in contentType || "application/json" in contentType || "text/plain" in contentType) {
                    call.cancel()
                    if (hostKey != null) telemetry.recordHostFailure(hostKey, serverTtfbMs)
                    return StreamSpeedProbeResult(
                        streamId = stream.id,
                        isDirectHttp = true,
                        tier = StreamSpeedTier.DEAD,
                        score = 0.0,
                        topsisScore = 0.0,
                        latencyMs = serverTtfbMs,
                        serverTtfbMs = serverTtfbMs,
                        httpStatusCode = code,
                        errorNote = "Not video",
                        probeStage = stage
                    )
                }

                // Cache resolved post-302 direct CDN URL for instant Play & Download pass-through!
                if (finalUrl != origUrl) {
                    finalCdnUrlCache[origUrl] = finalUrl
                }

                val contentRange = response.header("Content-Range")
                val totalFileSize = contentRange
                    ?.substringAfter('/', "")
                    ?.trim()
                    ?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
                    ?: stream.sizeBytes

                val bodyStream = response.body?.byteStream()
                val chunkBuf = ByteArray(rangeBytes)
                var totalRead = 0
                val tReadStart = System.nanoTime()
                var tWarmupEndNs = 0L
                var bytesAtWarmupEnd = 0
                val readDeadlineNs = tReadStart + if (stage >= 2) 4_200_000_000L else 2_400_000_000L

                if (bodyStream != null) {
                    while (totalRead < chunkBuf.size && System.nanoTime() < readDeadlineNs) {
                        val n = bodyStream.read(chunkBuf, totalRead, chunkBuf.size - totalRead)
                        if (n <= 0) break
                        totalRead += n
                        if (warmupDiscardBytes > 0 && tWarmupEndNs == 0L && totalRead >= warmupDiscardBytes) {
                            tWarmupEndNs = System.nanoTime()
                            bytesAtWarmupEnd = totalRead
                        }
                    }
                }
                val tReadEndNs = System.nanoTime()
                val totalReadElapsedNs = (tReadEndNs - tReadStart).coerceAtLeast(1_000_000L)

                if (code == 200) {
                    call.cancel()
                }

                if (totalRead < 8192 && totalFileSize in 1L..50_000L) {
                    if (hostKey != null) telemetry.recordHostFailure(hostKey, serverTtfbMs)
                    return StreamSpeedProbeResult(
                        streamId = stream.id,
                        isDirectHttp = true,
                        tier = StreamSpeedTier.DEAD,
                        score = 0.0,
                        topsisScore = 0.0,
                        latencyMs = serverTtfbMs,
                        serverTtfbMs = serverTtfbMs,
                        httpStatusCode = code,
                        errorNote = "Empty/Stub",
                        probeStage = stage
                    )
                }

                val overallSpeedBps = if (totalRead > 0) {
                    (totalRead.toDouble() * 1_000_000_000.0 / totalReadElapsedNs.toDouble()).toLong()
                } else 0L

                // Warmup-Discarded Tail Goodput (eliminates TCP Slow Start initial burst/ramp distortion!)
                val tailGoodputBps = if (tWarmupEndNs > 0L && totalRead - bytesAtWarmupEnd >= 65_536) {
                    val tailBytes = (totalRead - bytesAtWarmupEnd).toDouble()
                    val tailNs = (tReadEndNs - tWarmupEndNs).coerceAtLeast(1_000_000L).toDouble()
                    (tailBytes * 1_000_000_000.0 / tailNs).toLong()
                } else {
                    overallSpeedBps
                }

                val effectiveSpeedBps = if (stage >= 2) tailGoodputBps else overallSpeedBps
                if (hostKey != null) {
                    telemetry.recordHostSuccess(hostKey, serverTtfbMs, effectiveSpeedBps)
                }

                // Zero-cost structural container header extraction from the already-fetched bytes!
                var discoveredTracks: EmbeddedMediaTracks? = cachedTracks
                if (totalRead >= 64) {
                    val actualBytes = if (totalRead == chunkBuf.size) chunkBuf else chunkBuf.copyOf(totalRead)
                    val headOutcome = MediaContainerHeaderParser.parseContainerHeader(
                        bytes = actualBytes,
                        totalFileSize = totalFileSize,
                        isTailChunk = false
                    )
                    var parsedTracks = headOutcome.tracks
                    if (parsedTracks == null && doFollowSecondaryHeader) {
                        parsedTracks = runCatching {
                            followSecondaryHttpHeaderRanges(finalUrl, stream.proxyHeaders, headOutcome, totalFileSize)
                        }.getOrNull()
                    }
                    if (parsedTracks != null) {
                        // Tier-2 Cluster dialogue sniff on the bytes we already have!
                        parsedTracks = MediaContainerHeaderParser.enrichUndeterminedTracksWithClusterSample(
                            tracks = parsedTracks,
                            clusterBytes = actualBytes
                        )
                        discoveredTracks = parsedTracks
                    }
                }

                val reqBitrate = telemetry.estimateRequiredBitrateBps(
                    sizeBytes = totalFileSize,
                    durationSeconds = discoveredTracks?.durationSeconds,
                    isMovie = isMovie
                )
                val headroom = telemetry.computeHttpHeadroom(
                    tailGoodputBps = tailGoodputBps,
                    fallbackSpeedBps = overallSpeedBps,
                    requiredBitrateBps = reqBitrate
                )
                val topsis = telemetry.computeTopsisSpeedFirstScore(
                    stream = stream,
                    headroomRatio = headroom,
                    latencyMs = serverTtfbMs,
                    isDirectHttp = true,
                    hostKey = hostKey,
                    trackerResponded = true,
                    verifiedPeers = 0,
                    piece0Verified = true,
                    isWarmReady = true,
                    verifiedTracks = discoveredTracks,
                    isDead = false
                )

                val tier = when {
                    headroom >= 3.5 && serverTtfbMs < 1200L -> StreamSpeedTier.EXCELLENT
                    headroom >= 1.8 || (headroom >= 1.3 && serverTtfbMs < 800L) -> StreamSpeedTier.GOOD
                    headroom >= 0.85 -> StreamSpeedTier.FAIR
                    else -> StreamSpeedTier.SLOW
                }

                StreamSpeedProbeResult(
                    streamId = stream.id,
                    isDirectHttp = true,
                    tier = tier,
                    score = topsis,
                    topsisScore = topsis,
                    headroomRatio = headroom,
                    latencyMs = serverTtfbMs,
                    serverTtfbMs = serverTtfbMs,
                    speedBps = effectiveSpeedBps,
                    tailGoodputBps = tailGoodputBps,
                    httpStatusCode = code,
                    piece0Verified = true,
                    isWarmReady = true,
                    finalCdnUrl = finalUrl,
                    discoveredTracks = discoveredTracks,
                    probeStage = stage
                )
            }
        } catch (e: Exception) {
            val elapsedMs = ((System.nanoTime() - tStart) / 1_000_000L).coerceAtLeast(1L)
            telemetry.extractHostKey(effectiveUrl)?.let { telemetry.recordHostFailure(it, elapsedMs) }
            StreamSpeedProbeResult(
                streamId = stream.id,
                isDirectHttp = true,
                tier = StreamSpeedTier.DEAD,
                score = 0.0,
                topsisScore = 0.0,
                latencyMs = elapsedMs,
                serverTtfbMs = elapsedMs,
                errorNote = e.javaClass.simpleName,
                probeStage = stage
            )
        }
    }

    private fun inspectDirectHttpContainer(
        url: String,
        proxyHeaders: Map<String, String>
    ): EmbeddedMediaTracks {
        // Stage 1: Fetch 512 KB head
        val (headBytes, totalSize) = fetchHttpRange(url, 0L, 524_287L, proxyHeaders)
        val headOutcome = MediaContainerHeaderParser.parseContainerHeader(
            bytes = headBytes,
            totalFileSize = totalSize,
            isTailChunk = false
        )
        var parsedTracks = headOutcome.tracks
            ?: followSecondaryHttpHeaderRanges(url, proxyHeaders, headOutcome, totalSize)

        if (parsedTracks != null) {
            // Tier-2 Cluster dialogue sniff if any `und` or implicit `eng` subtitle exists
            val needsSniff = parsedTracks.subtitleTracks.any { sub ->
                sub.trackNumber != null &&
                    (sub.languageCode == "und" || (!sub.isLanguageExplicit && sub.languageCode == "eng"))
            }
            if (needsSniff) {
                val clusterBytes = if (headOutcome.firstClusterOffset != null && headOutcome.firstClusterOffset > 480_000L) {
                    val start = headOutcome.firstClusterOffset
                    val end = if (totalSize > 0L) minOf(totalSize - 1L, start + 262_143L) else start + 262_143L
                    runCatching { fetchHttpRange(url, start, end, proxyHeaders).first }.getOrDefault(headBytes)
                } else {
                    headBytes
                }
                parsedTracks = MediaContainerHeaderParser.enrichUndeterminedTracksWithClusterSample(
                    tracks = parsedTracks,
                    clusterBytes = clusterBytes
                )
            }
            return parsedTracks
        }

        error("تعذر قراءة جدول المسارات المدمجة من هذا الرابط (قد لا يدعم الخادم طلبات Range أو الصيغة غير مدعومة).")
    }

    private fun followSecondaryHttpHeaderRanges(
        url: String,
        proxyHeaders: Map<String, String>,
        headOutcome: MediaContainerHeaderParser.ContainerParseOutcome,
        totalSize: Long
    ): EmbeddedMediaTracks? {
        var effectiveMkvRange = headOutcome.mkvTracksRange

        // Stage 2A-0: Chained secondary MKV SeekHead (depth 2)
        if (effectiveMkvRange == null && headOutcome.chainedSeekHeadRange != null) {
            val cr = headOutcome.chainedSeekHeadRange
            if (totalSize <= 0L || cr.start < totalSize) {
                val endByte = if (totalSize > 0L) minOf(totalSize - 1L, cr.start + cr.length.toLong() - 1L)
                else cr.start + cr.length.toLong() - 1L
                val (slice, _) = fetchHttpRange(url, cr.start, endByte, proxyHeaders)
                val chainedParsed = MediaContainerHeaderParser.parseContainerHeader(slice, totalSize, isTailChunk = true)
                if (chainedParsed.tracks != null) return chainedParsed.tracks
                effectiveMkvRange = chainedParsed.mkvTracksRange
            }
        }

        // Stage 2A: MKV SeekHead exact Tracks offset
        effectiveMkvRange?.let { range ->
            if (totalSize <= 0L || range.start < totalSize) {
                val endByte = if (totalSize > 0L) {
                    minOf(totalSize - 1L, range.start + range.length.toLong() - 1L)
                } else {
                    range.start + range.length.toLong() - 1L
                }
                val (slice, _) = fetchHttpRange(url, range.start, endByte, proxyHeaders)
                val parsed = MediaContainerHeaderParser.parseTargetedSlice(slice, "MKV", headOutcome.durationSeconds)
                if (parsed != null) return parsed
            }
        }

        // Stage 2B: MP4 exact moov offset
        headOutcome.mp4MoovRange?.let { range ->
            if (totalSize <= 0L || range.start < totalSize) {
                val clampedLen = range.length.coerceIn(64 * 1024, 3 * 1024 * 1024).toLong()
                val endByte = if (totalSize > 0L) {
                    minOf(totalSize - 1L, range.start + clampedLen - 1L)
                } else {
                    range.start + clampedLen - 1L
                }
                val (slice, _) = fetchHttpRange(url, range.start, endByte, proxyHeaders)
                val parsed = MediaContainerHeaderParser.parseTargetedSlice(slice, "MP4", headOutcome.durationSeconds)
                if (parsed != null) return parsed
            }
        }

        // Stage 2C: MP4 fallback tail read (1.5 MB)
        if (headOutcome.needsMp4TailMoov && totalSize > 524_288L) {
            val tailStart = (totalSize - 1_572_864L).coerceAtLeast(0L)
            val (tailBytes, _) = fetchHttpRange(url, tailStart, totalSize - 1L, proxyHeaders)
            val parsed = MediaContainerHeaderParser.parseTargetedSlice(tailBytes, "MP4", headOutcome.durationSeconds)
            if (parsed != null) return parsed
        }
        return null
    }

    /** Tier-0C: Real-Debrid `/streaming/mediaInfos/{id}` zero-bandwidth track lookup when RD key is configured. */
    private suspend fun tryRealDebridMediaInfosFallback(url: String): EmbeddedMediaTracks? {
        val client = resolverClient ?: return null
        val prefs = runCatching { preferencesManager?.preferencesFlow?.first() }.getOrNull() ?: return null
        val rdKey = prefs.resolverStates
            .firstOrNull { it.provider == com.streamer.android.data.model.ResolverProvider.REAL_DEBRID && it.apiKey.isNotBlank() }
            ?.apiKey
            ?: return null
        // Extract RD download ID from URLs like `https://xxx.download.real-debrid.com/d/<ID>/file.mkv`
        val match = Regex("""real-debrid\.com/d/([A-Za-z0-9]{10,20})/""").find(url) ?: return null
        val fileId = match.groupValues[1]
        return runCatching {
            client.fetchRealDebridMediaInfos(rdKey, fileId).getOrNull()
        }.getOrNull()
    }

    /** Tier-3: Media3 `MetadataRetriever` fallback for exotic HTTP containers (TS, non-standard MP4/MKV). */
    private suspend fun tryMedia3MetadataRetrieverFallback(url: String): EmbeddedMediaTracks? {
        return withTimeoutOrNull(4_500L) {
            runCatching {
                val future = MetadataRetriever.retrieveMetadata(context, MediaItem.fromUri(Uri.parse(url)))
                val trackGroups = future.get(4, TimeUnit.SECONDS)
                val subs = mutableListOf<EmbeddedTrackInfo>()
                val audios = mutableListOf<EmbeddedTrackInfo>()
                for (i in 0 until trackGroups.length) {
                    val group = trackGroups.get(i)
                    if (group.length == 0) continue
                    val fmt = group.getFormat(0)
                    val normLang = MediaContainerHeaderParser.normalizeIsoCode(fmt.language)
                    val isAr = normLang == "ara"
                    val isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0
                    val isSdh = (fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0
                    when (group.type) {
                        C.TRACK_TYPE_TEXT -> subs.add(
                            EmbeddedTrackInfo(
                                languageCode = normLang,
                                languageNameAr = MediaContainerHeaderParser.displayNameAr(normLang),
                                languageNameEn = MediaContainerHeaderParser.displayNameEn(normLang),
                                trackName = fmt.label,
                                codec = fmt.sampleMimeType?.substringAfterLast('/')?.uppercase(Locale.US) ?: "SUB",
                                isForced = isForced,
                                isArabic = isAr,
                                isHearingImpaired = isSdh,
                                isLanguageExplicit = !fmt.language.isNullOrBlank()
                            )
                        )
                        C.TRACK_TYPE_AUDIO -> audios.add(
                            EmbeddedTrackInfo(
                                languageCode = normLang,
                                languageNameAr = MediaContainerHeaderParser.displayNameAr(normLang),
                                languageNameEn = MediaContainerHeaderParser.displayNameEn(normLang),
                                trackName = fmt.label,
                                codec = fmt.sampleMimeType?.substringAfterLast('/')?.uppercase(Locale.US) ?: "AUDIO",
                                isArabic = isAr
                            )
                        )
                    }
                }
                if (subs.isEmpty() && audios.isEmpty()) null
                else EmbeddedMediaTracks(
                    containerFormat = "MEDIA3",
                    subtitleTracks = subs,
                    audioTracks = audios,
                    isVerifiedFromHeader = true,
                    detectionSource = "MEDIA3"
                )
            }.onFailure { err ->
                Log.d(TAG, "Media3 MetadataRetriever fallback skipped: ${err.message}")
            }.getOrNull()
        }
    }

    private fun fetchHttpRange(
        url: String,
        start: Long,
        end: Long,
        proxyHeaders: Map<String, String>
    ): Pair<ByteArray, Long> {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", "bytes=$start-$end")
            .header("User-Agent", BROWSER_UA)
            .get()
        proxyHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val call = probeHttpClient.newCall(reqBuilder.build())
        call.execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                error("HTTP ${response.code} أثناء فحص رأس الملف")
            }
            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
            if ("text/html" in contentType || "application/json" in contentType) {
                call.cancel()
                error("الرابط أعاد صفحة خطأ بدلاً من ملف الفيديو.")
            }
            val contentRange = response.header("Content-Range")
            val totalSize = contentRange
                ?.substringAfter('/', "")
                ?.trim()
                ?.toLongOrNull()
                ?: response.header("Content-Length")?.toLongOrNull()
                ?: -1L

            val maxBytes = ((end - start + 1L).coerceIn(4096L, 3L * 1024L * 1024L)).toInt()
            val stream = response.body?.byteStream() ?: return ByteArray(0) to totalSize
            val buf = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, total, maxBytes - total)
                if (n <= 0) break
                total += n
            }
            if (response.code == 200) {
                call.cancel()
            }
            return (if (total == maxBytes) buf else buf.copyOf(total)) to totalSize
        }
    }

    // ==================== BEP-15 UDP + BEP-48 HTTP BATCH TRACKER SCRAPE ====================

    private suspend fun batchScrapeTorrentsCombined(
        torrentStreams: List<ResolvedStream>
    ): Map<String, TrackerScrapeStats> = coroutineScope {
        val distinctHashes = torrentStreams
            .mapNotNull { it.infoHash?.trim()?.lowercase(Locale.US) }
            .filter { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            .distinct()

        if (distinctHashes.isEmpty()) return@coroutineScope emptyMap()

        val extraUdpTrackers = torrentStreams
            .flatMap { it.sources }
            .map { it.removePrefix("tracker:").trim() }
            .filter { it.startsWith("udp://", ignoreCase = true) }
            .distinct()
            .take(5)

        val extraHttpScrapeTrackers = torrentStreams
            .flatMap { it.sources }
            .map { it.removePrefix("tracker:").trim() }
            .filter {
                (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) &&
                    it.contains("/announce", ignoreCase = true)
            }
            .map { it.replace("/announce", "/scrape", ignoreCase = true) }
            .distinct()
            .take(4)

        val udpTrackers = (PUBLIC_UDP_TRACKERS + extraUdpTrackers).distinct()
        val aggregated = ConcurrentHashMap<String, TrackerScrapeStats>()

        // Phase 1: Parallel BEP-15 UDP Batch Scrape (74 infoHashes per UDP packet, 2.2s ceiling)
        withTimeoutOrNull(2_200L) {
            udpTrackers.map { trackerUrl ->
                async(Dispatchers.IO) {
                    val chunks = distinctHashes.chunked(74)
                    for (chunk in chunks) {
                        val trackerResults = runCatching {
                            udpScrapeSingleTracker(trackerUrl, chunk)
                        }.getOrElse { emptyMap() }
                        mergeScrapeResults(aggregated, trackerResults)
                    }
                }
            }.awaitAll()
        }

        // Phase 2: Automatic BEP-48 HTTP/HTTPS `/scrape` fallback for any hashes missed by UDP
        val missingHashes = distinctHashes.filter { hash ->
            val existing = aggregated[hash]
            existing == null || (existing.seeders == 0 && existing.leechers == 0)
        }
        if (missingHashes.isNotEmpty()) {
            val httpScrapeUrls = (PUBLIC_HTTP_SCRAPE_TRACKERS + extraHttpScrapeTrackers).distinct()
            withTimeoutOrNull(2_000L) {
                httpScrapeUrls.map { scrapeUrl ->
                    async(Dispatchers.IO) {
                        val chunks = missingHashes.chunked(25)
                        for (chunk in chunks) {
                            val httpRes = runCatching {
                                httpScrapeSingleTracker(scrapeUrl, chunk)
                            }.getOrElse { emptyMap() }
                            mergeScrapeResults(aggregated, httpRes)
                        }
                    }
                }.awaitAll()
            }
        }

        aggregated.toMap()
    }

    private fun mergeScrapeResults(
        target: ConcurrentHashMap<String, TrackerScrapeStats>,
        incomingMap: Map<String, TrackerScrapeStats>
    ) {
        for ((hash, stats) in incomingMap) {
            target.merge(hash, stats) { existing, incoming ->
                TrackerScrapeStats(
                    seeders = maxOf(existing.seeders, incoming.seeders),
                    completed = maxOf(existing.completed, incoming.completed),
                    leechers = maxOf(existing.leechers, incoming.leechers),
                    latencyMs = minOf(existing.latencyMs, incoming.latencyMs)
                )
            }
        }
    }

    /** BEP-15 UDP BitTorrent Batch Tracker Scrape (up to 74 infoHashes per single UDP packet). */
    private fun udpScrapeSingleTracker(
        trackerUrl: String,
        hexHashes: List<String>
    ): Map<String, TrackerScrapeStats> {
        val uri = runCatching { URI(trackerUrl) }.getOrNull() ?: return emptyMap()
        val host = uri.host ?: return emptyMap()
        val port = if (uri.port > 0) uri.port else 80

        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return emptyMap()
        val rng = Random()

        DatagramSocket().use { socket ->
            socket.soTimeout = 1500

            val connectTxId = rng.nextInt()
            val connectReq = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(0x41727101980L)
                putInt(0)
                putInt(connectTxId)
            }.array()

            val t0 = System.nanoTime()
            socket.send(DatagramPacket(connectReq, connectReq.size, address, port))

            val connectRespBuf = ByteArray(64)
            val connectRespPkt = DatagramPacket(connectRespBuf, connectRespBuf.size)
            socket.receive(connectRespPkt)
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            if (connectRespPkt.length < 16) return emptyMap()
            val cbb = ByteBuffer.wrap(connectRespBuf, 0, connectRespPkt.length).order(ByteOrder.BIG_ENDIAN)
            val respAction = cbb.int
            val respTxId = cbb.int
            val connectionId = cbb.long
            if (respAction != 0 || respTxId != connectTxId) return emptyMap()

            val scrapeTxId = rng.nextInt()
            val scrapeReq = ByteBuffer.allocate(16 + 20 * hexHashes.size).order(ByteOrder.BIG_ENDIAN).apply {
                putLong(connectionId)
                putInt(2)
                putInt(scrapeTxId)
                for (hex in hexHashes) {
                    put(hexTo20Bytes(hex))
                }
            }.array()

            val t1 = System.nanoTime()
            socket.send(DatagramPacket(scrapeReq, scrapeReq.size, address, port))

            val scrapeRespBuf = ByteArray(8 + 12 * hexHashes.size + 64)
            val scrapeRespPkt = DatagramPacket(scrapeRespBuf, scrapeRespBuf.size)
            socket.receive(scrapeRespPkt)
            val scrapeRttMs = ((System.nanoTime() - t1) / 1_000_000L).coerceAtLeast(1L)

            if (scrapeRespPkt.length < 8) return emptyMap()
            val sbb = ByteBuffer.wrap(scrapeRespBuf, 0, scrapeRespPkt.length).order(ByteOrder.BIG_ENDIAN)
            val sAction = sbb.int
            val sTxId = sbb.int
            if (sAction != 2 || sTxId != scrapeTxId) return emptyMap()

            val count = minOf(hexHashes.size, (scrapeRespPkt.length - 8) / 12)
            val out = HashMap<String, TrackerScrapeStats>(count)
            val bestRtt = minOf(rttMs, scrapeRttMs)
            for (i in 0 until count) {
                val seeders = sbb.int.coerceAtLeast(0)
                val completed = sbb.int.coerceAtLeast(0)
                val leechers = sbb.int.coerceAtLeast(0)
                out[hexHashes[i]] = TrackerScrapeStats(
                    seeders = seeders,
                    completed = completed,
                    leechers = leechers,
                    latencyMs = bestRtt
                )
            }
            return out
        }
    }

    /** BEP-48 HTTP/HTTPS BitTorrent Batch Scrape fallback with compact Bencode decoder. */
    private fun httpScrapeSingleTracker(
        scrapeBaseUrl: String,
        hexHashes: List<String>
    ): Map<String, TrackerScrapeStats> {
        val query = hexHashes.joinToString("&") { hex ->
            "info_hash=${percentEncode20Bytes(hexTo20Bytes(hex))}"
        }
        val sep = if (scrapeBaseUrl.contains('?')) "&" else "?"
        val fullUrl = "$scrapeBaseUrl$sep$query"
        val req = Request.Builder()
            .url(fullUrl)
            .header("User-Agent", "qBittorrent/4.6.4")
            .get()
            .build()

        val t0 = System.nanoTime()
        probeHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val bodyBytes = resp.body?.bytes() ?: return emptyMap()
            return parseBencodedScrapeResponse(bodyBytes, rttMs)
        }
    }

    private fun parseBencodedScrapeResponse(data: ByteArray, rttMs: Long): Map<String, TrackerScrapeStats> {
        val out = HashMap<String, TrackerScrapeStats>()
        val idxRef = intArrayOf(0)
        val root = decodeBencode(data, idxRef) as? Map<*, *> ?: return emptyMap()
        val files = root["files"] as? Map<*, *> ?: return emptyMap()
        for ((k, v) in files) {
            val hashBytes = (k as? ByteArray) ?: continue
            if (hashBytes.size != 20) continue
            val dict = v as? Map<*, *> ?: continue
            val complete = (dict["complete"] as? Long)?.toInt()?.coerceAtLeast(0) ?: 0
            val downloaded = (dict["downloaded"] as? Long)?.toInt()?.coerceAtLeast(0) ?: 0
            val incomplete = (dict["incomplete"] as? Long)?.toInt()?.coerceAtLeast(0) ?: 0
            val hex = hashBytes.joinToString("") { "%02x".format(it) }
            out[hex] = TrackerScrapeStats(
                seeders = complete,
                completed = downloaded,
                leechers = incomplete,
                latencyMs = rttMs
            )
        }
        return out
    }

    private fun decodeBencode(data: ByteArray, idx: IntArray, rawDictKeys: Boolean = false): Any? {
        if (idx[0] >= data.size) return null
        return when (data[idx[0]].toInt().toChar()) {
            'i' -> {
                idx[0]++
                val start = idx[0]
                while (idx[0] < data.size && data[idx[0]].toInt().toChar() != 'e') idx[0]++
                val num = String(data, start, idx[0] - start, StandardCharsets.US_ASCII).toLongOrNull() ?: 0L
                if (idx[0] < data.size) idx[0]++
                num
            }
            'l' -> {
                idx[0]++
                val list = mutableListOf<Any?>()
                while (idx[0] < data.size && data[idx[0]].toInt().toChar() != 'e') {
                    list.add(decodeBencode(data, idx))
                }
                if (idx[0] < data.size) idx[0]++
                list
            }
            'd' -> {
                idx[0]++
                val map = LinkedHashMap<Any, Any?>()
                while (idx[0] < data.size && data[idx[0]].toInt().toChar() != 'e') {
                    val keyBytes = decodeBencodeBytes(data, idx) ?: break
                    val keyStr = String(keyBytes, StandardCharsets.ISO_8859_1)
                    val isFilesDict = keyStr == "files"
                    val value = decodeBencode(data, idx, rawDictKeys = isFilesDict)
                    map[if (rawDictKeys) keyBytes else keyStr] = value
                }
                if (idx[0] < data.size) idx[0]++
                map
            }
            in '0'..'9' -> decodeBencodeBytes(data, idx)?.let { String(it, StandardCharsets.ISO_8859_1) }
            else -> null
        }
    }

    private fun decodeBencodeBytes(data: ByteArray, idx: IntArray): ByteArray? {
        val start = idx[0]
        while (idx[0] < data.size && data[idx[0]].toInt().toChar() != ':') idx[0]++
        if (idx[0] >= data.size) return null
        val len = String(data, start, idx[0] - start, StandardCharsets.US_ASCII).toIntOrNull() ?: return null
        idx[0]++
        if (len < 0 || idx[0] + len > data.size) return null
        val slice = data.copyOfRange(idx[0], idx[0] + len)
        idx[0] += len
        return slice
    }

    private fun buildStage1TorrentProbeResult(
        stream: ResolvedStream,
        live: TrackerScrapeStats?,
        isMovie: Boolean,
        cachedTracks: EmbeddedMediaTracks?
    ): StreamSpeedProbeResult {
        val responded = live != null
        val liveSeeds = live?.seeders
        val liveLeechers = live?.leechers
        val effectiveSeeds = liveSeeds ?: stream.seeders
        val effectiveLeechers = liveLeechers ?: (effectiveSeeds / 3)
        val rtt = live?.latencyMs ?: -1L
        val hash = stream.infoHash.orEmpty().lowercase(Locale.US)
        val isWarm = torrentEngine.isHashWarmReady(hash)
        val hostKey = if (hash.isNotBlank()) "p2p_${hash.take(12)}" else null

        val isDead = (responded && liveSeeds == 0 && (liveLeechers ?: 0) == 0) || effectiveSeeds <= 0
        val reqBitrate = telemetry.estimateRequiredBitrateBps(
            sizeBytes = stream.sizeBytes,
            durationSeconds = cachedTracks?.durationSeconds,
            isMovie = isMovie
        )
        val headroom = telemetry.computeP2pSwarmHeadroom(
            seeders = effectiveSeeds,
            leechers = effectiveLeechers,
            verifiedLivePeers = if (isWarm) maxOf(2, effectiveSeeds.coerceAtMost(8)) else 0,
            piece0Verified = isWarm,
            measuredProbeSpeedBps = 0L,
            requiredBitrateBps = reqBitrate
        )
        val topsis = telemetry.computeTopsisSpeedFirstScore(
            stream = stream,
            headroomRatio = headroom,
            latencyMs = rtt,
            isDirectHttp = false,
            hostKey = hostKey,
            trackerResponded = responded,
            verifiedPeers = if (isWarm) 2 else 0,
            piece0Verified = isWarm,
            isWarmReady = isWarm,
            verifiedTracks = cachedTracks,
            isDead = isDead
        )

        val tier = when {
            isDead -> StreamSpeedTier.DEAD
            headroom >= 3.0 && effectiveSeeds >= 25 -> StreamSpeedTier.EXCELLENT
            headroom >= 1.5 && effectiveSeeds >= 8 -> StreamSpeedTier.GOOD
            effectiveSeeds >= 3 -> StreamSpeedTier.FAIR
            else -> StreamSpeedTier.SLOW
        }

        return StreamSpeedProbeResult(
            streamId = stream.id,
            isDirectHttp = false,
            tier = tier,
            score = topsis,
            topsisScore = topsis,
            headroomRatio = headroom,
            latencyMs = rtt,
            speedBps = 0L,
            liveSeeders = liveSeeds,
            liveLeechers = liveLeechers,
            trackerResponded = responded,
            piece0Verified = isWarm,
            isWarmReady = isWarm,
            discoveredTracks = cachedTracks,
            probeStage = 1
        )
    }

    private fun hexTo20Bytes(hex: String): ByteArray {
        val out = ByteArray(20)
        for (i in 0 until 20) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun percentEncode20Bytes(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if ((v in 'a'.code..'z'.code) || (v in 'A'.code..'Z'.code) || (v in '0'.code..'9'.code) ||
                v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
            ) {
                sb.append(v.toChar())
            } else {
                sb.append(String.format(Locale.US, "%%%02X", v))
            }
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "StreamSpeedTrackProber"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val PUBLIC_UDP_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://tracker-udp.gbitt.info:80/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.nyaa.vc:6969/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.filemail.com:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce"
        )

        private val PUBLIC_HTTP_SCRAPE_TRACKERS = listOf(
            "http://tracker.opentrackr.org:1337/scrape",
            "http://tracker.gbitt.info:80/scrape",
            "https://tracker.tamersunion.org:443/scrape",
            "http://tracker.dler.org:6969/scrape"
        )
    }
}
