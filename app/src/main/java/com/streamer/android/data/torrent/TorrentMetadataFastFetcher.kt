package com.streamer.android.data.torrent

import android.util.Log
import com.streamer.android.data.probe.subtitle.BencodeTorrentParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class TorrentFileAcquireResult(
    val bytes: ByteArray,
    val record: CachedTorrentRecord,
    val elapsedMs: Long
)

/**
 * Multi-tier `.torrent` metadata fast-fetcher & cryptographic verifier:
 *
 * - **Tier 0 (0ms)**: Instant hit from persistent LRU [TorrentFileCacheStore] (RAM + Disk).
 * - **Tier 1 (~180–900ms)**: Parallel race across expanded public HTTPS `.torrent` caches +
 *   direct `.torrent` URLs from stream sources, verified cryptographically with SHA-1!
 * - **Tier 2 (On-Demand Peer Rescue)**: Optional bounded `ut_metadata` extraction from live P2P peers
 *   (downloading 0 bytes of video data), immediately persisted to [TorrentFileCacheStore] so every
 *   subsequent stream, seek, download, or pack inspection skips DHT/metadata completely!
 */
object TorrentMetadataFastFetcher {
    private const val TAG = "TorrentMetaFastFetch"
    private const val MAX_TORRENT_BYTES = 12 * 1024 * 1024 // 12 MB safety cap
    private const val READ_BUF_BYTES = 16 * 1024
    private val INFO_KEY_BYTES = "4:info".toByteArray(Charsets.US_ASCII)

    private data class MirrorFetchHit(
        val url: String,
        val bytes: ByteArray,
        val parsedMeta: BencodeTorrentParser.ParsedTorrentMeta
    )

    private val fastClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 8
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2200, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun buildMirrorUrls(
        infoHash: String,
        extraSources: List<String> = emptyList()
    ): List<String> {
        val upper = infoHash.trim().uppercase(Locale.US)
        if (!upper.matches(Regex("^[0-9A-F]{40}$"))) return emptyList()

        val directFromSources = extraSources
            .map { it.trim() }
            .filter { src ->
                (src.startsWith("http://", true) || src.startsWith("https://", true)) &&
                    (src.contains(".torrent", true) || src.contains("/torrent/", true))
            }

        val publicMirrors = listOf(
            "https://itorrents.org/torrent/$upper.torrent",
            "https://btcache.me/torrent/$upper",
            "https://torrage.info/torrent.php?h=$upper",
            "https://watercache.libertycorp.org/get/$upper/file.torrent"
        )
        return (directFromSources + publicMirrors).distinct()
    }

    private fun containsAsciiBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        val limit = haystack.size - needle.size
        if (limit < 0 || needle.isEmpty()) return false
        val first = needle[0]
        var i = 0
        while (i <= limit) {
            if (haystack[i] == first) {
                var matched = true
                var j = 1
                while (j < needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                    j++
                }
                if (matched) return true
            }
            i++
        }
        return false
    }

    /**
     * Validates that raw downloaded bytes look like a genuine bencoded `.torrent` metainfo dictionary
     * containing an `info` dictionary (rejects HTML error pages / Cloudflare interstitials instantly
     * without allocating a multi-MB String copy).
     */
    internal fun isLikelyValidTorrentBencode(bytes: ByteArray): Boolean {
        if (bytes.size < 32 || bytes.size > MAX_TORRENT_BYTES) return false
        if (bytes[0] != 'd'.code.toByte() || bytes[bytes.size - 1] != 'e'.code.toByte()) return false
        return containsAsciiBytes(bytes, INFO_KEY_BYTES)
    }

    /**
     * Cryptographically verifies that [bytes] is a valid bencoded `.torrent` whose `info` dictionary
     * SHA-1 hash equals [expectedInfoHash].
     */
    internal fun isVerifiedTorrentForHash(bytes: ByteArray, expectedInfoHash: String): Boolean {
        if (!isLikelyValidTorrentBencode(bytes)) return false
        val cleanHash = TorrentFileCacheStore.normalizeHash(expectedInfoHash) ?: return false
        return BencodeTorrentParser.parseFullTorrentFile(bytes, expectedInfoHashHex = cleanHash) != null
    }

    /**
     * Tier 0 + Tier 1 fast fetch: returns cached `.torrent` bytes in 0ms if already stored,
     * otherwise races public HTTPS `.torrent` mirrors in parallel within [timeoutMs], cancels
     * losing OkHttp calls immediately, and persists any SHA-1-verified winner without re-parsing.
     */
    suspend fun fetchTorrentFileBytes(
        infoHash: String,
        timeoutMs: Long = 2_200L,
        extraSources: List<String> = emptyList()
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cleanHash = TorrentFileCacheStore.normalizeHash(infoHash) ?: return@withContext null

        // Tier 0: 0ms RAM / Disk LRU cache hit!
        TorrentFileCacheStore.getCachedBytes(cleanHash)?.let { return@withContext it }

        val urls = buildMirrorUrls(cleanHash, extraSources)
        if (urls.isEmpty()) return@withContext null

        val activeCalls = ConcurrentHashMap.newKeySet<Call>()
        val raced = try {
            withTimeoutOrNull(timeoutMs) {
                coroutineScope {
                    val jobs = urls.map { url ->
                        async { fetchSingleMirror(url, cleanHash, activeCalls) }
                    }
                    try {
                        var winner: MirrorFetchHit? = null
                        val remaining = jobs.toMutableList()
                        while (remaining.isNotEmpty() && winner == null) {
                            val result = select<Pair<kotlinx.coroutines.Deferred<MirrorFetchHit?>, MirrorFetchHit?>> {
                                remaining.forEach { d ->
                                    d.onAwait { hit -> d to hit }
                                }
                            }
                            remaining.remove(result.first)
                            if (result.second != null) {
                                winner = result.second
                            }
                        }
                        winner
                    } finally {
                        jobs.forEach { it.cancel() }
                        activeCalls.forEach { call -> runCatching { call.cancel() } }
                    }
                }
            }
        } finally {
            activeCalls.forEach { call -> runCatching { call.cancel() } }
            activeCalls.clear()
        }

        if (raced != null) {
            val tier = if (extraSources.any { it.equals(raced.url, ignoreCase = true) }) {
                TorrentFetchTier.DIRECT_URL
            } else {
                TorrentFetchTier.HTTPS_MIRROR
            }
            TorrentFileCacheStore.putPreVerifiedTorrentBytes(
                infoHash = cleanHash,
                rawBytes = raced.bytes,
                parsedMeta = raced.parsedMeta,
                sourceTier = tier
            )
            raced.bytes
        } else {
            null
        }
    }

    /**
     * Full multi-tier `.torrent` acquisition used by the per-link & batch "جلب .torrent" UI actions:
     * 1) Tier 0: Local persistent cache (0ms)
     * 2) Tier 1: Parallel HTTPS mirror race with SHA-1 verification (~200–900ms)
     * 3) Tier 2 (optional): Live peer `ut_metadata` rescue (0 bytes of video downloaded!)
     */
    suspend fun acquireAndCacheTorrentFile(
        infoHash: String,
        extraSources: List<String> = emptyList(),
        mirrorTimeoutMs: Long = 2_400L,
        onStageChange: (TorrentFetchStage) -> Unit = {},
        peerMetadataRescue: (suspend (String) -> ByteArray?)? = null
    ): TorrentFileAcquireResult? = withContext(Dispatchers.IO) {
        val cleanHash = TorrentFileCacheStore.normalizeHash(infoHash) ?: return@withContext null
        val t0 = System.currentTimeMillis()

        // Tier 0: Persistent cache
        onStageChange(TorrentFetchStage.CHECKING_CACHE)
        val cachedBytes = TorrentFileCacheStore.getCachedBytes(cleanHash)
        val cachedRecord = if (cachedBytes != null) TorrentFileCacheStore.getCachedSummary(cleanHash) else null
        if (cachedBytes != null && cachedRecord != null) {
            return@withContext TorrentFileAcquireResult(
                bytes = cachedBytes,
                record = cachedRecord.copy(sourceTier = TorrentFetchTier.CACHE),
                elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            )
        }

        // Tier 1: Expanded parallel HTTPS mirrors
        onStageChange(TorrentFetchStage.RACING_MIRRORS)
        val mirrorBytes = fetchTorrentFileBytes(
            infoHash = cleanHash,
            timeoutMs = mirrorTimeoutMs,
            extraSources = extraSources
        )
        if (mirrorBytes != null) {
            val rec = TorrentFileCacheStore.getCachedSummary(cleanHash)
                ?: TorrentFileCacheStore.putVerifiedTorrentBytes(cleanHash, mirrorBytes, TorrentFetchTier.HTTPS_MIRROR)
            if (rec != null) {
                return@withContext TorrentFileAcquireResult(
                    bytes = mirrorBytes,
                    record = rec,
                    elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                )
            }
        }

        // Tier 2: On-demand P2P `ut_metadata` rescue (extracts verified `.torrent` with 0 video bytes!)
        if (peerMetadataRescue != null) {
            onStageChange(TorrentFetchStage.PEER_METADATA_RESCUE)
            val rescuedBytes = runCatching { peerMetadataRescue(cleanHash) }.getOrNull()
            if (rescuedBytes != null) {
                val rec = TorrentFileCacheStore.putVerifiedTorrentBytes(
                    infoHash = cleanHash,
                    rawBytes = rescuedBytes,
                    sourceTier = TorrentFetchTier.PEER_UT_METADATA
                )
                if (rec != null) {
                    return@withContext TorrentFileAcquireResult(
                        bytes = rescuedBytes,
                        record = rec,
                        elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    )
                }
            }
        }

        null
    }

    private fun readBoundedBytes(body: ResponseBody): ByteArray? {
        val declaredLen = body.contentLength()
        if (declaredLen > MAX_TORRENT_BYTES) return null
        val initialCap = if (declaredLen in 32L..65_536L) declaredLen.toInt() else 16_384
        val out = ByteArrayOutputStream(initialCap)
        val buf = ByteArray(READ_BUF_BYTES)
        var total = 0
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > MAX_TORRENT_BYTES) return null
                out.write(buf, 0, read)
            }
        }
        return if (total >= 32) out.toByteArray() else null
    }

    private suspend fun fetchSingleMirror(
        url: String,
        expectedHash: String,
        activeCalls: MutableSet<Call>
    ): MirrorFetchHit? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) Streamer/5.1")
            .header("Accept", "application/x-bittorrent, application/octet-stream, */*")
            .get()
            .build()
        val call = fastClient.newCall(req)
        activeCalls.add(call)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                call.cancel()
                activeCalls.remove(call)
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    activeCalls.remove(call)
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val hit = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                            if (contentType.contains("text/html")) return@use null
                            val body = resp.body ?: return@use null
                            val bytes = readBoundedBytes(body) ?: return@use null
                            if (!isLikelyValidTorrentBencode(bytes)) return@use null
                            val parsed = BencodeTorrentParser.parseFullTorrentFile(bytes, expectedInfoHashHex = expectedHash)
                                ?: return@use null
                            Log.i(TAG, "Verified .torrent metadata (${bytes.size} B, SHA-1 ok) from $url")
                            MirrorFetchHit(url = url, bytes = bytes, parsedMeta = parsed)
                        }
                    } catch (_: Throwable) {
                        null
                    } finally {
                        activeCalls.remove(call)
                    }
                    if (cont.isActive) cont.resume(hit)
                }
            })
        }
    }
}
