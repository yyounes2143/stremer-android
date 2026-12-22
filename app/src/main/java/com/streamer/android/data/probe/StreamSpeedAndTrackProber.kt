package com.streamer.android.data.probe

import android.content.Context
import android.util.Log
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.StreamSpeedTier
import com.streamer.android.data.power.putBounded
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Streamer v4.0 Lightweight Manual-Only Fast Link Prober.
 *
 * Strictly invoked ONLY when the user taps «فحص الأسرع ⚡» (never automatically on screen open!):
 * - P2P Torrents: Fast BEP-15 UDP Batch Tracker Scrape (74 infoHashes/packet across verified live trackers)
 *   + BEP-48 HTTP/HTTPS `/scrape` fallback + Qiu-Srikant Swarm Headroom + Fixed-Ideal TOPSIS.
 * - Direct HTTP / Debrid: Fast 64 KB Server-TTFB probe (`EventListener`) with `[RD download]` uncached guard
 *   and 302 CDN URL caching.
 * - ZERO heavy Piece-0 downloads, ZERO MKV/MP4 header probing, ZERO embedded subtitle detection!
 */
class StreamSpeedAndTrackProber(
    private val context: Context,
    baseOkHttpClient: OkHttpClient,
    private val telemetry: AdaptiveTelemetryAndTopsis
) {
    private val probeHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val prewarmHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .writeTimeout(2_500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val finalCdnUrlCache = ConcurrentHashMap<String, String>()

    fun getCachedFinalCdnUrl(originalUrl: String?): String? {
        if (originalUrl.isNullOrBlank()) return null
        return finalCdnUrlCache[originalUrl]
    }

    fun clearCaches() {
        finalCdnUrlCache.clear()
    }

    /**
     * Zero-body HTTP pre-warm: resolves 302 redirects and warms DNS + TCP + TLS in OkHttp's
     * shared connection pool so ExoPlayer/MPV hit the final CDN immediately on Play tap!
     */
    suspend fun prewarmHttpRedirect(
        originalUrl: String,
        headers: Map<String, String> = emptyMap()
    ): String? = withContext(Dispatchers.IO) {
        val clean = originalUrl.trim()
        if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) {
            return@withContext null
        }
        finalCdnUrlCache[clean]?.let { return@withContext it }

        val headReq = Request.Builder()
            .url(clean)
            .header("User-Agent", BROWSER_UA)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .head()
            .build()

        val headFinal = runCatching {
            prewarmHttpClient.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) resp.request.url.toString() else null
            }
        }.getOrNull()

        if (!headFinal.isNullOrBlank()) {
            finalCdnUrlCache.putBounded(clean, headFinal, 150)
            return@withContext headFinal
        }

        // Fallback: 1-byte Range GET for CDNs that reject HEAD (405/403)
        val rangeReq = Request.Builder()
            .url(clean)
            .header("User-Agent", BROWSER_UA)
            .header("Range", "bytes=0-0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()

        val rangeCall = prewarmHttpClient.newCall(rangeReq)
        val rangeFinal = runCatching {
            rangeCall.execute().use { resp ->
                val finalUrl = if (resp.isSuccessful || resp.code == 206) resp.request.url.toString() else null
                if (resp.code == 200) rangeCall.cancel()
                finalUrl
            }
        }.getOrNull()

        if (!rangeFinal.isNullOrBlank()) {
            finalCdnUrlCache.putBounded(clean, rangeFinal, 150)
        }
        rangeFinal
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

    /**
     * Fast single-stage batch speed probe (completes in ~1.5–2.5s for 40+ links).
     */
    suspend fun runManualFastSpeedProbe(
        streams: List<ResolvedStream>,
        isMovie: Boolean = false,
        onStreamProbed: (StreamSpeedProbeResult) -> Unit
    ): Map<String, StreamSpeedProbeResult> = withContext(Dispatchers.IO) {
        if (streams.isEmpty()) return@withContext emptyMap()
        telemetry.ensureLoaded()

        val results = ConcurrentHashMap<String, StreamSpeedProbeResult>()
        val uncachedDebrid = streams.filter { it.isUncachedDebridDownload }
        val directHttp = streams.filter { !it.isUncachedDebridDownload && isDirectHttpStream(it) }
        val torrents = streams.filter { !it.isUncachedDebridDownload && !isDirectHttpStream(it) && !it.infoHash.isNullOrBlank() }
        val others = streams.filter { !it.isUncachedDebridDownload && !isDirectHttpStream(it) && it.infoHash.isNullOrBlank() }

        coroutineScope {
            val uncachedJob = async {
                for (s in uncachedDebrid) {
                    val res = StreamSpeedProbeResult(
                        streamId = s.id,
                        isDirectHttp = true,
                        tier = StreamSpeedTier.FAIR,
                        score = 18.0,
                        topsisScore = 18.0,
                        errorNote = "يتطلب كاش Debrid",
                        probeStage = 1
                    )
                    results[s.id] = res
                    onStreamProbed(res)
                }
            }

            val httpSem = Semaphore(4)
            val httpJobs = directHttp.map { stream ->
                async {
                    val res = httpSem.withPermit { probeDirectHttpQuick(stream, isMovie) }
                    results[stream.id] = res
                    onStreamProbed(res)
                }
            }

            val torrentJob = async {
                if (torrents.isNotEmpty()) {
                    val hashToLive = batchScrapeTorrentsCombined(torrents)
                    for (stream in torrents) {
                        val hashLower = stream.infoHash.orEmpty().trim().lowercase(Locale.US)
                        val res = buildTorrentProbeResult(stream, hashToLive[hashLower], isMovie)
                        results[stream.id] = res
                        onStreamProbed(res)
                    }
                }
            }

            val otherJob = async {
                for (s in others) {
                    val res = StreamSpeedProbeResult(
                        streamId = s.id,
                        isDirectHttp = false,
                        tier = StreamSpeedTier.FAIR,
                        score = 15.0,
                        topsisScore = 15.0,
                        errorNote = "رابط خارجي",
                        probeStage = 1
                    )
                    results[s.id] = res
                    onStreamProbed(res)
                }
            }

            uncachedJob.await()
            httpJobs.awaitAll()
            torrentJob.await()
            otherJob.await()
        }

        results.toMap()
    }

    private fun isDirectHttpStream(stream: ResolvedStream): Boolean {
        val u = stream.url ?: return false
        return (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) &&
            !stream.isWebEmbed
    }

    private suspend fun probeDirectHttpQuick(
        stream: ResolvedStream,
        isMovie: Boolean
    ): StreamSpeedProbeResult {
        val origUrl = stream.url ?: return StreamSpeedProbeResult(
            streamId = stream.id,
            isDirectHttp = true,
            tier = StreamSpeedTier.DEAD,
            score = 0.0,
            topsisScore = 0.0,
            errorNote = "No URL"
        )
        val effectiveUrl = finalCdnUrlCache[origUrl] ?: origUrl
        val rangeBytes = 65_536
        val collector = ServerTtfbCollector()
        val clientWithEvents = probeHttpClient.newBuilder().eventListener(collector).build()

        val tStart = System.nanoTime()
        val reqBuilder = Request.Builder()
            .url(effectiveUrl)
            .header("Range", "bytes=0-${rangeBytes - 1}")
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

                if ((!response.isSuccessful && code != 206) ||
                    "text/html" in contentType || "application/json" in contentType || "text/plain" in contentType
                ) {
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
                        errorNote = "HTTP $code"
                    )
                }

                if (finalUrl != origUrl) finalCdnUrlCache.putBounded(origUrl, finalUrl, 150)

                val totalFileSize = response.header("Content-Range")
                    ?.substringAfter('/', "")?.trim()?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
                    ?: stream.sizeBytes

                val bodyStream = response.body?.byteStream()
                val buf = ByteArray(16 * 1024)
                var totalRead = 0
                val tReadStart = System.nanoTime()
                val deadlineNs = tReadStart + 2_200_000_000L
                if (bodyStream != null) {
                    while (totalRead < rangeBytes && System.nanoTime() < deadlineNs) {
                        val n = bodyStream.read(buf, 0, minOf(buf.size, rangeBytes - totalRead))
                        if (n <= 0) break
                        totalRead += n
                    }
                }
                val readNs = (System.nanoTime() - tReadStart).coerceAtLeast(1_000_000L)
                if (code == 200) call.cancel()

                val speedBps = if (totalRead > 0) {
                    (totalRead.toDouble() * 1_000_000_000.0 / readNs.toDouble()).toLong()
                } else 0L

                if (hostKey != null) telemetry.recordHostSuccess(hostKey, serverTtfbMs, speedBps)

                val reqBitrate = telemetry.estimateRequiredBitrateBps(totalFileSize, null, isMovie)
                val headroom = telemetry.computeHttpHeadroom(speedBps, speedBps, reqBitrate)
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
                    verifiedTracks = null,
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
                    speedBps = speedBps,
                    tailGoodputBps = speedBps,
                    httpStatusCode = code,
                    finalCdnUrl = finalUrl,
                    probeStage = 1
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
                errorNote = e.javaClass.simpleName
            )
        }
    }

    private suspend fun batchScrapeTorrentsCombined(
        torrentStreams: List<ResolvedStream>
    ): Map<String, TrackerScrapeStats> = coroutineScope {
        val uniqueHashes = torrentStreams
            .mapNotNull { it.infoHash?.trim()?.lowercase(Locale.US) }
            .filter { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            .distinct()
        if (uniqueHashes.isEmpty()) return@coroutineScope emptyMap()

        val merged = ConcurrentHashMap<String, TrackerScrapeStats>()

        val udpTrackers = (VerifiedPublicTrackers.LIVE_UDP_TRACKERS + torrentStreams
            .flatMap { it.sources }
            .filter { it.startsWith("tracker:udp://", ignoreCase = true) }
            .map { it.substringAfter("tracker:") })
            .filter { tr -> VerifiedPublicTrackers.DEAD_TRACKER_HOSTS.none { tr.contains(it, ignoreCase = true) } }
            .distinct()
            .take(10)

        val udpJobs = udpTrackers.map { trackerUrl ->
            async(Dispatchers.IO) {
                val res = com.streamer.android.data.remote.runCatchingNonCancellable {
                    scrapeSingleUdpTracker(trackerUrl, uniqueHashes)
                }.getOrNull()
                res?.forEach { (hash, stats) ->
                    merged.compute(hash) { _, existing ->
                        if (existing == null || stats.seeders > existing.seeders ||
                            (stats.seeders == existing.seeders && stats.latencyMs < existing.latencyMs)
                        ) stats else existing
                    }
                }
            }
        }

        // Wait up to 1.0s for fast UDP trackers, then overlap HTTP/HTTPS BEP-48 fallback
        // while capping slow/dead UDP trackers at 1.8s total instead of stalling 3.2s+ sequentially.
        val udpHeadstartDone = kotlinx.coroutines.withTimeoutOrNull(1_000L) {
            udpJobs.awaitAll()
            true
        } ?: false

        val missingHashes = uniqueHashes.filter { !merged.containsKey(it) }
        val httpJobs = if (missingHashes.isNotEmpty()) {
            VerifiedPublicTrackers.LIVE_HTTP_SCRAPE_TRACKERS.map { scrapeUrl ->
                async(Dispatchers.IO) {
                    val res = com.streamer.android.data.remote.runCatchingNonCancellable {
                        scrapeSingleHttpTracker(scrapeUrl, missingHashes.take(40))
                    }.getOrNull()
                    res?.forEach { (hash, stats) ->
                        merged.compute(hash) { _, existing ->
                            if (existing == null || stats.seeders > existing.seeders) stats else existing
                        }
                    }
                }
            }
        } else {
            emptyList()
        }

        if (!udpHeadstartDone) {
            kotlinx.coroutines.withTimeoutOrNull(800L) { udpJobs.awaitAll() }
            udpJobs.forEach { it.cancel() }
        }
        if (httpJobs.isNotEmpty()) {
            kotlinx.coroutines.withTimeoutOrNull(2_500L) { httpJobs.awaitAll() }
            httpJobs.forEach { it.cancel() }
        }

        merged
    }

    private fun buildTorrentProbeResult(
        stream: ResolvedStream,
        live: TrackerScrapeStats?,
        isMovie: Boolean
    ): StreamSpeedProbeResult {
        val hash = stream.infoHash.orEmpty().trim().lowercase(Locale.US)
        val effectiveSeeds = live?.seeders ?: stream.seeders
        val effectiveLeechers = live?.leechers ?: 0
        val latencyMs = live?.latencyMs ?: 0L
        val trackerResponded = live != null

        val reqBitrate = telemetry.estimateRequiredBitrateBps(stream.sizeBytes, null, isMovie)
        val headroom = telemetry.computeP2pSwarmHeadroom(
            seeders = effectiveSeeds,
            leechers = effectiveLeechers,
            verifiedLivePeers = 0,
            piece0Verified = false,
            measuredProbeSpeedBps = 0L,
            requiredBitrateBps = reqBitrate
        )
        val isDead = trackerResponded && effectiveSeeds == 0 && effectiveLeechers == 0
        val topsis = telemetry.computeTopsisSpeedFirstScore(
            stream = stream,
            headroomRatio = headroom,
            latencyMs = latencyMs,
            isDirectHttp = false,
            hostKey = "p2p_${hash.take(12)}",
            trackerResponded = trackerResponded,
            verifiedPeers = 0,
            piece0Verified = false,
            isWarmReady = false,
            verifiedTracks = null,
            isDead = isDead
        )

        val tier = when {
            isDead -> StreamSpeedTier.DEAD
            effectiveSeeds >= 35 && headroom >= 2.2 -> StreamSpeedTier.EXCELLENT
            effectiveSeeds >= 12 || headroom >= 1.5 -> StreamSpeedTier.GOOD
            effectiveSeeds >= 3 -> StreamSpeedTier.FAIR
            effectiveSeeds >= 1 -> StreamSpeedTier.SLOW
            else -> StreamSpeedTier.DEAD
        }

        return StreamSpeedProbeResult(
            streamId = stream.id,
            isDirectHttp = false,
            tier = tier,
            score = topsis,
            topsisScore = topsis,
            headroomRatio = headroom,
            latencyMs = latencyMs,
            liveSeeders = live?.seeders,
            liveLeechers = live?.leechers,
            trackerResponded = trackerResponded,
            probeStage = 1
        )
    }

    private suspend fun scrapeSingleUdpTracker(
        trackerUrl: String,
        hashes: List<String>
    ): Map<String, TrackerScrapeStats> {
        val uri = URI(trackerUrl)
        val host = uri.host ?: return emptyMap()
        val port = if (uri.port > 0) uri.port else 80
        val addr = InetAddress.getByName(host)
        val out = HashMap<String, TrackerScrapeStats>()

        val socket = DatagramSocket()
        val handle = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
            runCatching { socket.close() }
        }
        try {
            socket.use { s ->
                s.soTimeout = 1_200
                val rng = Random()
                val txId1 = rng.nextInt()
                val connReq = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                    putLong(0x41727101980L)
                    putInt(0)
                    putInt(txId1)
                }.array()
                val t0 = System.nanoTime()
                s.send(DatagramPacket(connReq, connReq.size, addr, port))

                val connBuf = ByteArray(64)
                val connRespPkt = DatagramPacket(connBuf, connBuf.size)
                s.receive(connRespPkt)
                val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                if (connRespPkt.length < 16) return emptyMap()
                val connResp = ByteBuffer.wrap(connBuf, 0, connRespPkt.length).order(ByteOrder.BIG_ENDIAN)
                val action1 = connResp.int
                val rxTxId1 = connResp.int
                if (action1 != 0 || rxTxId1 != txId1) return emptyMap()
                val connectionId = connResp.long

                for (chunk in hashes.chunked(74)) {
                    val txId2 = rng.nextInt()
                    val scrapeReq = ByteBuffer.allocate(16 + chunk.size * 20).order(ByteOrder.BIG_ENDIAN).apply {
                        putLong(connectionId)
                        putInt(2)
                        putInt(txId2)
                        chunk.forEach { put(hexToBytes(it)) }
                    }.array()
                    s.send(DatagramPacket(scrapeReq, scrapeReq.size, addr, port))

                    val respBuf = ByteArray(8 + chunk.size * 12 + 64)
                    val respPkt = DatagramPacket(respBuf, respBuf.size)
                    s.receive(respPkt)
                    if (respPkt.length < 8 + chunk.size * 12) continue
                    val resp = ByteBuffer.wrap(respBuf, 0, respPkt.length).order(ByteOrder.BIG_ENDIAN)
                    val action2 = resp.int
                    val rxTxId2 = resp.int
                    if (action2 != 2 || rxTxId2 != txId2) continue
                    for (hash in chunk) {
                        val seeders = resp.int.coerceAtLeast(0)
                        val completed = resp.int.coerceAtLeast(0)
                        val leechers = resp.int.coerceAtLeast(0)
                        out[hash] = TrackerScrapeStats(seeders, completed, leechers, latencyMs)
                    }
                }
            }
        } finally {
            handle?.dispose()
        }
        return out
    }

    private fun scrapeSingleHttpTracker(
        scrapeBaseUrl: String,
        hashes: List<String>
    ): Map<String, TrackerScrapeStats> {
        val query = hashes.joinToString("&") { h -> "info_hash=${percentEncodeHexHash(h)}" }
        val fullUrl = if (scrapeBaseUrl.contains('?')) "$scrapeBaseUrl&$query" else "$scrapeBaseUrl?$query"
        val t0 = System.nanoTime()
        val req = Request.Builder().url(fullUrl).header("User-Agent", BROWSER_UA).get().build()
        return probeHttpClient.newCall(req).execute().use { resp ->
            val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            if (!resp.isSuccessful) return emptyMap()
            val raw = resp.body?.bytes() ?: return emptyMap()
            parseBencodedHttpScrapeResponse(raw, hashes, latencyMs)
        }
    }

    private fun parseBencodedHttpScrapeResponse(
        raw: ByteArray,
        hashes: List<String>,
        latencyMs: Long
    ): Map<String, TrackerScrapeStats> {
        val out = HashMap<String, TrackerScrapeStats>()
        val text = String(raw, StandardCharsets.ISO_8859_1)
        for (hash in hashes) {
            val rawKey = String(hexToBytes(hash), StandardCharsets.ISO_8859_1)
            val idx = text.indexOf(rawKey)
            if (idx < 0) continue
            val window = text.substring(idx + rawKey.length, minOf(text.length, idx + rawKey.length + 140))
            val seeders = Regex("""8:completei(\d+)e""").find(window)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val leechers = Regex("""10:incompletei(\d+)e""").find(window)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val completed = Regex("""10:downloadedi(\d+)e""").find(window)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            out[hash] = TrackerScrapeStats(seeders, completed, leechers, latencyMs)
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(20)
        for (i in 0 until 20) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun percentEncodeHexHash(hex: String): String {
        val sb = StringBuilder(60)
        for (i in 0 until 40 step 2) {
            sb.append('%').append(hex[i]).append(hex[i + 1])
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "StreamSpeedProber"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}
