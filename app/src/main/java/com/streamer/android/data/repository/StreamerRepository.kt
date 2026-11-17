package com.streamer.android.data.repository

import com.streamer.android.data.local.FavoriteEntity
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.CINEMETA_BASE_URL
import com.streamer.android.data.model.CINEMETA_MANIFEST_URL
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.MediaDetail
import com.streamer.android.data.model.MediaItem
import com.streamer.android.data.model.OPENSUBTITLES_MANIFEST_URL
import com.streamer.android.data.model.ResolvedStream
import com.streamer.android.data.model.ResolverProvider
import com.streamer.android.data.model.StremioManifest
import com.streamer.android.data.model.SubtitleTrack
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString

class StreamerRepository(
    private val dao: StreamerDao,
    private val preferencesManager: PreferencesManager,
    private val stremioClient: StremioApiClient,
    private val resolverClient: ResolverAndTraktClient
) {
    val favoritesFlow: Flow<List<FavoriteEntity>> = dao.observeFavorites()
    val watchHistoryFlow: Flow<List<WatchHistoryEntity>> = dao.observeWatchHistory()
    val installedAddonsFlow: Flow<List<InstalledAddonEntity>> = dao.observeInstalledAddons()
    val preferencesFlow: Flow<UserPreferences> = preferencesManager.preferencesFlow

    fun observeIsFavorite(id: String): Flow<Boolean> = dao.observeIsFavorite(id)

    suspend fun initializeDefaults() {
        preferencesManager.ensureUserId()
        if (dao.getAddonCount() == 0) {
            installDefaultAddon(CINEMETA_MANIFEST_URL, isBuiltIn = true)
            installDefaultAddon(OPENSUBTITLES_MANIFEST_URL, isBuiltIn = true)
        }
    }

    private suspend fun installDefaultAddon(manifestUrl: String, isBuiltIn: Boolean) {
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
        } else if (manifestUrl == CINEMETA_MANIFEST_URL) {
            val fallbackManifest = StremioManifest(
                id = "com.linvo.cinemeta",
                name = "Cinemeta",
                version = "3.0.14",
                description = "The official addon for movie and series catalogs",
                types = listOf("movie", "series"),
                catalogs = listOf(
                    com.streamer.android.data.model.StremioCatalogDef(
                        type = "movie",
                        id = "top",
                        name = "Popular Movies",
                        extra = listOf(com.streamer.android.data.model.StremioExtraDef(name = "search"))
                    ),
                    com.streamer.android.data.model.StremioCatalogDef(
                        type = "series",
                        id = "top",
                        name = "Popular TV Shows",
                        extra = listOf(com.streamer.android.data.model.StremioExtraDef(name = "search"))
                    )
                )
            )
            dao.upsertAddon(
                InstalledAddonEntity(
                    manifestUrl = CINEMETA_MANIFEST_URL,
                    baseUrl = CINEMETA_BASE_URL,
                    addonId = fallbackManifest.id,
                    name = fallbackManifest.name,
                    description = fallbackManifest.description,
                    version = fallbackManifest.version,
                    logoUrl = null,
                    manifestJson = stremioClient.json.encodeToString(fallbackManifest),
                    isEnabled = true,
                    isBuiltIn = true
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
        val streamAddons = enabled.filter { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@filter false
            manifest.supportsResource("stream")
        }

        return coroutineScope {
            streamAddons.map { addon ->
                async {
                    stremioClient.fetchStreams(
                        baseUrl = addon.baseUrl,
                        addonName = addon.name,
                        type = type,
                        id = id
                    ).getOrElse { emptyList() }
                }
            }.awaitAll().flatten()
        }
    }

    suspend fun fetchSubtitles(type: String, id: String): List<SubtitleTrack> {
        val enabled = dao.getEnabledAddons()
        val subtitleAddons = enabled.filter { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull() ?: return@filter false
            manifest.supportsResource("subtitles")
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

        return tracks.sortedByDescending { it.languageCode == preferredLang }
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
}
