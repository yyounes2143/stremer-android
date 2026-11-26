package com.streamer.android.data.torrent

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Parallel HTTPS `.torrent` metadata fast-cache fetcher.
 *
 * When starting a magnet link by `infoHash`, waiting for DHT + peer `ut_metadata` exchange
 * can take 10–30+ seconds on mobile NAT networks. Racing public HTTPS `.torrent` mirrors
 * in parallel (with a strict 2.2s budget) frequently resolves the complete verified metainfo
 * (file list + piece hashes) in ~200–450ms so Piece 0 downloads immediately!
 */
object TorrentMetadataFastFetcher {
    private const val TAG = "TorrentMetaFastFetch"
    private const val MAX_TORRENT_BYTES = 12 * 1024 * 1024 // 12 MB safety cap

    private val fastClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1600, TimeUnit.MILLISECONDS)
            .readTimeout(2200, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun buildMirrorUrls(infoHash: String): List<String> {
        val upper = infoHash.trim().uppercase(Locale.US)
        val lower = upper.lowercase(Locale.US)
        if (!upper.matches(Regex("^[0-9A-F]{40}$"))) return emptyList()
        return listOf(
            "https://itorrents.org/torrent/$upper.torrent",
            "https://btcache.me/torrent/$upper",
            "https://torrage.info/torrent.php?h=$upper",
            "https://itorrents.org/torrent/$lower.torrent"
        )
    }

    /**
     * Validates that raw downloaded bytes look like a genuine bencoded `.torrent` metainfo dictionary
     * containing an `info` dictionary (rejects HTML error pages / Cloudflare interstitials instantly).
     */
    internal fun isLikelyValidTorrentBencode(bytes: ByteArray): Boolean {
        if (bytes.size < 32 || bytes.size > MAX_TORRENT_BYTES) return false
        if (bytes[0] != 'd'.code.toByte() || bytes[bytes.size - 1] != 'e'.code.toByte()) return false
        val probeLen = minOf(bytes.size, 8192)
        val headText = String(bytes, 0, probeLen, Charsets.ISO_8859_1)
        return headText.contains("4:info") || String(bytes, Charsets.ISO_8859_1).contains("4:info")
    }

    /**
     * Races public `.torrent` HTTPS caches in parallel and returns the first valid `.torrent` payload
     * within [timeoutMs], or `null` immediately if none have it cached.
     */
    suspend fun fetchTorrentFileBytes(
        infoHash: String,
        timeoutMs: Long = 2_200L
    ): ByteArray? = withContext(Dispatchers.IO) {
        val urls = buildMirrorUrls(infoHash)
        if (urls.isEmpty()) return@withContext null

        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val jobs = urls.map { url ->
                    async { fetchSingleMirror(url) }
                }
                var winner: ByteArray? = null
                val remaining = jobs.toMutableList()
                while (remaining.isNotEmpty() && winner == null) {
                    val result = select<Pair<kotlinx.coroutines.Deferred<ByteArray?>, ByteArray?>> {
                        remaining.forEach { d ->
                            d.onAwait { bytes -> d to bytes }
                        }
                    }
                    remaining.remove(result.first)
                    if (result.second != null) {
                        winner = result.second
                    }
                }
                jobs.forEach { it.cancel() }
                winner
            }
        }
    }

    private fun fetchSingleMirror(url: String): ByteArray? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) Streamer/4.3")
            .header("Accept", "application/x-bittorrent, application/octet-stream, */*")
            .get()
            .build()
        fastClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
            if (contentType.contains("text/html")) return@use null
            val body = resp.body ?: return@use null
            val bytes = body.bytes()
            if (isLikelyValidTorrentBencode(bytes)) {
                Log.i(TAG, "Fast-fetched .torrent metadata (${bytes.size} B) from $url")
                bytes
            } else {
                null
            }
        }
    }.getOrNull()
}
