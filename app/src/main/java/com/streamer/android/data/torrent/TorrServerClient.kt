package com.streamer.android.data.torrent

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class TorrServerAddResult(
    val info: TorrServerTorrentInfo,
    val usedTorrentUpload: Boolean
)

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
    private val uploadUnsupportedBases = ConcurrentHashMap.newKeySet<String>()

    fun isEmbeddedWebtorCore(serverVersion: String?): Boolean =
        serverVersion?.trim()?.startsWith("WebtorCore-anacrolix", ignoreCase = true) == true

    fun isUploadKnownUnsupported(rawBaseUrl: String, serverVersion: String? = null): Boolean {
        val base = normalizeBaseUrl(rawBaseUrl)
        if (uploadUnsupportedBases.contains(base)) return true
        val ver = serverVersion?.trim().orEmpty()
        // Precompiled WebtorCore-anacrolix v1.0/v2.0 (and bare) binaries lack /torrent/upload;
        // WebtorCore-anacrolix/3.0 implements POST /torrent/upload (go-webtor-engine/engine.go:236, 393),
        // and any server returning 404/405 is cached automatically in uploadUnsupportedBases.
        if (ver.startsWith("WebtorCore-anacrolix/1.0", ignoreCase = true) ||
            ver.startsWith("WebtorCore-anacrolix/2.0", ignoreCase = true) ||
            ver.equals("WebtorCore-anacrolix", ignoreCase = true)
        ) {
            uploadUnsupportedBases.add(base)
            return true
        }
        return false
    }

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
                    val ver = bodyText.take(64)
                    isUploadKnownUnsupported(base, ver)
                    TorrServerStatus(
                        isAvailable = true,
                        baseUrl = base,
                        version = ver,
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
     * Applies benchmark-proven instant-start TorrServer / Webtor-Core v3.0 settings
     * (`ResponsiveMode=true`, `PreloadCache=2`, `PreloadBuffer=false`, `UseDisk=false`)
     * with adaptive RAM cache and connection limits tailored to the device.
     */
    suspend fun applyFastStreamSettings(
        rawBaseUrl: String,
        targetCacheBytes: Long = 167_772_160L, // 160 MB default
        connectionsLimit: Int = 200
    ): Result<Boolean> = withContext(Dispatchers.IO) {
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

            val safeCacheSize = targetCacheBytes.coerceIn(67_108_864L, 268_435_456L) // 64..256 MB
            val safeConnections = connectionsLimit.coerceIn(80, 300)

            val updatedSets = buildJsonObject {
                currentObj.forEach { (k, v) -> put(k, v) }
                put("CacheSize", JsonPrimitive(safeCacheSize))
                put("ReaderReadAHead", JsonPrimitive(95))
                put("PreloadCache", JsonPrimitive(2))
                put("PreloadBuffer", JsonPrimitive(false))
                put("ResponsiveMode", JsonPrimitive(true))
                put("UseDisk", JsonPrimitive(false))
                put("ConnectionsLimit", JsonPrimitive(safeConnections))
                put("RetrackersMode", JsonPrimitive(1))
                put("DownloadRateLimit", JsonPrimitive(0))
                put("UploadRateLimit", JsonPrimitive(512)) // KB/s cap prevents Wi-Fi upload bufferbloat
                put("DisableTCP", JsonPrimitive(false))
                put("DisableUTP", JsonPrimitive(false))
                put("DisableDHT", JsonPrimitive(false))
                put("DisablePEX", JsonPrimitive(false))
                put("DisableUPNP", JsonPrimitive(true))
                put("ForceEncrypt", JsonPrimitive(false))
                put("EnableIPv6", JsonPrimitive(false))
                put("TorrentDisconnectTimeout", JsonPrimitive(45))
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
     * Uploads a verified `.torrent` file directly to TorrServer MatriX / Webtor-Core (`POST /torrent/upload`)
     * so metadata (`file_stats`, piece hashes, trackers) is immediately available with 0ms DHT/ut_metadata wait!
     */
    suspend fun uploadTorrentFile(
        rawBaseUrl: String,
        torrentBytes: ByteArray,
        title: String = "",
        poster: String = ""
    ): Result<TorrServerTorrentInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(rawBaseUrl)
            if (uploadUnsupportedBases.contains(base)) {
                error("TorrServer upload unsupported on $base (cached 404)")
            }
            val safeName = sanitizeFileSegment(title.ifBlank { "torrent" }.removeSuffix(".torrent") + ".torrent")
            val bodyBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("save", "false")
                .addFormDataPart(
                    "file",
                    safeName,
                    torrentBytes.toRequestBody("application/x-bittorrent".toMediaType())
                )
            if (title.isNotBlank()) {
                bodyBuilder.addFormDataPart("title", title.take(120))
            }
            if (poster.isNotBlank()) {
                bodyBuilder.addFormDataPart("poster", poster)
            }
            apiClient.newCall(
                Request.Builder()
                    .url("$base/torrent/upload")
                    .post(bodyBuilder.build())
                    .build()
            ).execute().use { resp ->
                if (resp.code == 404 || resp.code == 405) {
                    uploadUnsupportedBases.add(base)
                }
                if (!resp.isSuccessful) error("TorrServer upload failed: HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                parseTorrentInfo(body)
            }
        }
    }

    /**
     * Tries uploading verified `.torrent` bytes via `/torrent/upload` first when supported by the server,
     * falling back cleanly with zero extra retries to `POST /torrents` (`action: "add"`) if unsupported.
     */
    suspend fun addTorrentPreferringFileWithMode(
        rawBaseUrl: String,
        magnetOrHash: String,
        torrentBytes: ByteArray? = null,
        title: String = "",
        poster: String = ""
    ): Result<TorrServerAddResult> {
        val base = normalizeBaseUrl(rawBaseUrl)
        if (torrentBytes != null && torrentBytes.size >= 32 && !uploadUnsupportedBases.contains(base)) {
            val uploaded = uploadTorrentFile(
                rawBaseUrl = base,
                torrentBytes = torrentBytes,
                title = title,
                poster = poster
            )
            if (uploaded.isSuccess) {
                return Result.success(
                    TorrServerAddResult(
                        info = uploaded.getOrThrow(),
                        usedTorrentUpload = true
                    )
                )
            }
        }
        return addTorrent(
            rawBaseUrl = base,
            magnetOrHash = magnetOrHash,
            title = title,
            poster = poster
        ).map { info ->
            TorrServerAddResult(info = info, usedTorrentUpload = false)
        }
    }

    /**
     * Convenience wrapper returning only [TorrServerTorrentInfo] for callers that don't inspect upload mode.
     */
    suspend fun addTorrentPreferringFile(
        rawBaseUrl: String,
        magnetOrHash: String,
        torrentBytes: ByteArray? = null,
        title: String = "",
        poster: String = ""
    ): Result<TorrServerTorrentInfo> = addTorrentPreferringFileWithMode(
        rawBaseUrl = rawBaseUrl,
        magnetOrHash = magnetOrHash,
        torrentBytes = torrentBytes,
        title = title,
        poster = poster
    ).map { it.info }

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
     * Builds the direct HTTP Range stream URL served by TorrServer MatriX / Webtor-Core v3.0.
     * When [downloadMode] is true, appends `&download=1` so Webtor-Core v3.0 immediately enables
     * its 24–64 MB wide sequential bulk download readahead pipeline instead of seek-throttled streaming!
     */
    fun buildStreamUrl(
        rawBaseUrl: String,
        infoHashOrMagnet: String,
        fileIndex1Based: Int,
        fileName: String? = null,
        allowAutoZero: Boolean = false,
        downloadMode: Boolean = false
    ): String {
        val base = normalizeBaseUrl(rawBaseUrl)
        val safeFileSegment = sanitizeFileSegment(fileName)
        val encodedLink = URLEncoder.encode(infoHashOrMagnet.trim(), "UTF-8")
        val safeIdx = if (allowAutoZero && fileIndex1Based <= 0) 0 else fileIndex1Based.coerceAtLeast(1)
        val dlSuffix = if (downloadMode) "&download=1" else ""
        return "$base/stream/$safeFileSegment?link=$encodedLink&index=$safeIdx&play$dlSuffix"
    }

    /**
     * Builds TorrServer's `&preload` endpoint which warms BOTH the beginning (header + first cluster)
     * and the end (MKV Cues / MP4 moov atom) into RAM so the player resolves duration & renders frame 1 instantly!
     */
    fun buildPreloadUrl(
        rawBaseUrl: String,
        infoHashOrMagnet: String,
        fileIndex1Based: Int,
        fileName: String? = null,
        allowAutoZero: Boolean = false
    ): String {
        val base = normalizeBaseUrl(rawBaseUrl)
        val safeFileSegment = sanitizeFileSegment(fileName)
        val encodedLink = URLEncoder.encode(infoHashOrMagnet.trim(), "UTF-8")
        val safeIdx = if (allowAutoZero && fileIndex1Based <= 0) 0 else fileIndex1Based.coerceAtLeast(1)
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
        fileName: String? = null,
        allowAutoZero: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val url = buildPreloadUrl(rawBaseUrl, infoHashOrMagnet, fileIndex1Based, fileName, allowAutoZero)
        val req = Request.Builder().url(url).get().build()
        val call = preloadClient.newCall(req)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    val ok = response.use { it.isSuccessful }
                    if (cont.isActive) cont.resume(ok)
                }
            })
        }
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
