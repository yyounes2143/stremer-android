package com.streamer.android.data.repository

import com.streamer.android.data.local.FavoriteEntity
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.CINEMETA_BASE_URL
import com.streamer.android.data.model.CINEMETA_MANIFEST_URL
import com.streamer.android.data.model.COMET_MANIFEST_URL
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.MEDIAFUSION_MANIFEST_URL
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.OPENSUBTITLES_MANIFEST_URL
import com.streamer.android.data.model.PlaybackSession
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.model.SUBDL_MANIFEST_URL
import com.streamer.android.data.model.StremioCatalogDef
import com.streamer.android.data.model.StremioExtraDef
import com.streamer.android.data.model.StremioManifest
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.model.TMDB_MANIFEST_URL
import com.streamer.android.data.model.TORRENTIO_MANIFEST_URL
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.TorrentStreamingEngine
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive

class StreamerRepository(
    private val dao: StreamerDao,
    private val preferencesManager: PreferencesManager,
    private val stremioClient: StremioApiClient,
    private val resolverClient: ResolverAndTraktClient,
    val torrentEngine: TorrentStreamingEngine,
    val subtitleParser: SubtitleParserEngine
) {
    val favoritesFlow: Flow<List<FavoriteEntity>> = dao.observeFavorites()
    val watchHistoryFlow: Flow<List<WatchHistoryEntity>> = dao.observeWatchHistory()
    val installedAddonsFlow: Flow<List<InstalledAddonEntity>> = dao.observeInstalledAddons()
    val preferencesFlow: Flow<UserPreferences> = preferencesManager.preferencesFlow

    private val _activePlaybackSession = MutableStateFlow<PlaybackSession?>(null)
    val activePlaybackSession: StateFlow<PlaybackSession?> = _activePlaybackSession.asStateFlow()

    fun startPlaybackSession(session: PlaybackSession) {
        _activePlaybackSession.value = session
    }

    fun observeIsFavorite(id: String): Flow<Boolean> = dao.observeIsFavorite(id)

    suspend fun initializeDefaults() {
        preferencesManager.ensureUserId()
        val existingUrls = dao.observeInstalledAddons().first().map { it.manifestUrl.lowercase() }.toSet()

        val essentialDefaults = listOf(
            Triple(CINEMETA_MANIFEST_URL, true, "Cinemeta"),
            Triple(TMDB_MANIFEST_URL, false, "TMDB"),
            Triple(TORRENTIO_MANIFEST_URL, false, "Torrentio"),
            Triple(COMET_MANIFEST_URL, false, "Comet"),
            Triple(MEDIAFUSION_MANIFEST_URL, false, "MediaFusion"),
            Triple(OPENSUBTITLES_MANIFEST_URL, true, "OpenSubtitles v3"),
            Triple(SUBDL_MANIFEST_URL, false, "SubDL")
        )

        coroutineScope {
            essentialDefaults.map { (url, isBuiltIn, fallbackName) ->
                async {
                    val alreadyHasSimilar = when {
                        url == TORRENTIO_MANIFEST_URL -> existingUrls.any { "torrentio" in it }
                        url == COMET_MANIFEST_URL -> existingUrls.any { "comet" in it }
                        url == MEDIAFUSION_MANIFEST_URL -> existingUrls.any { "mediafusion" in it }
                        url == TMDB_MANIFEST_URL -> existingUrls.any { "tmdb" in it }
                        url == SUBDL_MANIFEST_URL -> existingUrls.any { "subdl" in it }
                        url == OPENSUBTITLES_MANIFEST_URL -> existingUrls.any { "opensubtitles" in it }
                        url == CINEMETA_MANIFEST_URL -> existingUrls.any { "cinemeta" in it }
                        else -> url.lowercase() in existingUrls
                    }
                    if (!alreadyHasSimilar) {
                        installDefaultAddon(url, isBuiltIn, fallbackName)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun installDefaultAddon(
        manifestUrl: String,
        isBuiltIn: Boolean,
        fallbackName: String
    ) {
        val fetched = stremioClient.fetchManifest(manifestUrl)
        if (fetched.isSuccess) {
            val (normalizedUrl, manifest) = fetched.getOrThrow()
            dao.upsertAddon(
                InstalledAddonEntity(
                    manifestUrl = normalizedUrl,
                    baseUrl = stremioClient.deriveBaseUrl(normalizedUrl),
                    addonId = manifest.id,
                    name = manifest.name,
                    description = manifest.description,
                    version = manifest.version,
                    logoUrl = manifest.logo,
                    manifestJson = stremioClient.json.encodeToString(manifest),
                    isEnabled = true,
                    isBuiltIn = isBuiltIn
                )
            )
            return
        }

        // Offline / slow-network resilient fallback manifests for critical addons
        val fallbackManifest = when (manifestUrl) {
            CINEMETA_MANIFEST_URL -> StremioManifest(
                id = "com.linvo.cinemeta",
                name = "Cinemeta",
                version = "3.0.14",
                description = "Official Stremio movies & series catalog",
                types = listOf("movie", "series"),
                resources = listOf(JsonPrimitive("catalog"), JsonPrimitive("meta")),
                catalogs = listOf(
                    StremioCatalogDef(
                        type = "movie",
                        id = "top",
                        name = "Popular Movies",
                        extra = listOf(StremioExtraDef(name = "search"))
                    ),
                    StremioCatalogDef(
                        type = "series",
                        id = "top",
                        name = "Popular TV Shows",
                        extra = listOf(StremioExtraDef(name = "search"))
                    )
                )
            )

            TORRENTIO_MANIFEST_URL -> StremioManifest(
                id = "com.stremio.torrentio.addon",
                name = "Torrentio",
                version = "0.0.15",
                description = "Provides torrent streams from scraped torrent providers",
                types = listOf("movie", "series", "anime"),
                resources = listOf(JsonPrimitive("stream"))
            )

            OPENSUBTITLES_MANIFEST_URL -> StremioManifest(
                id = "org.stremio.opensubtitlesv3",
                name = "OpenSubtitles v3",
                version = "1.0.0",
                description = "Official OpenSubtitles v3 addon for Stremio",
                types = listOf("movie", "series"),
                resources = listOf(JsonPrimitive("subtitles"))
            )

            else -> null
        }

        if (fallbackManifest != null) {
            dao.upsertAddon(
                InstalledAddonEntity(
                    manifestUrl = manifestUrl,
                    baseUrl = stremioClient.deriveBaseUrl(manifestUrl),
                    addonId = fallbackManifest.id,
                    name = fallbackManifest.name.ifBlank { fallbackName },
                    description = fallbackManifest.description,
                    version = fallbackManifest.version,
                    logoUrl = null,
                    manifestJson = stremioClient.json.encodeToString(fallbackManifest),
                    isEnabled = true,
                    isBuiltIn = isBuiltIn
                )
            )
        }
    }

    suspend fun installAddonByUrl(rawUrl: String): Result<InstalledAddonEntity> {
        return stremioClient.fetchManifest(rawUrl).map { (normalizedUrl, manifest) ->
            val entity = InstalledAddonEntity(
                manifestUrl = normalizedUrl,
                baseUrl = stremioClient.deriveBaseUrl(normalizedUrl),
                addonId = manifest.id,
                name = manifest.name,
                description = manifest.description,
                version = manifest.version,
                logoUrl = manifest.logo,
                manifestJson = stremioClient.json.encodeToString(manifest),
                isEnabled = true,
                isBuiltIn = false
            )
            dao.upsertAddon(entity)
            entity
        }
    }

    suspend fun toggleAddon(manifestUrl: String, enabled: Boolean) {
        dao.setAddonEnabled(manifestUrl, enabled)
    }

    suspend fun removeAddon(manifestUrl: String) {
        dao.deleteAddon(manifestUrl)
    }

    suspend fun loadHomeCatalogSections(): Result<List<CatalogSection>> = runCatching {
        val enabled = dao.getEnabledAddons()
        val catalogRequests = enabled.flatMap { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@flatMap emptyList()

            manifest.catalogs
                .filter { cat -> cat.extra.none { it.isRequired == true } }
                .take(3)
                .map { cat -> Triple(addon, manifest, cat) }
        }

        coroutineScope {
            catalogRequests.map { (addon, _, cat) ->
                async {
                    val items = stremioClient.fetchCatalog(
                        baseUrl = addon.baseUrl,
                        type = cat.type,
                        catalogId = cat.id
                    ).getOrElse { emptyList() }
                    if (items.isEmpty()) null
                    else {
                        val displayTitle = buildString {
                            append(cat.name ?: cat.id.replaceFirstChar { it.uppercase() })
                            if (addon.name != "Cinemeta") append(" • ${addon.name}")
                        }
                        CatalogSection(
                            id = "${addon.addonId}_${cat.type}_${cat.id}",
                            title = displayTitle,
                            type = cat.type,
                            addonName = addon.name,
                            items = items.take(20)
                        )
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun searchAcrossAddons(
        query: String,
        typeFilter: String? = null
    ): Result<List<MediaItem>> = runCatching {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@runCatching emptyList()

        val enabled = dao.getEnabledAddons()
        val searchableCatalogs = enabled.flatMap { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@flatMap emptyList()

            manifest.catalogs
                .filter { cat ->
                    (cat.supportsSearch || addon.addonId == "com.linvo.cinemeta") &&
                        (typeFilter == null || cat.type == typeFilter)
                }
                .take(2)
                .map { cat -> addon to cat }
        }

        coroutineScope {
            searchableCatalogs.map { (addon, cat) ->
                async {
                    stremioClient.fetchCatalog(
                        baseUrl = addon.baseUrl,
                        type = cat.type,
                        catalogId = cat.id,
                        searchQuery = cleanQuery
                    ).getOrElse { emptyList() }
                }
            }.awaitAll().flatten().distinctBy { "${it.type}:${it.id}" }
        }
    }

    suspend fun loadMediaDetail(
        type: String,
        id: String,
        preferredBaseUrl: String? = null
    ): Result<MediaDetail> {
        val candidates = buildList {
            if (!preferredBaseUrl.isNullOrBlank()) add(preferredBaseUrl)
            add(CINEMETA_BASE_URL)
            dao.getEnabledAddons().forEach { add(it.baseUrl) }
        }.distinct()

        for (base in candidates) {
            val result = stremioClient.fetchMeta(base, type, id)
            if (result.isSuccess) return result
        }
        return Result.failure(IllegalStateException("Could not load details for $id"))
    }

    suspend fun resolveStreams(type: String, id: String): List<ResolvedStream> {
        val enabled = dao.getEnabledAddons()
        val prefs = preferencesFlow.first()
        val activeResolver = prefs.resolverStates.firstOrNull { it.apiKey.isNotBlank() }

        val streamAddons = enabled.filter { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@filter false
            manifest.supportsResource("stream") ||
                addon.baseUrl.contains("torrentio", ignoreCase = true) ||
                addon.baseUrl.contains("comet", ignoreCase = true) ||
                addon.baseUrl.contains("mediafusion", ignoreCase = true)
        }

        val addonStreams = coroutineScope {
            streamAddons.map { addon ->
                async {
                    val effectiveBaseUrl = injectDebridIntoAddonBaseUrl(addon.baseUrl, activeResolver)
                    stremioClient.fetchStreams(
                        baseUrl = effectiveBaseUrl,
                        addonName = addon.name,
                        type = type,
                        id = id
                    ).getOrElse { emptyList() }
                }
            }.awaitAll().flatten()
        }

        // Prioritize Debrid cached / direct HTTP streams, then highest seeders & quality
        return addonStreams.sortedWith(
            compareByDescending<ResolvedStream> { it.isDebridCached }
                .thenByDescending { it.seeders }
                .thenByDescending { qualityRank(it.qualityBadge) }
        )
    }

    suspend fun resolveInfoHashToDirectHttp(infoHash: String, fileIdx: Int?): String? {
        val prefs = preferencesFlow.first()
        val configured = prefs.resolverStates.filter { it.apiKey.isNotBlank() }
        for (state in configured) {
            val resolved = resolverClient.resolveInfoHashWithDebrid(
                provider = state.provider,
                apiKey = state.apiKey,
                infoHash = infoHash,
                fileIdx = fileIdx
            ).getOrNull()
            if (!resolved.isNullOrBlank()) return resolved
        }
        return null
    }

    private fun injectDebridIntoAddonBaseUrl(
        baseUrl: String,
        resolver: com.streamer.android.data.model.ResolverState?
    ): String {
        if (resolver == null || resolver.apiKey.isBlank()) return baseUrl
        val cleanBase = baseUrl.trimEnd('/')
        if (cleanBase.contains("torrentio.strem.fun", ignoreCase = true) && !cleanBase.contains("=")) {
            val paramName = when (resolver.provider) {
                ResolverProvider.REAL_DEBRID -> "realdebrid"
                ResolverProvider.TORBOX -> "torbox"
                ResolverProvider.ALL_DEBRID -> "alldebrid"
                ResolverProvider.PREMIUMIZE -> "premiumize"
                ResolverProvider.DEBRID_LINK -> "debridlink"
                ResolverProvider.OFFCLOUD -> "offcloud"
                else -> null
            }
            if (paramName != null) {
                return "$cleanBase/$paramName=${resolver.apiKey.trim()}"
            }
        }
        return baseUrl
    }

    suspend fun fetchSubtitles(type: String, id: String): List<SubtitleTrack> {
        val enabled = dao.getEnabledAddons()
        val subtitleAddons = enabled.filter { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@filter false
            manifest.supportsResource("subtitles") ||
                addon.baseUrl.contains("opensubtitles", ignoreCase = true) ||
                addon.baseUrl.contains("subdl", ignoreCase = true) ||
                addon.baseUrl.contains("subsource", ignoreCase = true)
        }
        val preferredLang = preferencesFlow.first().preferredSubtitleLang

        val tracks = coroutineScope {
            subtitleAddons.map { addon ->
                async {
                    stremioClient.fetchSubtitles(
                        baseUrl = addon.baseUrl,
                        providerName = addon.name,
                        type = type,
                        id = id
                    ).getOrElse { emptyList() }
                }
            }.awaitAll().flatten()
        }

        // Always pin Arabic and preferred language subtitles at the very top
        return tracks
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<SubtitleTrack> { it.languageCode == preferredLang }
                    .thenByDescending { it.isArabic }
                    .thenByDescending { it.languageCode == "eng" }
            )
    }

    suspend fun toggleFavorite(item: MediaItem) {
        val isFav = dao.observeIsFavorite(item.id).first()
        if (isFav) {
            dao.deleteFavorite(item.id)
        } else {
            dao.insertFavorite(
                FavoriteEntity(
                    id = item.id,
                    type = item.type,
                    title = item.title,
                    posterUrl = item.posterUrl,
                    backgroundUrl = item.backgroundUrl,
                    year = item.year,
                    rating = item.rating,
                    description = item.description
                )
            )
        }
    }

    suspend fun removeFavorite(id: String) = dao.deleteFavorite(id)

    suspend fun saveWatchProgress(
        mediaId: String,
        episodeId: String?,
        type: String,
        title: String,
        subtitle: String?,
        posterUrl: String?,
        streamUrl: String,
        positionMs: Long,
        durationMs: Long
    ) {
        val key = episodeId?.let { "$mediaId:$it" } ?: mediaId
        dao.upsertWatchHistory(
            WatchHistoryEntity(
                mediaKey = key,
                mediaId = mediaId,
                episodeId = episodeId,
                type = type,
                title = title,
                subtitle = subtitle,
                posterUrl = posterUrl,
                streamUrl = streamUrl,
                positionMs = positionMs,
                durationMs = durationMs
            )
        )
    }

    suspend fun clearWatchHistory() = dao.clearWatchHistory()

    suspend fun saveAndVerifyResolver(
        provider: ResolverProvider,
        apiKey: String
    ): Result<String> {
        val result = resolverClient.verifyResolverKey(provider, apiKey)
        if (result.isSuccess) {
            preferencesManager.saveResolverKey(
                provider = provider,
                apiKey = apiKey,
                isVerified = true,
                accountSummary = result.getOrNull()
            )
        } else {
            preferencesManager.saveResolverKey(
                provider = provider,
                apiKey = apiKey,
                isVerified = false,
                accountSummary = result.exceptionOrNull()?.message
            )
        }
        return result
    }

    suspend fun clearResolverKey(provider: ResolverProvider) {
        preferencesManager.saveResolverKey(provider, "", false, null)
    }

    suspend fun setAppLanguage(langCode: String) = preferencesManager.setAppLanguage(langCode)
    suspend fun setSubtitleLanguage(langCode: String) = preferencesManager.setSubtitleLanguage(langCode)
    suspend fun setSubtitleScale(scale: Float) = preferencesManager.setSubtitleScale(scale)
    suspend fun setSubtitleFontSize(sizeSp: Float) = preferencesManager.setSubtitleFontSize(sizeSp)
    suspend fun setSubtitleBottomPadding(dp: Float) = preferencesManager.setSubtitleBottomPadding(dp)
    suspend fun setSubtitleColorIndex(index: Int) = preferencesManager.setSubtitleColorIndex(index)
    suspend fun setSubtitleBgOpacity(opacity: Float) = preferencesManager.setSubtitleBgOpacity(opacity)
    suspend fun setSubtitleBold(bold: Boolean) = preferencesManager.setSubtitleBold(bold)
    suspend fun setPreferExternalPlayer(prefer: Boolean) = preferencesManager.setPreferExternalPlayer(prefer)
    suspend fun setAutoPlayNext(autoPlay: Boolean) = preferencesManager.setAutoPlayNext(autoPlay)

    suspend fun saveAndSyncTrakt(
        username: String,
        clientId: String,
        accessToken: String
    ): Result<List<MediaItem>> {
        preferencesManager.saveTraktConfig(username, clientId, accessToken)
        return resolverClient.fetchTraktWatchlist(username, clientId, accessToken)
    }

    private fun qualityRank(badge: String): Int = when (badge.uppercase()) {
        "4K" -> 5
        "1080P" -> 4
        "720P" -> 3
        "HD" -> 2
        "480P" -> 1
        else -> 0
    }
}
