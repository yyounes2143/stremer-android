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
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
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
            cleaned = "https://" + cleaned.removePrefix("stremio://")
        }
        if (!cleaned.startsWith("http://", ignoreCase = true) &&
            !cleaned.startsWith("https://", ignoreCase = true)
        ) {
            cleaned = "https://$cleaned"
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
                val hash = stream.infoHash?.takeIf { it.isNotBlank() }
                if (directUrl == null && extUrl == null && hash == null) return@mapIndexedNotNull null

                val rawTitle = listOfNotNull(stream.name, stream.title, stream.description)
                    .joinToString(" • ")
                    .replace("\n", " • ")
                    .trim()
                    .ifBlank { "$addonName Stream #${idx + 1}" }

                val quality = detectQualityBadge(rawTitle)
                val sizeLabel = stream.behaviorHints?.videoSize?.let(::formatBytes)
                val isCached = rawTitle.contains("[RD+]", true) ||
                    rawTitle.contains("[AD+]", true) ||
                    rawTitle.contains("[PM+]", true) ||
                    rawTitle.contains("[DL+]", true) ||
                    rawTitle.contains("⚡", true) ||
                    rawTitle.contains("cached", true)

                ResolvedStream(
                    id = "${addonName}_${id}_$idx",
                    addonName = addonName,
                    title = rawTitle,
                    qualityBadge = quality,
                    url = directUrl,
                    externalUrl = extUrl,
                    infoHash = hash,
                    fileSizeLabel = sizeLabel,
                    isDebridCached = isCached,
                    isPlayableDirectly = directUrl != null && !directUrl.startsWith("magnet:")
                )
            }
        }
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
            val langMap = AddonPresets.subtitleLanguages.toMap()
            response.subtitles.filter { it.url.isNotBlank() }.map { sub ->
                val code = sub.lang.lowercase(Locale.US)
                SubtitleTrack(
                    id = "${providerName}_${sub.id}",
                    languageCode = code,
                    languageName = langMap[code] ?: code.uppercase(Locale.US),
                    url = sub.url,
                    providerName = providerName
                )
            }
        }
    }

    private fun executeGet(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "StreamerAndroid/1.3.0")
            .header("Accept", "application/json")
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
            "dolby vision" in lower || "dovi" in lower -> "DV"
            "hdr" in lower -> "HDR"
            "1080p" in lower || "fhd" in lower -> "1080p"
            "720p" in lower || "hd" in lower -> "720p"
            "480p" in lower -> "480p"
            else -> "STREAM"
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
