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
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.VerifiedPublicTrackers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

inline fun <T> runCatchingNonCancellable(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}

class StremioApiClient(
    okHttpClient: OkHttpClient = defaultOkHttpClient(cacheDir = null),
    cacheDir: File? = null
) {
    @Volatile
    var okHttpClient: OkHttpClient = if (cacheDir != null && okHttpClient.cache == null) {
        okHttpClient.newBuilder()
            .cache(Cache(File(cacheDir, HTTP_CACHE_DIR_NAME), HTTP_DISK_CACHE_BYTES))
            .build()
    } else {
        okHttpClient
    }
        private set

    /**
     * Dedicated fast-timeout client for live search & Discover catalog browsing
     * so a single sluggish Stremio addon can never stall the UI for 25 seconds.
     */
    @Volatile
    var fastSearchClient: OkHttpClient = buildFastSearchClient(this.okHttpClient)
        private set

    /**
     * Dedicated stream-addon client with tight connect/read/call caps so a single hung or
     * rate-limited Stremio addon never stalls stream resolution for 20+ seconds.
     */
    @Volatile
    var streamFetchClient: OkHttpClient = buildStreamFetchClient(this.okHttpClient)
        private set

    @Synchronized
    fun attachDiskCache(cacheDir: File) {
        if (okHttpClient.cache != null) return
        val diskDir = File(cacheDir, HTTP_CACHE_DIR_NAME).apply { mkdirs() }
        val updated = okHttpClient.newBuilder()
            .cache(Cache(diskDir, HTTP_DISK_CACHE_BYTES))
            .build()
        okHttpClient = updated
        fastSearchClient = buildFastSearchClient(updated)
        streamFetchClient = buildStreamFetchClient(updated)
    }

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

    suspend fun fetchManifest(
        rawManifestUrl: String,
        fastMode: Boolean = false
    ): Result<Pair<String, StremioManifest>> =
        withContext(Dispatchers.IO) {
            runCatchingNonCancellable {
                val manifestUrl = normalizeManifestUrl(rawManifestUrl)
                val body = executeGet(manifestUrl, useFastClient = fastMode)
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
        genre: String? = null,
        skip: Int = 0,
        fastMode: Boolean = false
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatchingNonCancellable {
            val encodedType = encodeSegment(type)
            val encodedCatalog = encodeSegment(catalogId)
            val extraParts = buildList {
                if (!searchQuery.isNullOrBlank()) {
                    add("search=${encodeSegment(searchQuery.trim())}")
                } else if (!genre.isNullOrBlank()) {
                    add("genre=${encodeSegment(genre.trim())}")
                }
                if (skip > 0) {
                    add("skip=$skip")
                }
            }
            val extraSegment = if (extraParts.isEmpty()) "" else "/${extraParts.joinToString("&")}"
            val url = "${baseUrl.trimEnd('/')}/catalog/$encodedType/$encodedCatalog$extraSegment.json"
            val body = executeGet(url, useFastClient = fastMode)
            val response = json.decodeFromString<StremioCatalogResponse>(body)
            response.metas
                .filter { it.id.isNotBlank() && it.name.isNotBlank() }
                .map { it.toMediaItem(baseUrl) }
                .distinctBy { "${it.type}:${it.id}" }
        }
    }

    /**
     * Ultra-fast (~100ms) public IMDb instant suggestion & search endpoint.
     * Works reliably for movies, TV series, anime, partial words, and typos,
     * returning real IMDb tt-IDs compatible with Cinemeta, Torrentio, Comet, MediaFusion & SubSource.
     */
    suspend fun fetchImdbSuggestions(
        query: String,
        typeFilter: String? = null
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatchingNonCancellable {
            val clean = query.trim()
            if (clean.length < 2) return@runCatchingNonCancellable emptyList()
            val encoded = encodeSegment(clean)
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json"
            val body = executeGet(url, useFastClient = true)
            val root = json.parseToJsonElement(body).jsonObject
            val items = root["d"]?.jsonArray ?: return@runCatchingNonCancellable emptyList()

            items.mapNotNull { el ->
                val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapNotNull null
                if (!id.startsWith("tt", ignoreCase = true)) return@mapNotNull null

                val title = obj["l"]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapNotNull null
                val qid = obj["qid"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US)
                    ?: obj["q"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US)
                    ?: ""

                // Skip video games & podcasts
                if ("game" in qid || "podcast" in qid || "music" in qid) return@mapNotNull null

                val mappedType = when {
                    "series" in qid || "tvmini" in qid || "mini" in qid || "tvspecial" in qid -> "series"
                    else -> "movie"
                }

                if (typeFilter != null && mappedType != typeFilter) return@mapNotNull null

                val year = obj["y"]?.jsonPrimitive?.intOrNull?.toString()
                    ?: obj["yr"]?.jsonPrimitive?.contentOrNull?.take(4)
                val rawPoster = runCatching {
                    obj["i"]?.jsonObject?.get("imageUrl")?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                val poster = rawPoster?.replace("_V1_.jpg", "_V1_UX360_.jpg")
                val castLine = obj["s"]?.jsonPrimitive?.contentOrNull

                MediaItem(
                    id = id,
                    type = mappedType,
                    title = title,
                    posterUrl = poster,
                    backgroundUrl = rawPoster ?: poster,
                    year = year,
                    rating = null,
                    description = castLine,
                    genres = emptyList(),
                    sourceAddonUrl = CINEMETA_BASE_URL,
                    imdbId = id
                )
            }
        }
    }

    suspend fun fetchMeta(
        baseUrl: String,
        type: String,
        id: String
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatchingNonCancellable {
            val url = "${baseUrl.trimEnd('/')}/meta/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(url)
            parseMetaResponseBody(body, baseUrl, fallbackId = id, fallbackType = type)
        }
    }

    internal fun parseMetaResponseBody(
        body: String,
        baseUrl: String,
        fallbackId: String = "",
        fallbackType: String = "movie"
    ): MediaDetail {
        val response = json.decodeFromString<StremioMetaResponse>(body)
        val meta = response.meta ?: error("No metadata returned for $fallbackId")
        val normalizedMetaId = meta.id.trim().ifBlank { fallbackId }
        val bridgedImdbId = meta.resolvedImdbId
        val episodePrefixId = bridgedImdbId ?: normalizedMetaId

        val rawEpisodes = meta.videos.mapIndexed { idx, v ->
            val seasonNum = (v.season ?: 1).coerceAtLeast(0)
            val episodeNum = (v.episode ?: v.number ?: (idx + 1)).coerceAtLeast(0)
            val rawEpId = v.id.trim()
            val normalizedEpId = when {
                rawEpId.startsWith("tt", ignoreCase = true) -> rawEpId
                rawEpId.startsWith("kitsu:", ignoreCase = true) -> rawEpId
                rawEpId.startsWith("mal:", ignoreCase = true) -> rawEpId
                bridgedImdbId != null && seasonNum >= 0 && episodeNum > 0 ->
                    "$bridgedImdbId:$seasonNum:$episodeNum"
                rawEpId.isNotBlank() -> rawEpId
                else -> "$episodePrefixId:$seasonNum:$episodeNum"
            }
            EpisodeItem(
                id = normalizedEpId,
                title = v.title?.takeIf { it.isNotBlank() }
                    ?: v.name?.takeIf { it.isNotBlank() }
                    ?: "Episode $episodeNum",
                season = seasonNum,
                episode = episodeNum,
                overview = v.overview?.takeIf { it.isNotBlank() } ?: v.description?.takeIf { it.isNotBlank() },
                thumbnailUrl = v.thumbnail?.takeIf { it.isNotBlank() },
                released = v.released?.trim()?.takeIf { it.isNotBlank() },
                bridgedImdbSeason = v.imdbSeason?.takeIf { it > 0 },
                bridgedImdbEpisode = v.imdbEpisode?.takeIf { it > 0 }
            )
        }

        // Deduplicate duplicate TMDB / third-party episode entries so Compose LazyColumn keys never collide!
        val episodes = rawEpisodes
            .sortedWith(compareBy<EpisodeItem> { it.season }.thenBy { it.episode })
            .distinctBy { Triple(it.season, it.episode, it.id.ifBlank { "${it.season}:${it.episode}" }) }

        val inferredImdbSeason = episodes
            .mapNotNull { it.bridgedImdbSeason }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key

        val trailerYtId = meta.trailerStreams
            .firstOrNull { !it.ytId.isNullOrBlank() }?.ytId?.trim()
            ?: meta.trailers
                .firstOrNull { it.source.isNotBlank() && it.type.equals("Trailer", ignoreCase = true) }?.source?.trim()
            ?: meta.trailers
                .firstOrNull { it.source.isNotBlank() }?.source?.trim()

        val mappedItem = meta.toMediaItem(baseUrl).let { item ->
            item.copy(
                id = normalizedMetaId,
                type = item.type.ifBlank { fallbackType },
                imdbId = bridgedImdbId ?: item.imdbId
            )
        }

        return MediaDetail(
            item = mappedItem,
            runtime = meta.resolvedRuntime,
            cast = meta.resolvedCast,
            directors = meta.resolvedDirectors,
            episodes = episodes,
            trailerYoutubeId = trailerYtId,
            initialSelectedSeason = inferredImdbSeason
        )
    }

    suspend fun fetchStreams(
        baseUrl: String,
        addonName: String,
        type: String,
        id: String
    ): Result<List<ResolvedStream>> = withContext(Dispatchers.IO) {
        runCatchingNonCancellable {
            val url = "${baseUrl.trimEnd('/')}/stream/${encodeSegment(type)}/${encodeSegment(id)}.json"
            val body = executeGet(
                url = url,
                clientOverride = streamFetchClient,
                cacheControl = CacheControl.FORCE_NETWORK
            )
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
                val bingeGroup = stream.behaviorHints?.bingeGroup?.takeIf { it.isNotBlank() }
                val releaseGroup = EpisodeFilenameParser.extractReleaseGroup(
                    combinedTitle = combinedText,
                    filename = stream.behaviorHints?.filename
                )
                val isPack = detectSeasonPackHeuristic(
                    type = type,
                    infoHash = hash,
                    streamTitle = stream.title,
                    streamDescription = stream.description,
                    filename = stream.behaviorHints?.filename
                )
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
                    bingeGroup = bingeGroup,
                    releaseGroup = releaseGroup,
                    sources = stream.sources,
                    proxyHeaders = proxyHeaders,
                    isSeasonPack = isPack,
                    hintedSubtitleLangs = emptyList()
                )
            }
        }
    }

    fun buildMagnetUri(
        infoHash: String,
        displayName: String,
        extraSources: List<String> = emptyList()
    ): String {
        return VerifiedPublicTrackers.buildRichMagnetUri(
            infoHash = infoHash,
            existingMagnet = null,
            displayName = displayName,
            extraSources = extraSources
        )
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

    private fun executeGet(
        url: String,
        useFastClient: Boolean = false,
        clientOverride: OkHttpClient? = null,
        cacheControl: CacheControl? = null
    ): String {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "application/json, text/plain, */*")
            .apply {
                if (cacheControl != null) cacheControl(cacheControl)
            }
            .get()
            .build()
        val client = clientOverride ?: if (useFastClient) fastSearchClient else okHttpClient
        client.newCall(request).execute().use { response ->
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
        val rel = resolvedReleaseInfo
        val yearVal = rel?.take(4)?.takeIf { it.all(Char::isDigit) }
        return MediaItem(
            id = id,
            type = type,
            title = name,
            posterUrl = poster,
            backgroundUrl = background ?: poster,
            year = yearVal ?: rel,
            rating = resolvedImdbRating,
            description = description,
            genres = resolvedGenres,
            sourceAddonUrl = sourceBaseUrl.ifBlank { CINEMETA_BASE_URL },
            imdbId = resolvedImdbId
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

    /**
     * Strict zero-false-positive heuristic season pack detector for series torrents.
     *
     * Rules:
     * 1) Isolates the actual torrent root release name (ignoring addon headers like "Torrentio 1080p"
     *    and ignoring the per-episode file line below it).
     * 2) HARD-REJECTS any torrent whose root name targets a single episode (e.g. S01E01, 1x04, E05)
     *    unless it explicitly carries a multi-episode range (E01-E10, 01-12) or Complete/Pack/Batch tag.
     * 3) NEVER assumes `fileIdx > 0`, folder slash, or large file size alone means a season pack
     *    (single 4K episodes frequently have a Sample/ or .nfo file making fileIdx=1 and size 5+ GB!).
     */
    internal fun detectSeasonPackHeuristic(
        type: String,
        infoHash: String?,
        streamTitle: String?,
        streamDescription: String?,
        filename: String?
    ): Boolean {
        if (!type.equals("series", ignoreCase = true) || infoHash.isNullOrBlank()) return false

        val rawLines = listOfNotNull(streamTitle, streamDescription)
            .flatMap { it.lineSequence().toList() }
            .map { it.trim() }
            .filter {
                it.isNotBlank() &&
                    !it.startsWith("👤") &&
                    !it.startsWith("👥") &&
                    !it.startsWith("💾") &&
                    !it.startsWith("⚙") &&
                    !it.startsWith("🌱")
            }

        val folderFromFilename = filename
            ?.takeIf { it.contains('/') }
            ?.substringBefore('/')
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        // Root release name: top folder if present, otherwise first content line of title/description
        val rootLine = folderFromFilename ?: rawLines.firstOrNull().orEmpty()
        if (rootLine.isBlank()) return false

        // Explicit multi-episode / complete season / batch pack patterns
        val explicitPackRegex = Regex(
            """(?i)(\bcomplete\b|\bfull[\s._\-]*season\b|\bseason[\s._\-]*\d{1,2}\b(?!\s*episode)|\bseasons?[\s._\-]*\d{1,2}[\s._\-]*(?:to|-)[\s._\-]*\d{1,2}\b|\bs\d{1,2}[\s._\-]*(?:to|-)[\s._\-]*s?\d{1,2}\b|\bs\d{1,2}e\d{1,3}[\s._\-]*-[\s._\-]*e?\d{1,3}\b|\be0?1[\s._\-]*-[\s._\-]*e?\d{2,3}\b|\b(?:ep|eps)[\s._\-]*\d{1,2}[\s._\-]*-[\s._\-]*\d{1,3}\b|\bbatch\b|\bseason[\s._\-]*pack\b|\bintegral\b)"""
        )
        if (explicitPackRegex.containsMatchIn(rootLine)) return true

        // Hard-reject single-episode root names (e.g. "Show.S01E05.1080p.WEB-DL.mkv", "Show 1x03", "Show - Episode 04")
        val singleEpisodeRegex = Regex(
            """(?i)(\bs\d{1,2}[\s._\-]*e\d{1,3}\b|\b\d{1,2}x\d{1,3}\b|\bepisode[\s._\-]*\d{1,3}\b|\bep[\s._\-]*\d{1,3}\b)"""
        )
        if (singleEpisodeRegex.containsMatchIn(rootLine)) return false

        // Classic Torrentio/Comet/MediaFusion pack header: root line specifies Season (S01 / S02)
        // WITHOUT any episode number (E01), while line 2 or filename holds the episode video!
        val hasSeasonTokenOnly = Regex("""(?i)(?:^|[\s._\-\[\(])s0?\d{1,2}(?:$|[\s._\-\]\)])""").containsMatchIn(rootLine)
        if (hasSeasonTokenOnly) return true

        return false
    }

    companion object {
        private const val HTTP_CACHE_DIR_NAME = "http_cache"
        private const val HTTP_DISK_CACHE_BYTES = 25L * 1024L * 1024L

        fun defaultOkHttpClient(cacheDir: File? = null): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .apply {
                    if (cacheDir != null) {
                        cache(Cache(File(cacheDir, HTTP_CACHE_DIR_NAME).apply { mkdirs() }, HTTP_DISK_CACHE_BYTES))
                    }
                }
                .build()
        }

        private fun buildFastSearchClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()

        private fun buildStreamFetchClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7500, TimeUnit.MILLISECONDS)
            .callTimeout(8500, TimeUnit.MILLISECONDS)
            .build()
    }
}
