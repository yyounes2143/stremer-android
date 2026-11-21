package com.streamer.android.data.remote

import com.streamer.android.data.model.AddonPresets
import com.streamer.android.data.model.CINEMETA_BASE_URL
import com.streamer.android.data.model.EpisodeItem
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.StremioCatalogResponse
import com.streamer.android.data.model.StremioManifest
import com.streamer.android.data.model.StremioMeta
import com.streamer.android.data.model.StremioMetaResponse
import com.streamer.android.data.model.StremioStreamsResponse
import com.streamer.android.data.model.StremioSubtitlesResponse
import com.streamer.android.data.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class StremioApiClient(
    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun normalizeManifestUrl(rawUrl: String): String {
        var cleaned = rawUrl.trim()
        if (cleaned.startsWith("stremio://", ignoreCase = true)) {
            cleaned = "https://" + cleaned.removePrefix("stremio://").removePrefix("STREMIO://")
        }
        if (!cleaned.startsWith("http://", ignoreCase = true) &&
            !cleaned.startsWith("https://", ignoreCase = true)
        ) {
            cleaned = "https://$cleaned"
        }
        // Strip trailing /configure if user copied the browser config page URL
        if (cleaned.endsWith("/configure", ignoreCase = true)) {
            cleaned = cleaned.dropLast("/configure".length)
        } else if (cleaned.endsWith("/configure/", ignoreCase = true)) {
            cleaned = cleaned.dropLast("/configure/".length)
        }
        if (!cleaned.endsWith("/manifest.json", ignoreCase = true)) {
            cleaned = cleaned.trimEnd('/') + "/manifest.json"
        }
        return cleaned
    }

    fun deriveBaseUrl(manifestUrl: String): String {
        return manifestUrl
            .removeSuffix("/manifest.json")
            .removeSuffix("manifest.json")
            .trimEnd('/')
    }

    suspend fun fetchManifest(rawManifestUrl: String): Result<Pair<String, StremioManifest>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val manifestUrl = normalizeManifestUrl(rawManifestUrl)
                val body = executeGet(manifestUrl)
                val manifest = json.decodeFromString<StremioManifest>(body)
                if (manifest.id.isBlank() || manifest.name.isBlank()) {
                    error("Invalid Stremio manifest: missing addon id or name")
                }
                manifestUrl to manifest
            }
        }

    suspend fun fetchCatalog(
        baseUrl: String,
        type: String,
        catalogId: String,
        searchQuery: String? = null,
        genre: String? = null
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val encodedType = encodeSegment(type)
            val encodedCatalog = encodeSegment(catalogId)
            val extraSegment = buildString {
                if (!searchQuery.isNullOrBlank()) {
                    append("/search=").append(encodeSegment(searchQuery.trim()))
                } else if (!genre.isNullOrBlank()) {
                    append("/genre=").append(encodeSegment(genre.trim()))
                }
            }
            val url = "${baseUrl.trimEnd('/')}/catalog/$encodedType/$encodedCatalog$extraSegment.json"
            val body = executeGet(url)
            val response = json.decodeFromString<StremioCatalogResponse>(body)
            response.metas.map { it.toMediaItem(baseUrl) }
        }
    }

    suspend fun fetchMeta(
        baseUrl: String,
        type: String,
        id: String
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/meta/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(url)
            val response = json.decodeFromString<StremioMetaResponse>(body)
            val meta = response.meta ?: error("No metadata returned for $id")
            val episodes = meta.videos.mapIndexed { idx, v ->
                EpisodeItem(
                    id = v.id,
                    title = v.title ?: v.name ?: "Episode ${v.episode ?: v.number ?: (idx + 1)}",
                    season = v.season ?: 1,
                    episode = v.episode ?: v.number ?: (idx + 1),
                    overview = v.overview,
                    thumbnailUrl = v.thumbnail,
                    released = v.released?.take(10)
                )
            }.sortedWith(compareBy<EpisodeItem> { it.season }.thenBy { it.episode })

            MediaDetail(
                item = meta.toMediaItem(baseUrl),
                runtime = meta.runtime,
                cast = meta.cast,
                directors = meta.director,
                episodes = episodes
            )
        }
    }

    suspend fun fetchStreams(
        baseUrl: String,
        addonName: String,
        type: String,
        id: String
    ): Result<List<ResolvedStream>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/stream/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(url)
            val response = json.decodeFromString<StremioStreamsResponse>(body)
            response.streams.mapIndexedNotNull { idx, stream ->
                val directUrl = stream.url?.takeIf { it.isNotBlank() }
                val extUrl = stream.externalUrl?.takeIf { it.isNotBlank() }
                val hash = stream.infoHash?.trim()?.takeIf { it.isNotBlank() }
                if (directUrl == null && extUrl == null && hash == null) return@mapIndexedNotNull null

                val combinedText = listOfNotNull(
                    stream.name,
                    stream.title,
                    stream.description,
                    stream.behaviorHints?.filename
                ).joinToString(" • ")

                val displayTitle = listOfNotNull(stream.name, stream.title, stream.description)
                    .joinToString("\n")
                    .trim()
                    .ifBlank { "$addonName Stream #${idx + 1}" }

                val displayName = stream.behaviorHints?.filename ?: displayTitle.lineSequence().firstOrNull()?.take(80) ?: "stream"
                val magnet = hash?.let { buildMagnetUri(it, displayName, stream.sources) }
                val effectiveUrl = directUrl ?: magnet ?: extUrl

                val quality = detectQualityBadge(combinedText)
                val codec = detectCodecTag(combinedText)
                val dynamicRange = detectDynamicRangeTag(combinedText)
                val audio = detectAudioTag(combinedText)
                val source = detectSourceTag(combinedText)
                val seeders = parseSeedersCount(combinedText)
                val parsedBytes = stream.behaviorHints?.videoSize?.takeIf { it > 0L }
                    ?: parseSizeToBytes(combinedText)
                val sizeLabel = if (parsedBytes > 0L) formatBytes(parsedBytes) else null

                val isCached = combinedText.contains("[RD+]", true) ||
                    combinedText.contains("[AD+]", true) ||
                    combinedText.contains("[PM+]", true) ||
                    combinedText.contains("[DL+]", true) ||
                    combinedText.contains("[TB+]", true) ||
                    combinedText.contains("⚡", true) ||
                    combinedText.contains("cached", true) ||
                    (directUrl != null && !directUrl.startsWith("magnet:", true))

                val proxyHeaders = stream.behaviorHints?.proxyHeaders?.request.orEmpty()

                ResolvedStream(
                    id = "${addonName}_${id}_${hash ?: idx}_$idx",
                    addonName = addonName,
                    title = displayTitle,
                    qualityBadge = quality,
                    url = effectiveUrl,
                    externalUrl = extUrl ?: magnet,
                    infoHash = hash,
                    fileIdx = stream.fileIdx,
                    magnetUrl = magnet,
                    fileSizeLabel = sizeLabel,
                    isDebridCached = isCached,
                    isPlayableDirectly = true,
                    isWebEmbed = extUrl != null && directUrl == null && hash == null,
                    seeders = seeders,
                    sizeBytes = parsedBytes,
                    codecTag = codec,
                    dynamicRangeTag = dynamicRange,
                    audioTag = audio,
                    sourceTag = source,
                    filename = stream.behaviorHints?.filename,
                    sources = stream.sources,
                    proxyHeaders = proxyHeaders
                )
            }
        }
    }

    fun buildMagnetUri(
        infoHash: String,
        displayName: String,
        extraSources: List<String> = emptyList()
    ): String {
        val defaultTrackers = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "http://tracker.openbittorrent.com:80/announce"
        )
        val sourceTrackers = extraSources
            .filter { it.startsWith("tracker:", ignoreCase = true) }
            .map { it.substringAfter("tracker:") }
        val allTrackers = (sourceTrackers + defaultTrackers).distinct()
        val encodedName = URLEncoder.encode(displayName, "UTF-8")
        val trackerParams = allTrackers.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return "magnet:?xt=urn:btih:${infoHash.lowercase(Locale.US)}&dn=$encodedName$trackerParams"
    }

    suspend fun fetchSubtitles(
        baseUrl: String,
        providerName: String,
        type: String,
        id: String
    ): Result<List<SubtitleTrack>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl.trimEnd('/')}/subtitles/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(url)
            val response = json.decodeFromString<StremioSubtitlesResponse>(body)
            response.subtitles
                .filter { it.url.isNotBlank() }
                .mapIndexed { idx, sub ->
                    val normCode = AddonPresets.normalizeSubtitleLangCode(sub.lang)
                    val displayName = AddonPresets.subtitleLanguageDisplayName(normCode)
                    SubtitleTrack(
                        id = "${providerName}_${sub.id.ifBlank { idx.toString() }}_$idx",
                        languageCode = normCode,
                        languageName = displayName,
                        url = sub.url,
                        providerName = providerName,
                        isArabic = normCode == "ara"
                    )
                }
        }
    }

    private fun executeGet(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("HTTP ${response.code} fetching $url")
            }
            return response.body?.string() ?: error("Empty response from $url")
        }
    }

    private fun encodeSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }

    private fun StremioMeta.toMediaItem(sourceBaseUrl: String): MediaItem {
        val yearVal = releaseInfo?.take(4)?.takeIf { it.all(Char::isDigit) }
        return MediaItem(
            id = id,
            type = type,
            title = name,
            posterUrl = poster,
            backgroundUrl = background ?: poster,
            year = yearVal ?: releaseInfo,
            rating = imdbRating,
            description = description,
            genres = genres,
            sourceAddonUrl = sourceBaseUrl.ifBlank { CINEMETA_BASE_URL }
        )
    }

    private fun detectQualityBadge(text: String): String {
        val lower = text.lowercase(Locale.US)
        return when {
            "2160p" in lower || "4k" in lower || "uhd" in lower -> "4K"
            "1080p" in lower || "fhd" in lower -> "1080p"
            "720p" in lower -> "720p"
            "480p" in lower || "sd" in lower -> "480p"
            "cam" in lower || "ts" in lower || "hdcam" in lower -> "CAM"
            else -> "HD"
        }
    }

    private fun detectCodecTag(text: String): String? {
        val lower = text.lowercase(Locale.US)
        return when {
            "hevc" in lower || "x265" in lower || "h.265" in lower || "h265" in lower -> "HEVC"
            "av1" in lower -> "AV1"
            "x264" in lower || "h.264" in lower || "h264" in lower || "avc" in lower -> "H.264"
            "xvid" in lower -> "XviD"
            else -> null
        }
    }

    private fun detectDynamicRangeTag(text: String): String? {
        val lower = text.lowercase(Locale.US)
        val hasDv = "dolby vision" in lower || "dovi" in lower || Regex("""\bdv\b""").containsMatchIn(lower)
        val hasHdr10Plus = "hdr10+" in lower || "hdr10plus" in lower
        val hasHdr = "hdr10" in lower || Regex("""\bhdr\b""").containsMatchIn(lower)
        return when {
            hasDv && hasHdr -> "DV/HDR"
            hasDv -> "DV"
            hasHdr10Plus -> "HDR10+"
            hasHdr -> "HDR"
            Regex("""\bsdr\b""").containsMatchIn(lower) -> "SDR"
            else -> "SDR"
        }
    }

    private fun detectAudioTag(text: String): String? {
        val lower = text.lowercase(Locale.US)
        return when {
            "atmos" in lower -> "Atmos"
            "truehd" in lower -> "TrueHD"
            "dts-hd" in lower || "dtshd" in lower -> "DTS-HD"
            "ddp" in lower || "dd+" in lower || "eac3" in lower -> "DD+"
            "dts" in lower -> "DTS"
            "5.1" in lower -> "5.1"
            "aac" in lower -> "AAC"
            else -> null
        }
    }

    private fun detectSourceTag(text: String): String? {
        val lower = text.lowercase(Locale.US)
        return when {
            "remux" in lower -> "REMUX"
            "bluray" in lower || "blu-ray" in lower || "bdrip" in lower -> "BluRay"
            "web-dl" in lower || "webdl" in lower -> "WEB-DL"
            "webrip" in lower -> "WEBRip"
            "hdtv" in lower -> "HDTV"
            else -> null
        }
    }

    private fun parseSeedersCount(text: String): Int {
        // Matches Torrentio/Comet/MediaFusion patterns like "👤 245", "👥 120", "Seeds: 88", "S: 52"
        val patterns = listOf(
            Regex("""(?:👤|👥|🌱)\s*(\d+)"""),
            Regex("""(?i)seeds?[:\s]+(\d+)"""),
            Regex("""(?i)\bS[:\s]+(\d+)\b""")
        )
        for (p in patterns) {
            val found = p.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (found != null) return found
        }
        return 0
    }

    private fun parseSizeToBytes(text: String): Long {
        val match = Regex("""(?i)(\d+(?:\.\d+)?)\s*(gb|mb|gib|mib)""").find(text) ?: return 0L
        val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = match.groupValues[2].lowercase(Locale.US)
        return when {
            unit.startsWith("g") -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
            unit.startsWith("m") -> (num * 1024.0 * 1024.0).toLong()
            else -> 0L
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB", mb)
        }
    }
}
