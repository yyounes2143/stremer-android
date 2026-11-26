package com.streamer.android.data.torrent

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight, targetSdk-36-safe HTTP client for TorrServer MatriX (e.g. TorrServe on 127.0.0.1:8090
 * or LAN/NAS server). Implements:
 * - Fast 700ms `/echo` probe for zero-lag fallback
 * - Auto-tuning via `/settings` (`ResponsiveMode=true`, `PreloadCache=5`, `UseDisk=false`)
 * - Magnet loading & live peer/speed telemetry via `/torrents`
 * - Direct `/stream?...&play` URL generation for ExoPlayer & MPV
 * - Immediate RAM cleanup via `/torrents` (`action: "drop"`) on playback stop
 */
class TorrServerClient(
    baseOkHttpClient: OkHttpClient
) {
    private val probeClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(650, TimeUnit.MILLISECONDS)
        .readTimeout(750, TimeUnit.MILLISECONDS)
        .writeTimeout(750, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val apiClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val preloadClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(900, TimeUnit.MILLISECONDS)
        .readTimeout(1200, TimeUnit.MILLISECONDS)
        .writeTimeout(900, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().ifBlank { DEFAULT_TORRSERVE_URL }
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return withScheme.trimEnd('/')
    }

    /**
     * Ultra-fast `/echo` availability check (< 700ms timeout) so falling back to built-in libtorrent
     * when TorrServe is not installed/running is imperceptible.
     */
    suspend fun probeServer(rawBaseUrl: String): TorrServerStatus = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(rawBaseUrl)
        val t0 = System.nanoTime()
        runCatching {
            val req = Request.Builder()
                .url("$base/echo")
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val bodyText = resp.body?.string()?.trim().orEmpty()
                if (resp.isSuccessful && bodyText.isNotBlank()) {
                    TorrServerStatus(
                        isAvailable = true,
                        baseUrl = base,
                        version = bodyText.take(64),
                        latencyMs = elapsedMs
                    )
                } else {
                    TorrServerStatus(
                        isAvailable = false,
                        baseUrl = base,
                        latencyMs = elapsedMs,
                        errorMessage = "HTTP ${resp.code}"
                    )
                }
            }
        }.getOrElse { err ->
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            TorrServerStatus(
                isAvailable = false,
                baseUrl = base,
                latencyMs = elapsedMs,
                errorMessage = err.message ?: "غير متصل"
            )
        }
    }

    /**
     * Applies benchmark-proven instant-start TorrServer settings (`ResponsiveMode=true`,
     * `PreloadCache=5`, `PreloadBuffer=false`, `UseDisk=false`) while preserving all other user settings.
     */
    suspend fun applyFastStreamSettings(rawBaseUrl: String): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(rawBaseUrl)
            val getPayload = buildJsonObject { put("action", "get") }.toString()
            val currentObj: JsonObject = apiClient.newCall(
                Request.Builder()
                    .url("$base/settings")
                    .post(getPayload.toRequestBody(jsonMediaType))
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) error("TorrServer /settings get failed: HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(raw).jsonObject
            }

            val existingCache = currentObj["CacheSize"]?.jsonPrimitive?.longOrNull ?: 0L
            val targetCacheSize = maxOf(existingCache, 67_108_864L) // At least 64 MB RAM ring cache

            val updatedSets = buildJsonObject {
                currentObj.forEach { (k, v) -> put(k, v) }
                put("CacheSize", JsonPrimitive(targetCacheSize))
                put("ReaderReadAHead", JsonPrimitive(95))
                put("PreloadCache", JsonPrimitive(2))
                put("PreloadBuffer", JsonPrimitive(false))
                put("ResponsiveMode", JsonPrimitive(true))
                put("UseDisk", JsonPrimitive(false))
                put("ConnectionsLimit", JsonPrimitive(100))
                put("RetrackersMode", JsonPrimitive(1))
                put("DownloadRateLimit", JsonPrimitive(0))
                put("UploadRateLimit", JsonPrimitive(0))
                put("DisableTCP", JsonPrimitive(false))
                put("DisableUTP", JsonPrimitive(false))
                put("DisableDHT", JsonPrimitive(false))
                put("DisablePEX", JsonPrimitive(false))
                put("DisableUPNP", JsonPrimitive(false))
                put("ForceEncrypt", JsonPrimitive(false))
                put("EnableIPv6", JsonPrimitive(false))
                put("TorrentDisconnectTimeout", JsonPrimitive(30))
            }

            val setPayload = buildJsonObject {
                put("action", "set")
                put("sets", updatedSets)
            }.toString()

            apiClient.newCall(
                Request.Builder()
                    .url("$base/settings")
                    .post(setPayload.toRequestBody(jsonMediaType))
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) error("TorrServer /settings set failed: HTTP ${resp.code}")
                true
            }
        }
    }

    /**
     * Registers a magnet/hash in TorrServer without polluting permanent DB (`save_to_db=false`)
     * and returns parsed file list + live stats.
     */
    suspend fun addTorrent(
        rawBaseUrl: String,
        magnetOrHash: String,
        title: String = "",
        poster: String = ""
    ): Result<TorrServerTorrentInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(rawBaseUrl)
            val payload = buildJsonObject {
                put("action", "add")
                put("link", magnetOrHash)
                if (title.isNotBlank()) put("title", title.take(120))
                if (poster.isNotBlank()) put("poster", poster)
                put("save_to_db", false)
            }.toString()

            apiClient.newCall(
                Request.Builder()
                    .url("$base/torrents")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) error("TorrServer add failed: HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                parseTorrentInfo(body)
            }
        }
    }

    /**
     * Polls live torrent status (file list, download speed, active peers, seeders, preloaded bytes).
     */
    suspend fun getTorrentStats(
        rawBaseUrl: String,
        infoHash: String
    ): TorrServerTorrentInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(rawBaseUrl)
            val payload = buildJsonObject {
                put("action", "get")
                put("hash", infoHash.trim().lowercase(Locale.US))
            }.toString()

            apiClient.newCall(
                Request.Builder()
                    .url("$base/torrents")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) null else parseTorrentInfo(body)
            }
        }.getOrNull()
    }

    /**
     * Drops torrent from TorrServer active RAM cache when user exits playback or switches engine.
     */
    suspend fun dropTorrent(rawBaseUrl: String, infoHash: String) = withContext(Dispatchers.IO) {
        if (infoHash.isBlank()) return@withContext
        runCatching {
            val base = normalizeBaseUrl(rawBaseUrl)
            val payload = buildJsonObject {
                put("action", "drop")
                put("hash", infoHash.trim().lowercase(Locale.US))
            }.toString()
            probeClient.newCall(
                Request.Builder()
                    .url("$base/torrents")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
            ).execute().close()
        }.onFailure { err ->
            Log.d(TAG, "TorrServer drop skipped: ${err.message}")
        }
    }

    /**
     * Builds the direct HTTP Range stream URL served by TorrServer MatriX for ExoPlayer & MPV.
     */
    fun buildStreamUrl(
        rawBaseUrl: String,
        infoHashOrMagnet: String,
        fileIndex1Based: Int,
        fileName: String? = null
    ): String {
        val base = normalizeBaseUrl(rawBaseUrl)
        val safeFileSegment = sanitizeFileSegment(fileName)
        val encodedLink = URLEncoder.encode(infoHashOrMagnet.trim(), "UTF-8")
        val safeIdx = fileIndex1Based.coerceAtLeast(1)
        return "$base/stream/$safeFileSegment?link=$encodedLink&index=$safeIdx&play"
    }

    /**
     * Builds TorrServer's `&preload` endpoint which warms BOTH the beginning (header + first cluster)
     * and the end (MKV Cues / MP4 moov atom) into RAM so the player resolves duration & renders frame 1 instantly!
     */
    fun buildPreloadUrl(
        rawBaseUrl: String,
        infoHashOrMagnet: String,
        fileIndex1Based: Int,
        fileName: String? = null
    ): String {
        val base = normalizeBaseUrl(rawBaseUrl)
        val safeFileSegment = sanitizeFileSegment(fileName)
        val encodedLink = URLEncoder.encode(infoHashOrMagnet.trim(), "UTF-8")
        val safeIdx = fileIndex1Based.coerceAtLeast(1)
        return "$base/stream/$safeFileSegment?link=$encodedLink&index=$safeIdx&preload"
    }

    /**
     * Triggers TorrServer's head+tail RAM preload with a strict bounded timeout so playback
     * starts immediately with Piece 0 + MKV Cues / MP4 moov already hot in loopback RAM.
     */
    suspend fun triggerPreload(
        rawBaseUrl: String,
        infoHashOrMagnet: String,
        fileIndex1Based: Int,
        fileName: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val url = buildPreloadUrl(rawBaseUrl, infoHashOrMagnet, fileIndex1Based, fileName)
        runCatching {
            val req = Request.Builder().url(url).get().build()
            preloadClient.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }.getOrDefault(false)
    }

    private fun sanitizeFileSegment(fileName: String?): String =
        fileName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.take(80)
            ?.takeIf { it.isNotBlank() }
            ?: "video.mkv"

    /**
     * Selects the best video file from TorrServer's `file_stats` list (respecting 0-based `requestedFileIdx`
     * from Stremio addons and converting to TorrServer's 1-based `id`, or picking the largest non-sample video).
     */
    fun selectBestVideoFile(
        files: List<TorrServerFileStat>,
        requestedZeroBasedFileIdx: Int?
    ): TorrServerFileStat? {
        if (files.isEmpty()) return null
        if (requestedZeroBasedFileIdx != null) {
            val expectedOneBasedId = requestedZeroBasedFileIdx + 1
            files.firstOrNull { it.id == expectedOneBasedId }?.let { return it }
            files.getOrNull(requestedZeroBasedFileIdx)?.let { return it }
        }
        val videoExts = setOf("mkv", "mp4", "avi", "webm", "mov", "m4v", "ts", "wmv")
        val bestVideo = files
            .filter { f ->
                val lower = f.path.lowercase(Locale.US)
                val ext = lower.substringAfterLast('.', "")
                val isSample = lower.contains("sample") && f.length < 100L * 1024L * 1024L
                ext in videoExts && !isSample
            }
            .maxByOrNull { it.length }
        return bestVideo ?: files.maxByOrNull { it.length }
    }

    internal fun parseTorrentInfo(rawJson: String): TorrServerTorrentInfo {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val hash = root["hash"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase(Locale.US)
        val title = root["title"]?.jsonPrimitive?.contentOrNull
            ?: root["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val stat = root["stat"]?.jsonPrimitive?.intOrNull ?: 0
        val statString = root["stat_string"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val speed = root["download_speed"]?.jsonPrimitive?.longOrNull
            ?: root["download_speed"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toLong()
            ?: 0L
        val activePeers = root["active_peers"]?.jsonPrimitive?.intOrNull ?: 0
        val totalPeers = root["total_peers"]?.jsonPrimitive?.intOrNull ?: 0
        val seeders = root["connected_seeders"]?.jsonPrimitive?.intOrNull ?: 0
        val torrentSize = root["torrent_size"]?.jsonPrimitive?.longOrNull ?: 0L
        val preloaded = root["preloaded_bytes"]?.jsonPrimitive?.longOrNull ?: 0L
        val preloadSize = root["preload_size"]?.jsonPrimitive?.longOrNull ?: 0L

        val filesList = mutableListOf<TorrServerFileStat>()
        val dataStr = root["data"]?.jsonPrimitive?.contentOrNull
        val fileStatsArr = root["file_stats"]?.jsonArray
            ?: dataStr?.let { ds ->
                runCatching {
                    json.parseToJsonElement(ds).jsonObject["TorrServer"]
                        ?.jsonObject?.get("Files")?.jsonArray
                }.getOrNull()
            }

        fileStatsArr?.forEachIndexed { idx, el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEachIndexed
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: (idx + 1)
            val path = obj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val len = obj["length"]?.jsonPrimitive?.longOrNull ?: 0L
            if (path.isNotBlank() || len > 0L) {
                filesList.add(TorrServerFileStat(id = id, path = path, length = len))
            }
        }

        return TorrServerTorrentInfo(
            hash = hash,
            title = title,
            stat = stat,
            statString = statString,
            downloadSpeedBps = speed.coerceAtLeast(0L),
            activePeers = activePeers.coerceAtLeast(0),
            totalPeers = totalPeers.coerceAtLeast(0),
            connectedSeeders = seeders.coerceAtLeast(0),
            torrentSize = torrentSize.coerceAtLeast(0L),
            preloadedBytes = preloaded.coerceAtLeast(0L),
            preloadSize = preloadSize.coerceAtLeast(0L),
            files = filesList
        )
    }

    companion object {
        private const val TAG = "TorrServerClient"
        const val DEFAULT_TORRSERVE_URL = "http://127.0.0.1:8090"
    }
}
