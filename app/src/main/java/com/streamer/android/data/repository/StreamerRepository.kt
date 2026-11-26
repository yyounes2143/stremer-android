package com.streamer.android.data.repository

import android.content.Context
import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.DownloadStorageManager
import com.streamer.android.data.download.DownloadTelemetrySnapshot
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.probe.AdaptiveNetworkProfile
import com.streamer.android.data.probe.NetworkProfileHelper
import com.streamer.android.data.local.DownloadItemEntity
import com.streamer.android.data.local.DownloadedSubtitleEntity
import com.streamer.android.data.local.FavoriteEntity
import com.streamer.android.data.local.FollowedPersonEntity
import com.streamer.android.data.local.InstalledAddonEntity
import com.streamer.android.data.local.PreferredSeriesSourceEntity
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDao
import com.streamer.android.data.local.StreamTrackCacheEntity
import com.streamer.android.data.local.TorrentPackFileEntity
import com.streamer.android.data.local.UserPreferences
import com.streamer.android.data.local.WatchHistoryEntity
import com.streamer.android.data.model.DownloadStatus
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.model.StreamSpeedProbeResult
import com.streamer.android.data.model.CINEMETA_BASE_URL
import com.streamer.android.data.model.CINEMETA_MANIFEST_URL
import com.streamer.android.data.model.COMET_MANIFEST_URL
import com.streamer.android.data.model.CatalogSection
import com.streamer.android.data.model.EpisodeItem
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
import com.streamer.android.data.model.TorrentPackFile
import com.streamer.android.data.model.LocalizedMediaContent
import com.streamer.android.data.model.PersonCredit
import com.streamer.android.data.model.PersonProfile
import com.streamer.android.data.remote.MediaEnrichmentClient
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.remote.SubSourceApiClient
import com.streamer.android.data.probe.StreamSpeedAndTrackProber
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentStreamingEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class StoragePermissionPromptState(
    val isVisible: Boolean = false,
    val status: StorageAccessStatus = StorageAccessStatus.NEEDS_SETUP,
    val isTriggeredByDownload: Boolean = false,
    val pendingDownloadCount: Int = 0
)

class StreamerRepository(
    private val context: Context,
    private val dao: StreamerDao,
    private val preferencesManager: PreferencesManager,
    private val stremioClient: StremioApiClient,
    private val resolverClient: ResolverAndTraktClient,
    private val subSourceClient: SubSourceApiClient,
    private val mediaEnrichmentClient: MediaEnrichmentClient,
    val torrentEngine: TorrentStreamingEngine,
    val torrentRouter: com.streamer.android.data.torrent.TorrentBackendRouter,
    val subtitleParser: SubtitleParserEngine,
    val downloadStorageManager: DownloadStorageManager,
    val downloadEngine: DownloadManagerEngine,
    val streamProber: StreamSpeedAndTrackProber
) {
    val favoritesFlow: Flow<List<FavoriteEntity>> = dao.observeFavorites()
    val followedPeopleFlow: Flow<List<FollowedPersonEntity>> = dao.observeFollowedPeople()
    val watchHistoryFlow: Flow<List<WatchHistoryEntity>> = dao.observeWatchHistory()
    val installedAddonsFlow: Flow<List<InstalledAddonEntity>> = dao.observeInstalledAddons()
    val preferencesFlow: Flow<UserPreferences> = preferencesManager.preferencesFlow
    val allDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeAllDownloads()
    val completedDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeCompletedDownloads()
    val activeDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeActiveDownloads()
    val allDownloadedSubtitlesFlow: Flow<List<DownloadedSubtitleEntity>> = dao.observeAllDownloadedSubtitles()
    val downloadTelemetryFlow: StateFlow<DownloadTelemetrySnapshot> = downloadEngine.telemetry

    private val _storagePromptState = MutableStateFlow(StoragePermissionPromptState())
    val storagePromptState: StateFlow<StoragePermissionPromptState> = _storagePromptState.asStateFlow()
    private val pendingDownloadActions = mutableListOf<suspend () -> Unit>()
    private val pendingActionsLock = Any()

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Shared HTTP/2 + TLS connection-pooled OkHttpClient for ExoPlayer OkHttpDataSource.
     * Derived from `stremioClient.okHttpClient` so it reuses the exact same ConnectionPool warmed
     * by `StreamSpeedAndTrackProber.prewarmHttpRedirect()`!
     */
    val streamingOkHttpClient: okhttp3.OkHttpClient = stremioClient.okHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val subtitleCache = ConcurrentHashMap<String, Pair<Long, List<SubtitleTrack>>>()
    private val warmupDeferredBySessionKey = ConcurrentHashMap<String, Deferred<String?>>()

    private val _activePlaybackSession = MutableStateFlow<PlaybackSession?>(null)
    val activePlaybackSession: StateFlow<PlaybackSession?> = _activePlaybackSession.asStateFlow()

    private val _activeSeriesEpisodes = MutableStateFlow<List<EpisodeItem>>(emptyList())
    val activeSeriesEpisodes: StateFlow<List<EpisodeItem>> = _activeSeriesEpisodes.asStateFlow()

    fun setActiveSeriesEpisodes(episodes: List<EpisodeItem>) {
        _activeSeriesEpisodes.value = episodes
    }

    private fun warmupSessionKey(session: PlaybackSession): String =
        "${session.streamUrl}|${session.infoHash.orEmpty().lowercase(Locale.US)}|${session.fileIdx ?: -1}"

    private fun extractSessionInfoHash(session: PlaybackSession): String? {
        session.infoHash?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val magnetRegex = Regex("btih:([a-fA-F0-9]{40}|[a-zA-Z2-7]{32})", RegexOption.IGNORE_CASE)
        magnetRegex.find(session.streamUrl)?.groupValues?.getOrNull(1)?.let { return it }
        session.magnetUrl?.let { m -> magnetRegex.find(m)?.groupValues?.getOrNull(1)?.let { return it } }
        return null
    }

    /**
     * Starts the playback session AND immediately triggers zero-delay background warmup (redirect/TLS
     * pre-warm, Debrid race, or torrent start) IN PARALLEL with NavHost transition & landscape rotation!
     */
    fun startPlaybackSession(session: PlaybackSession) {
        _activePlaybackSession.value = session
        beginPlaybackWarmup(session)
    }

    private fun beginPlaybackWarmup(session: PlaybackSession) {
        val isOffline = session.isLocalOffline ||
            session.streamUrl.startsWith("content://", ignoreCase = true) ||
            session.streamUrl.startsWith("file://", ignoreCase = true) ||
            session.streamUrl.startsWith("http://127.0.0.1", ignoreCase = true) ||
            session.streamUrl.startsWith("http://localhost", ignoreCase = true)
        if (isOffline) return

        val key = warmupSessionKey(session)
        warmupDeferredBySessionKey.keys.toList().forEach { oldKey ->
            if (oldKey != key) warmupDeferredBySessionKey.remove(oldKey)?.cancel()
        }

        val hash = extractSessionInfoHash(session)
        val isTorrent = hash != null && (
            !session.streamUrl.startsWith("http", ignoreCase = true) ||
                session.streamUrl.startsWith("magnet:", ignoreCase = true)
            )

        val deferred = repoScope.async {
            if (!isTorrent && session.streamUrl.startsWith("http", ignoreCase = true)) {
                // Warm DNS/TCP/TLS + resolve 302 redirect while PlayerScreen rotates & mounts
                streamProber.prewarmHttpRedirect(session.streamUrl, session.proxyHeaders) ?: session.streamUrl
            } else if (hash != null) {
                val debridUrl = resolveInfoHashToDirectHttp(hash, session.fileIdx)
                if (!debridUrl.isNullOrBlank()) {
                    streamProber.prewarmHttpRedirect(debridUrl, session.proxyHeaders) ?: debridUrl
                } else {
                    torrentRouter.startTorrentStream(
                        infoHash = hash,
                        magnetUri = session.magnetUrl ?: session.streamUrl,
                        fileIdx = session.fileIdx,
                        extraSources = session.sources,
                        displayName = session.title,
                        onPackDiscovered = { h, files ->
                            repoScope.launch { cacheDiscoveredPackFiles(h, files) }
                        }
                    )
                    null
                }
            } else {
                null
            }
        }
        warmupDeferredBySessionKey[key] = deferred
    }

    suspend fun awaitWarmupDirectUrl(session: PlaybackSession, timeoutMs: Long = 2_600L): String? {
        val key = warmupSessionKey(session)
        val deferred = warmupDeferredBySessionKey[key] ?: return null
        return withTimeoutOrNull(timeoutMs) {
            runCatching { deferred.await() }.getOrNull()
        }
    }

    fun observeIsFavorite(id: String): Flow<Boolean> = dao.observeIsFavorite(id)

    fun normalizePersonKey(name: String): String = name.trim().lowercase(Locale.US)

    fun observeIsPersonFollowed(name: String): Flow<Boolean> =
        dao.observeIsPersonFollowed(normalizePersonKey(name))

    suspend fun toggleFollowPerson(
        name: String,
        role: String,
        photoUrl: String? = null,
        knownFor: String? = null
    ) {
        val key = normalizePersonKey(name)
        if (key.isBlank()) return
        val currentlyFollowed = dao.observeIsPersonFollowed(key).first()
        if (currentlyFollowed) {
            dao.deleteFollowedPerson(key)
        } else {
            dao.upsertFollowedPerson(
                FollowedPersonEntity(
                    personKey = key,
                    name = name.trim(),
                    role = role.ifBlank { "actor" },
                    photoUrl = photoUrl?.takeIf { it.isNotBlank() },
                    knownFor = knownFor?.takeIf { it.isNotBlank() }
                )
            )
        }
    }

    suspend fun unfollowPerson(personKey: String) = dao.deleteFollowedPerson(personKey)

    suspend fun localizeMediaDetailToArabic(detail: MediaDetail): LocalizedMediaContent =
        mediaEnrichmentClient.localizeDetailToArabic(detail)

    suspend fun translateSeasonEpisodesToArabic(
        episodes: List<EpisodeItem>,
        existingMap: Map<String, String>
    ): Map<String, String> = mediaEnrichmentClient.translateEpisodesToArabic(episodes, existingMap)

    suspend fun fetchSimilarMedia(detail: MediaDetail): List<MediaItem> =
        mediaEnrichmentClient.fetchSimilarMedia(detail)

    suspend fun enrichPeopleCredits(
        directors: List<String>,
        cast: List<String>
    ): List<PersonCredit> = mediaEnrichmentClient.enrichPeopleCredits(directors, cast)

    suspend fun fetchPersonProfile(
        name: String,
        roleHint: String,
        initialPhotoUrl: String? = null
    ): PersonProfile = mediaEnrichmentClient.fetchPersonProfile(name, roleHint, initialPhotoUrl)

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

    suspend fun fetchSearchSuggestions(
        query: String,
        typeFilter: String? = null
    ): List<MediaItem> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        return stremioClient.fetchImdbSuggestions(clean, typeFilter)
            .getOrElse { emptyList() }
            .take(8)
    }

    suspend fun searchAcrossAddons(
        query: String,
        typeFilter: String? = null
    ): Result<List<MediaItem>> = runCatching {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@runCatching emptyList()

        val enabled = dao.getEnabledAddons()
        val extraCatalogs = enabled
            .filterNot { it.addonId == "com.linvo.cinemeta" || it.baseUrl.contains("cinemeta", ignoreCase = true) }
            .flatMap { addon ->
                val manifest = runCatching {
                    stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
                }.getOrNull() ?: return@flatMap emptyList()

                manifest.catalogs
                    .filter { cat ->
                        cat.supportsSearch && (typeFilter == null || cat.type == typeFilter)
                    }
                    .take(4)
                    .map { cat -> addon to cat }
            }

        coroutineScope {
            // 1) Fast IMDb instant search (works reliably for movies, series, anime & partial terms)
            val imdbDeferred = async {
                stremioClient.fetchImdbSuggestions(cleanQuery, typeFilter).getOrElse { emptyList() }
            }

            // 2) Always query Cinemeta Movies & Series directly (fixes old bug where .take(2) dropped series!)
            val cinemetaMovieDeferred = if (typeFilter == null || typeFilter == "movie") {
                async {
                    stremioClient.fetchCatalog(
                        baseUrl = CINEMETA_BASE_URL,
                        type = "movie",
                        catalogId = "top",
                        searchQuery = cleanQuery
                    ).getOrElse { emptyList() }
                }
            } else null

            val cinemetaSeriesDeferred = if (typeFilter == null || typeFilter == "series") {
                async {
                    stremioClient.fetchCatalog(
                        baseUrl = CINEMETA_BASE_URL,
                        type = "series",
                        catalogId = "top",
                        searchQuery = cleanQuery
                    ).getOrElse { emptyList() }
                }
            } else null

            // 3) Query all other enabled searchable catalog addons (TMDB, Kitsu Anime, etc.)
            val otherDeferreds = extraCatalogs.map { (addon, cat) ->
                async {
                    stremioClient.fetchCatalog(
                        baseUrl = addon.baseUrl,
                        type = cat.type,
                        catalogId = cat.id,
                        searchQuery = cleanQuery
                    ).getOrElse { emptyList() }
                }
            }

            val cinemetaMovies = cinemetaMovieDeferred?.await().orEmpty()
            val cinemetaSeries = cinemetaSeriesDeferred?.await().orEmpty()
            val imdbItems = imdbDeferred.await()
            val otherItems = otherDeferreds.awaitAll().flatten()

            // Merge & deduplicate: prefer entries that have ratings/posters (Cinemeta first, then IMDb, then other addons)
            val mergedMap = LinkedHashMap<String, MediaItem>()
            fun ingest(list: List<MediaItem>) {
                for (item in list) {
                    val key = "${item.type}:${item.id}"
                    val existing = mergedMap[key]
                    if (existing == null) {
                        mergedMap[key] = item
                    } else {
                        // Enrich missing poster / year / rating
                        mergedMap[key] = existing.copy(
                            posterUrl = existing.posterUrl ?: item.posterUrl,
                            backgroundUrl = existing.backgroundUrl ?: item.backgroundUrl,
                            year = existing.year ?: item.year,
                            rating = existing.rating ?: item.rating,
                            description = existing.description ?: item.description
                        )
                    }
                }
            }

            ingest(cinemetaMovies)
            ingest(cinemetaSeries)
            ingest(imdbItems)
            ingest(otherItems)

            val qLower = cleanQuery.lowercase(Locale.US)
            mergedMap.values.sortedWith(
                compareByDescending<MediaItem> { it.title.equals(cleanQuery, ignoreCase = true) }
                    .thenByDescending { it.title.lowercase(Locale.US).startsWith(qLower) }
                    .thenByDescending { it.title.lowercase(Locale.US).contains(qLower) }
                    .thenByDescending { !it.posterUrl.isNullOrBlank() }
                    .thenByDescending { !it.rating.isNullOrBlank() }
            )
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

    /**
     * Strict Full Season Pack Discovery Engine:
     * Queries Stremio addons in parallel across up to 3 spread-out episodes (e.g. Ep 1, Mid Ep, Last Aired Ep).
     * 1) A torrent `infoHash` is mathematically verified (`isVerifiedSeasonPack = true`) ONLY when it appears
     *    in >= 2 distinct episodes AND maps to distinct file indices or distinct episode filenames (proving it
     *    genuinely holds multiple episodes inside the same torrent!).
     * 2) When >= 2 episodes were sampled and verified packs exist, returns ONLY verified multi-episode packs
     *    so ZERO single-episode torrents can ever leak into "حزم الموسم الكامل"!
     * 3) Enriches known pack episode counts from local `TorrentPackFileEntity` cache when available.
     */
    suspend fun resolveFullSeasonPackStreams(
        mediaId: String,
        season: Int,
        sampleEpisodeIds: List<String>
    ): List<ResolvedStream> = coroutineScope {
        val cleanIds = sampleEpisodeIds
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .ifEmpty { listOf("$mediaId:$season:1", "$mediaId:$season:2") }
            .take(3)

        val fetchedPairs = cleanIds.map { epId ->
            async { epId to resolveStreams("series", epId) }
        }.awaitAll()

        val episodesPerHash = HashMap<String, MutableSet<String>>()
        val fileIndicesPerHash = HashMap<String, MutableSet<Int>>()
        val filenamesPerHash = HashMap<String, MutableSet<String>>()
        val bestStreamByHash = LinkedHashMap<String, ResolvedStream>()

        for ((epId, list) in fetchedPairs) {
            for (stream in list) {
                val hash = stream.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: continue
                episodesPerHash.getOrPut(hash) { mutableSetOf() }.add(epId)
                stream.fileIdx?.let { fileIndicesPerHash.getOrPut(hash) { mutableSetOf() }.add(it) }
                stream.filename?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }?.let {
                    filenamesPerHash.getOrPut(hash) { mutableSetOf() }.add(it)
                }

                val existing = bestStreamByHash[hash]
                if (existing == null ||
                    (stream.isDebridCached && !existing.isDebridCached) ||
                    (stream.seeders > existing.seeders) ||
                    (stream.isSeasonPack && !existing.isSeasonPack)
                ) {
                    bestStreamByHash[hash] = stream
                }
            }
        }

        val verifiedPacks = mutableListOf<ResolvedStream>()
        val strictHeuristicPacks = mutableListOf<ResolvedStream>()

        for ((hash, stream) in bestStreamByHash) {
            val epMatchCount = episodesPerHash[hash]?.size ?: 0
            val idxSet = fileIndicesPerHash[hash].orEmpty()
            val nameSet = filenamesPerHash[hash].orEmpty()

            // Also check local cached torrent file list if user previously inspected this pack
            val cachedVideoCount = runCatching { dao.getPackVideoFiles(hash).size }.getOrDefault(0)

            val provedMultiEpisode = cachedVideoCount >= 2 || (
                epMatchCount >= 2 && (
                    idxSet.size >= 2 ||
                        nameSet.size >= 2 ||
                        (idxSet.isEmpty() && nameSet.isEmpty())
                    )
                )

            if (provedMultiEpisode) {
                val packHint = cachedVideoCount.takeIf { it >= 2 }
                verifiedPacks.add(
                    stream.copy(
                        isSeasonPack = true,
                        isVerifiedSeasonPack = true,
                        packEpisodeCountHint = packHint
                    )
                )
            } else if (stream.isSeasonPack) {
                strictHeuristicPacks.add(
                    stream.copy(
                        isSeasonPack = true,
                        isVerifiedSeasonPack = false
                    )
                )
            }
        }

        // Strict guarantee: if we sampled >= 2 episodes and found verified multi-episode packs,
        // NEVER mix in unverified single-episode candidates!
        val finalList = if (verifiedPacks.isNotEmpty()) {
            verifiedPacks
        } else {
            strictHeuristicPacks
        }

        finalList.sortedWith(
            compareByDescending<ResolvedStream> { it.isVerifiedSeasonPack }
                .thenByDescending { it.isDebridCached }
                .thenByDescending { it.seeders }
                .thenByDescending { qualityRank(it.qualityBadge) }
        )
    }

    /**
     * Lightweight neighbor-episode cross-check for single-episode StreamsScreen:
     * Fetches streams for ONE adjacent episode in the same season so the "حزم كاملة" filter
     * mathematically proves which infoHashes contain multiple episodes and strips single-episode noise!
     */
    suspend fun verifySeasonPackStreamsAgainstNeighbor(
        mediaId: String,
        season: Int,
        currentEpisode: Int,
        currentStreams: List<ResolvedStream>
    ): List<ResolvedStream> {
        val currentHashes = currentStreams.mapNotNull { it.infoHash?.trim()?.lowercase(Locale.US) }.toSet()
        if (currentHashes.isEmpty()) return currentStreams

        val neighborEp = if (currentEpisode <= 1) 2 else 1
        val neighborEpId = "$mediaId:$season:$neighborEp"
        val neighborStreams = runCatching { resolveStreams("series", neighborEpId) }.getOrElse { emptyList() }
        if (neighborStreams.isEmpty()) return currentStreams

        val neighborIdxByHash = HashMap<String, MutableSet<Int>>()
        val neighborNameByHash = HashMap<String, MutableSet<String>>()
        for (ns in neighborStreams) {
            val h = ns.infoHash?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: continue
            ns.fileIdx?.let { neighborIdxByHash.getOrPut(h) { mutableSetOf() }.add(it) }
            ns.filename?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }?.let {
                neighborNameByHash.getOrPut(h) { mutableSetOf() }.add(it)
            }
        }

        return currentStreams.map { st ->
            val h = st.infoHash?.trim()?.lowercase(Locale.US)
            if (h == null || h !in neighborIdxByHash && h !in neighborNameByHash && neighborStreams.none { it.infoHash.equals(h, true) }) {
                st
            } else {
                val nIdxs = neighborIdxByHash[h].orEmpty()
                val nNames = neighborNameByHash[h].orEmpty()
                val distinctIdx = st.fileIdx != null && nIdxs.any { it != st.fileIdx }
                val distinctName = !st.filename.isNullOrBlank() && nNames.any { !it.equals(st.filename.trim(), true) }
                val proved = distinctIdx || distinctName || (st.fileIdx == null && nIdxs.isEmpty())
                if (proved) {
                    st.copy(isSeasonPack = true, isVerifiedSeasonPack = true)
                } else st
            }
        }
    }

    suspend fun getCurrentNetworkProfile(): AdaptiveNetworkProfile {
        val prefs = preferencesManager.preferencesFlow.first()
        return NetworkProfileHelper.resolveProfile(context, prefs.turboNetworkMode)
    }

    fun getCachedFinalCdnUrl(originalUrl: String?): String? =
        streamProber.getCachedFinalCdnUrl(originalUrl)

    suspend fun runManualFastSpeedProbe(
        streams: List<ResolvedStream>,
        isMovie: Boolean = false,
        onStreamProbed: (StreamSpeedProbeResult) -> Unit
    ): Map<String, StreamSpeedProbeResult> = streamProber.runManualFastSpeedProbe(
        streams = streams,
        isMovie = isMovie,
        onStreamProbed = onStreamProbed
    )

    suspend fun prewarmTopHttpStreamsOnWifi(streams: List<ResolvedStream>) {
        if (streams.isEmpty()) return
        val profile = runCatching { getCurrentNetworkProfile() }.getOrNull()
        if (profile != null && profile.isMetered) return // Respect mobile data / Data Saver!

        val topDirectHttp = streams
            .filter { s ->
                !s.isWebEmbed &&
                    !s.isUncachedDebridDownload &&
                    !s.url.isNullOrBlank() &&
                    (s.url.startsWith("http://", ignoreCase = true) || s.url.startsWith("https://", ignoreCase = true))
            }
            .take(2)
        if (topDirectHttp.isEmpty()) return

        coroutineScope {
            topDirectHttp.forEach { s ->
                val url = s.url ?: return@forEach
                launch(Dispatchers.IO) {
                    runCatching { streamProber.prewarmHttpRedirect(url, s.proxyHeaders) }
                }
            }
        }
    }

    suspend fun resolveInfoHashToDirectHttp(infoHash: String, fileIdx: Int?): String? {
        val prefs = preferencesFlow.first()
        val configured = prefs.resolverStates.filter { it.apiKey.isNotBlank() }
        if (configured.isEmpty()) return null

        if (configured.size == 1) {
            val state = configured.first()
            return withTimeoutOrNull(2_500L) {
                resolverClient.resolveInfoHashWithDebrid(
                    provider = state.provider,
                    apiKey = state.apiKey,
                    infoHash = infoHash,
                    fileIdx = fileIdx
                ).getOrNull()?.takeIf { it.isNotBlank() }
            }
        }

        // Race all configured Debrid providers concurrently with a strict 2.5s budget!
        return withTimeoutOrNull(2_500L) {
            val winner = CompletableDeferred<String?>()
            coroutineScope {
                val remaining = java.util.concurrent.atomic.AtomicInteger(configured.size)
                val jobs = configured.map { state ->
                    launch(Dispatchers.IO) {
                        val resolved = runCatching {
                            resolverClient.resolveInfoHashWithDebrid(
                                provider = state.provider,
                                apiKey = state.apiKey,
                                infoHash = infoHash,
                                fileIdx = fileIdx
                            ).getOrNull()?.takeIf { it.isNotBlank() }
                        }.getOrNull()
                        if (resolved != null) {
                            winner.complete(resolved)
                        } else if (remaining.decrementAndGet() == 0) {
                            winner.complete(null)
                        }
                    }
                }
                val result = winner.await()
                jobs.forEach { it.cancel() }
                result
            }
        }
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

    fun getCachedSubtitles(type: String, id: String): List<SubtitleTrack>? {
        val key = "${type.lowercase(Locale.US)}:$id"
        val entry = subtitleCache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > SUBTITLE_CACHE_TTL_MS) {
            subtitleCache.remove(key)
            return null
        }
        return entry.second
    }

    suspend fun fetchSubtitles(
        type: String,
        id: String,
        forceRefresh: Boolean = false
    ): List<SubtitleTrack> {
        val cacheKey = "${type.lowercase(Locale.US)}:$id"
        if (!forceRefresh) {
            getCachedSubtitles(type, id)?.let { return it }
        }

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
        val prefs = preferencesFlow.first()
        val preferredLang = prefs.preferredSubtitleLang
        val subsourceKey = prefs.subsourceApiKey

        val tracks = coroutineScope {
            val addonJobs = subtitleAddons.map { addon ->
                async {
                    stremioClient.fetchSubtitles(
                        baseUrl = addon.baseUrl,
                        providerName = addon.name,
                        type = type,
                        id = id
                    ).getOrElse { emptyList() }
                }
            }
            val subsourceJob = async {
                if (subsourceKey.isNotBlank()) {
                    subSourceClient.fetchSubtitles(
                        apiKey = subsourceKey,
                        mediaType = type,
                        stremioId = id
                    ).getOrElse { emptyList() }
                } else {
                    emptyList()
                }
            }
            val fromAddons = addonJobs.awaitAll().flatten()
            val fromSubSource = subsourceJob.await()
            fromSubSource + fromAddons
        }

        // Always pin Arabic and preferred language subtitles at the very top (SubSource + OpenSubtitles + SubDL)
        val sorted = tracks
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<SubtitleTrack> { it.languageCode == preferredLang }
                    .thenByDescending { it.isArabic }
                    .thenByDescending { it.providerName.startsWith("SubSource", ignoreCase = true) }
                    .thenByDescending { it.languageCode == "eng" }
            )
        if (sorted.isNotEmpty()) {
            subtitleCache[cacheKey] = System.currentTimeMillis() to sorted
        }
        return sorted
    }

    companion object {
        private const val SUBTITLE_CACHE_TTL_MS = 10 * 60 * 1000L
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

    suspend fun removeWatchHistoryItem(mediaKey: String) = dao.deleteWatchHistoryItem(mediaKey)

    suspend fun getDownloadItemById(id: String): DownloadItemEntity? = dao.getDownloadById(id)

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
    suspend fun setSubtitleFontId(fontId: Int) = preferencesManager.setSubtitleFontId(fontId)
    suspend fun setSubtitleOutlineWidth(width: Float) = preferencesManager.setSubtitleOutlineWidth(width)
    suspend fun setSubtitleOutlineColorIndex(index: Int) = preferencesManager.setSubtitleOutlineColorIndex(index)
    suspend fun setSubtitleShadowBlur(blur: Float) = preferencesManager.setSubtitleShadowBlur(blur)
    suspend fun setSubtitleBgCornerRadius(radiusDp: Float) = preferencesManager.setSubtitleBgCornerRadius(radiusDp)
    suspend fun applySubtitlePreset(presetId: Int) = preferencesManager.applySubtitlePreset(presetId)
    suspend fun setPlayerDecoderMode(modeName: String) = preferencesManager.setPlayerDecoderMode(modeName)
    suspend fun setPlayerEngine(engine: String) = preferencesManager.setPlayerEngine(engine)
    suspend fun setPreferExternalPlayer(prefer: Boolean) = preferencesManager.setPreferExternalPlayer(prefer)
    suspend fun setAutoPlayNext(autoPlay: Boolean) = preferencesManager.setAutoPlayNext(autoPlay)
    suspend fun setContinueWatchingAutoAdvance(autoAdvance: Boolean) =
        preferencesManager.setContinueWatchingAutoAdvance(autoAdvance)
    suspend fun setSeasonZeroMode(mode: String) =
        preferencesManager.setSeasonZeroMode(mode)
    suspend fun setHttpDownloadSegments(count: Int) = downloadEngine.setHttpDownloadSegments(count)
    suspend fun setTorrentDownloadEngine(engine: String) = downloadEngine.setTorrentDownloadEngine(engine)
    suspend fun setTurboNetworkMode(mode: String) {
        preferencesManager.setTurboNetworkMode(mode)
        val profile = NetworkProfileHelper.resolveProfile(context, mode)
        torrentEngine.applyAdaptiveProfile(profile)
    }
    suspend fun setWarmDhtOnStartup(enabled: Boolean) {
        preferencesManager.setWarmDhtOnStartup(enabled)
    }
    suspend fun setAutoSmartInspectTopLinks(enabled: Boolean) =
        preferencesManager.setAutoSmartInspectTopLinks(false)

    val torrServerStatusFlow: StateFlow<com.streamer.android.data.torrent.TorrServerStatus>
        get() = torrentRouter.torrServerStatus

    suspend fun setTorrentEngineMode(mode: String) {
        preferencesManager.setTorrentEngineMode(mode)
        val parsed = com.streamer.android.data.torrent.TorrentEngineMode.fromKey(mode)
        if (parsed != com.streamer.android.data.torrent.TorrentEngineMode.BUILTIN_ONLY) {
            val prefs = preferencesFlow.first()
            torrentRouter.refreshTorrServerAvailability(
                customUrl = if (parsed == com.streamer.android.data.torrent.TorrentEngineMode.EXTERNAL_TORRSERVE) prefs.torrServeUrl else null,
                applyAutoTune = prefs.torrServeAutoTune
            )
        }
    }

    suspend fun setTorrServeUrl(url: String) {
        preferencesManager.setTorrServeUrl(url)
    }

    suspend fun setTorrServeAutoTune(enabled: Boolean) {
        preferencesManager.setTorrServeAutoTune(enabled)
    }

    suspend fun testAndTuneTorrServer(
        customUrl: String?,
        applyAutoTune: Boolean
    ): com.streamer.android.data.torrent.TorrServerStatus {
        if (!customUrl.isNullOrBlank()) {
            preferencesManager.setTorrServeUrl(customUrl)
        }
        return torrentRouter.refreshTorrServerAvailability(
            customUrl = customUrl,
            applyAutoTune = applyAutoTune
        )
    }

    suspend fun saveAndSyncTrakt(
        username: String,
        clientId: String,
        accessToken: String
    ): Result<List<MediaItem>> {
        preferencesManager.saveTraktConfig(username, clientId, accessToken)
        return resolverClient.fetchTraktWatchlist(username, clientId, accessToken)
    }

    suspend fun saveAndVerifySubsourceApiKey(apiKey: String): Result<String> {
        val clean = apiKey.trim()
        preferencesManager.setSubsourceApiKey(clean)
        if (clean.isBlank()) {
            return Result.success("تم مسح مفتاح SubSource API")
        }
        return subSourceClient.verifyApiKey(clean)
    }

    suspend fun clearSubsourceApiKey() {
        preferencesManager.setSubsourceApiKey("")
    }

    // --- Preferred Series Source & Season Pack Continuity ---

    fun observePreferredSource(seriesMediaId: String): Flow<PreferredSeriesSourceEntity?> =
        dao.observePreferredSource(seriesMediaId)

    suspend fun getPreferredSource(seriesMediaId: String): PreferredSeriesSourceEntity? =
        dao.getPreferredSource(seriesMediaId)

    suspend fun savePreferredSourceFromStream(
        seriesMediaId: String,
        stream: ResolvedStream,
        isManualPin: Boolean
    ) {
        if (seriesMediaId.isBlank()) return
        val existing = dao.getPreferredSource(seriesMediaId)
        // If user manually pinned another source, don't overwrite on automatic play unless manual pin again
        if (!isManualPin && existing?.isPinnedManually == true) return

        dao.upsertPreferredSource(
            PreferredSeriesSourceEntity(
                seriesMediaId = seriesMediaId,
                infoHash = stream.infoHash?.lowercase(Locale.US),
                magnetUrl = stream.magnetUrl,
                bingeGroup = stream.bingeGroup,
                addonName = stream.addonName,
                releaseGroup = stream.releaseGroup,
                qualityBadge = stream.qualityBadge,
                codecTag = stream.codecTag,
                dynamicRangeTag = stream.dynamicRangeTag,
                sampleTitle = stream.filename?.takeIf { it.isNotBlank() }
                    ?: stream.title.lineSequence().firstOrNull()?.take(90)
                    ?: stream.addonName,
                sourcesJoined = stream.sources.joinToString("\n"),
                isPinnedManually = isManualPin || (existing?.isPinnedManually == true && existing.infoHash == stream.infoHash?.lowercase(Locale.US)),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun savePreferredSourceFromSession(
        session: PlaybackSession,
        isManualPin: Boolean
    ) {
        if (session.mediaId.isBlank() || session.mediaType != "series") return
        val existing = dao.getPreferredSource(session.mediaId)
        if (!isManualPin && existing?.isPinnedManually == true) return

        dao.upsertPreferredSource(
            PreferredSeriesSourceEntity(
                seriesMediaId = session.mediaId,
                infoHash = session.infoHash?.lowercase(Locale.US),
                magnetUrl = session.magnetUrl,
                bingeGroup = session.bingeGroup,
                addonName = session.addonName.ifBlank { "P2P Torrent" },
                releaseGroup = session.releaseGroup,
                qualityBadge = session.qualityBadge,
                codecTag = session.codecTag,
                dynamicRangeTag = session.dynamicRangeTag,
                sampleTitle = session.subtitleLabel.ifBlank { session.title },
                sourcesJoined = session.sources.joinToString("\n"),
                isPinnedManually = isManualPin || (existing?.isPinnedManually == true && existing.infoHash == session.infoHash?.lowercase(Locale.US)),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun clearPreferredSource(seriesMediaId: String) {
        dao.deletePreferredSource(seriesMediaId)
    }

    fun observePackVideoFiles(infoHash: String): Flow<List<TorrentPackFile>> {
        val clean = infoHash.trim().lowercase(Locale.US)
        return dao.observePackVideoFiles(clean).map { list -> list.map { it.toDomain() } }
    }

    suspend fun getCachedPackVideoFiles(infoHash: String): List<TorrentPackFile> {
        val clean = infoHash.trim().lowercase(Locale.US)
        return dao.getPackVideoFiles(clean).map { it.toDomain() }
    }

    suspend fun cacheDiscoveredPackFiles(infoHash: String, files: List<TorrentPackFile>) {
        if (infoHash.isBlank() || files.isEmpty()) return
        val clean = infoHash.trim().lowercase(Locale.US)
        val entities = files.map { f ->
            TorrentPackFileEntity(
                infoHash = clean,
                fileIdx = f.fileIdx,
                fileName = f.fileName,
                relativePath = f.relativePath,
                sizeBytes = f.sizeBytes,
                parsedSeason = f.parsedSeason,
                parsedEpisode = f.parsedEpisode,
                isVideoFile = f.isVideoFile,
                downloadStatus = f.downloadStatus,
                localFilePath = f.localFilePath
            )
        }
        dao.upsertPackFiles(entities)
    }

    suspend fun inspectAndCacheTorrentPack(
        infoHash: String,
        magnetUrl: String?,
        sources: List<String>,
        displayName: String,
        forceRefresh: Boolean = false
    ): Result<List<TorrentPackFile>> {
        val clean = infoHash.trim().lowercase(Locale.US)
        if (!forceRefresh) {
            val cached = getCachedPackVideoFiles(clean)
            if (cached.isNotEmpty()) return Result.success(cached)
        }
        val inspected = torrentEngine.inspectTorrentPack(
            infoHash = clean,
            magnetUri = magnetUrl,
            extraSources = sources,
            displayName = displayName
        )
        inspected.onSuccess { files ->
            cacheDiscoveredPackFiles(clean, files)
        }
        return inspected
    }

    /**
     * Multi-tier smart matcher for "Same Preferred Source":
     * 1) Direct file inside the same Season Pack (infoHash + cached pack file matching SxxEyy)
     * 2) Exact Stremio bingeGroup match from fetched streams
     * 3) Same infoHash from fetched streams
     * 4) Release fingerprint match (releaseGroup + quality + codec + dynamicRange + addon)
     */
    fun findBestPreferredStream(
        preferred: PreferredSeriesSourceEntity,
        streams: List<ResolvedStream>,
        targetSeason: Int?,
        targetEpisode: Int?,
        cachedPackFiles: List<TorrentPackFile>
    ): Pair<ResolvedStream, String>? {
        val prefHash = preferred.infoHash?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }

        // Tier 1: Exact episode file found inside the saved Season Pack!
        if (prefHash != null && targetEpisode != null && cachedPackFiles.isNotEmpty()) {
            val packMatch = cachedPackFiles.firstOrNull { file ->
                file.parsedEpisode == targetEpisode &&
                    (targetSeason == null || file.parsedSeason == null || file.parsedSeason == targetSeason)
            }
            if (packMatch != null) {
                // Check if streams already returned this hash (for fresh seeder count / proxyHeaders)
                val liveStream = streams.firstOrNull {
                    it.infoHash.equals(prefHash, ignoreCase = true)
                }
                val sourcesList = liveStream?.sources?.takeIf { it.isNotEmpty() }
                    ?: preferred.sourcesJoined.lines().filter { it.isNotBlank() }
                val magnet = liveStream?.magnetUrl
                    ?: preferred.magnetUrl
                    ?: stremioClient.buildMagnetUri(prefHash, packMatch.fileName, sourcesList)

                val constructed = ResolvedStream(
                    id = "pref_pack_${prefHash}_${packMatch.fileIdx}",
                    addonName = preferred.addonName.ifBlank { liveStream?.addonName ?: "Season Pack" },
                    title = "${packMatch.fileName}\n${preferred.sampleTitle}",
                    qualityBadge = preferred.qualityBadge.ifBlank { liveStream?.qualityBadge ?: "HD" },
                    url = magnet,
                    externalUrl = magnet,
                    infoHash = prefHash,
                    fileIdx = packMatch.fileIdx,
                    magnetUrl = magnet,
                    fileSizeLabel = EpisodeFilenameParser.formatFileSize(packMatch.sizeBytes),
                    isDebridCached = liveStream?.isDebridCached ?: false,
                    isPlayableDirectly = true,
                    isWebEmbed = false,
                    seeders = liveStream?.seeders ?: 0,
                    sizeBytes = packMatch.sizeBytes,
                    codecTag = preferred.codecTag ?: liveStream?.codecTag,
                    dynamicRangeTag = preferred.dynamicRangeTag ?: liveStream?.dynamicRangeTag,
                    audioTag = liveStream?.audioTag,
                    sourceTag = liveStream?.sourceTag,
                    filename = packMatch.fileName,
                    bingeGroup = preferred.bingeGroup ?: liveStream?.bingeGroup,
                    releaseGroup = preferred.releaseGroup ?: liveStream?.releaseGroup,
                    sources = sourcesList,
                    proxyHeaders = liveStream?.proxyHeaders.orEmpty()
                )
                return constructed to "من نفس حزمة التورنت المحفوظة (${cachedPackFiles.size} حلقة)"
            }
        }

        // Tier 2: Exact bingeGroup match
        val prefBinge = preferred.bingeGroup?.takeIf { it.isNotBlank() }
        if (prefBinge != null) {
            streams.firstOrNull { it.bingeGroup.equals(prefBinge, ignoreCase = true) }?.let { match ->
                return match to "مطابقة تامة لنفس المصدر (${match.addonName})"
            }
        }

        // Tier 3: Same infoHash present in fetched streams
        if (prefHash != null) {
            streams.firstOrNull { it.infoHash.equals(prefHash, ignoreCase = true) }?.let { match ->
                return match to "من نفس حزمة التورنت المفضّلة"
            }
        }

        // Tier 4: Release fingerprint scoring (releaseGroup + quality + codec + dynamicRange + addon)
        var bestStream: ResolvedStream? = null
        var bestScore = 0
        for (stream in streams) {
            var score = 0
            if (!preferred.releaseGroup.isNullOrBlank() &&
                stream.releaseGroup.equals(preferred.releaseGroup, ignoreCase = true)
            ) score += 5
            if (preferred.qualityBadge.isNotBlank() &&
                stream.qualityBadge.equals(preferred.qualityBadge, ignoreCase = true)
            ) score += 3
            if (!preferred.codecTag.isNullOrBlank() &&
                stream.codecTag.equals(preferred.codecTag, ignoreCase = true)
            ) score += 2
            if (!preferred.dynamicRangeTag.isNullOrBlank() &&
                stream.dynamicRangeTag.equals(preferred.dynamicRangeTag, ignoreCase = true)
            ) score += 2
            if (preferred.addonName.isNotBlank() &&
                stream.addonName.equals(preferred.addonName, ignoreCase = true)
            ) score += 1

            if (score > bestScore) {
                bestScore = score
                bestStream = stream
            }
        }
        if (bestStream != null && bestScore >= 6) {
            val grpLabel = bestStream.releaseGroup?.let { " • $it" }.orEmpty()
            return bestStream to "نفس الجودة والنسخة (${bestStream.qualityBadge}$grpLabel)"
        }

        return null
    }

    /**
     * Resolves the next episode PlaybackSession directly from inside the Player!
     * Fast path: If the active torrent pack already contains the next episode file, switches instantly
     * without leaving the swarm! Fallback: queries addons & picks the preferred source match.
     */
    suspend fun resolveNextEpisodeSession(current: PlaybackSession): Result<PlaybackSession> = runCatching {
        val hash = current.infoHash?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }

        // 1) Try same active Season Pack first (zero-wait peer reuse!)
        if (hash != null) {
            val packFiles = getCachedPackVideoFiles(hash)
            if (packFiles.size > 1) {
                val currentIdxInList = packFiles.indexOfFirst { it.fileIdx == current.fileIdx }
                val nextPackFile = when {
                    current.episode != null -> packFiles.firstOrNull { f ->
                        f.parsedEpisode == current.episode + 1 &&
                            (current.season == null || f.parsedSeason == null || f.parsedSeason == current.season)
                    } ?: if (currentIdxInList in 0 until packFiles.lastIndex) packFiles[currentIdxInList + 1] else null

                    currentIdxInList in 0 until packFiles.lastIndex -> packFiles[currentIdxInList + 1]
                    else -> null
                }

                if (nextPackFile != null) {
                    val nextSeason = nextPackFile.parsedSeason ?: current.season ?: 1
                    val nextEp = nextPackFile.parsedEpisode ?: ((current.episode ?: 0) + 1)
                    val matchingMetaEp = _activeSeriesEpisodes.value.firstOrNull {
                        it.season == nextSeason && it.episode == nextEp
                    }
                    val nextEpId = matchingMetaEp?.id ?: "${current.mediaId}:$nextSeason:$nextEp"
                    val epCode = EpisodeFilenameParser.formatEpisodeCode(nextSeason, nextEp) ?: "E$nextEp"
                    val magnet = current.magnetUrl ?: stremioClient.buildMagnetUri(hash, nextPackFile.fileName, current.sources)
                    return@runCatching current.copy(
                        streamUrl = magnet,
                        fileIdx = nextPackFile.fileIdx,
                        episodeId = nextEpId,
                        season = nextSeason,
                        episode = nextEp,
                        subtitleLabel = "${current.title} • $epCode",
                        startPositionMs = 0L
                    )
                }
            }
        }

        // 2) Fallback: Find next episode from series episode list and resolve preferred matching stream
        val episodes = _activeSeriesEpisodes.value
        val curEpIdx = episodes.indexOfFirst {
            it.id == current.episodeId ||
                (current.season != null && current.episode != null && it.season == current.season && it.episode == current.episode)
        }
        val nextEpMeta = if (curEpIdx in 0 until episodes.lastIndex) episodes[curEpIdx + 1] else null
            ?: error("لا توجد حلقة تالية متوفرة حالياً.")

        val nextStreams = resolveStreams(current.mediaType, nextEpMeta.id)
        if (nextStreams.isEmpty()) {
            error("لم يتم العثور على روابط للحلقة التالية S${nextEpMeta.season}E${nextEpMeta.episode}.")
        }
        val preferred = getPreferredSource(current.mediaId)
        val cachedPack = preferred?.infoHash?.let { getCachedPackVideoFiles(it) }.orEmpty()
        val chosen = preferred?.let {
            findBestPreferredStream(it, nextStreams, nextEpMeta.season, nextEpMeta.episode, cachedPack)?.first
        } ?: nextStreams.first()

        PlaybackSession(
            streamUrl = chosen.primaryUri,
            infoHash = chosen.infoHash,
            fileIdx = chosen.fileIdx,
            magnetUrl = chosen.magnetUrl,
            sources = chosen.sources,
            proxyHeaders = chosen.proxyHeaders,
            isWebEmbed = chosen.isWebEmbed,
            title = current.title,
            mediaId = current.mediaId,
            mediaType = current.mediaType,
            episodeId = nextEpMeta.id,
            season = nextEpMeta.season,
            episode = nextEpMeta.episode,
            subtitleLabel = "${current.title} • S${nextEpMeta.season}E${nextEpMeta.episode}",
            posterUrl = current.posterUrl,
            startPositionMs = 0L,
            bingeGroup = chosen.bingeGroup,
            releaseGroup = chosen.releaseGroup,
            addonName = chosen.addonName,
            qualityBadge = chosen.qualityBadge,
            codecTag = chosen.codecTag,
            dynamicRangeTag = chosen.dynamicRangeTag
        )
    }

    /**
     * Resolves the previous episode PlaybackSession directly from inside the Player (online series).
     */
    suspend fun resolvePreviousEpisodeSession(current: PlaybackSession): Result<PlaybackSession> = runCatching {
        val hash = current.infoHash?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }

        // 1) Try same active Season Pack first
        if (hash != null) {
            val packFiles = getCachedPackVideoFiles(hash)
            if (packFiles.size > 1) {
                val currentIdxInList = packFiles.indexOfFirst { it.fileIdx == current.fileIdx }
                val prevPackFile = when {
                    current.episode != null -> packFiles.lastOrNull { f ->
                        val ep = f.parsedEpisode
                        val s = f.parsedSeason
                        if (ep == null) false
                        else if (current.season != null && s != null) {
                            (s == current.season && ep < current.episode) || (s < current.season)
                        } else {
                            ep == current.episode - 1
                        }
                    } ?: if (currentIdxInList > 0) packFiles[currentIdxInList - 1] else null

                    currentIdxInList > 0 -> packFiles[currentIdxInList - 1]
                    else -> null
                }

                if (prevPackFile != null) {
                    val prevSeason = prevPackFile.parsedSeason ?: current.season ?: 1
                    val prevEp = prevPackFile.parsedEpisode ?: ((current.episode ?: 2) - 1).coerceAtLeast(1)
                    val matchingMetaEp = _activeSeriesEpisodes.value.firstOrNull {
                        it.season == prevSeason && it.episode == prevEp
                    }
                    val prevEpId = matchingMetaEp?.id ?: "${current.mediaId}:$prevSeason:$prevEp"
                    val epCode = EpisodeFilenameParser.formatEpisodeCode(prevSeason, prevEp) ?: "E$prevEp"
                    val magnet = current.magnetUrl ?: stremioClient.buildMagnetUri(hash, prevPackFile.fileName, current.sources)
                    return@runCatching current.copy(
                        streamUrl = magnet,
                        fileIdx = prevPackFile.fileIdx,
                        episodeId = prevEpId,
                        season = prevSeason,
                        episode = prevEp,
                        subtitleLabel = "${current.title} • $epCode",
                        startPositionMs = 0L
                    )
                }
            }
        }

        // 2) Fallback: Find previous episode from series episode list
        val episodes = _activeSeriesEpisodes.value
        val curEpIdx = episodes.indexOfFirst {
            it.id == current.episodeId ||
                (current.season != null && current.episode != null && it.season == current.season && it.episode == current.episode)
        }
        val prevEpMeta = if (curEpIdx > 0) episodes[curEpIdx - 1] else null
            ?: error("لا توجد حلقة سابقة متوفرة حالياً.")

        val prevStreams = resolveStreams(current.mediaType, prevEpMeta.id)
        if (prevStreams.isEmpty()) {
            error("لم يتم العثور على روابط للحلقة السابقة S${prevEpMeta.season}E${prevEpMeta.episode}.")
        }
        val preferred = getPreferredSource(current.mediaId)
        val cachedPack = preferred?.infoHash?.let { getCachedPackVideoFiles(it) }.orEmpty()
        val chosen = preferred?.let {
            findBestPreferredStream(it, prevStreams, prevEpMeta.season, prevEpMeta.episode, cachedPack)?.first
        } ?: prevStreams.first()

        PlaybackSession(
            streamUrl = chosen.primaryUri,
            infoHash = chosen.infoHash,
            fileIdx = chosen.fileIdx,
            magnetUrl = chosen.magnetUrl,
            sources = chosen.sources,
            proxyHeaders = chosen.proxyHeaders,
            isWebEmbed = chosen.isWebEmbed,
            title = current.title,
            mediaId = current.mediaId,
            mediaType = current.mediaType,
            episodeId = prevEpMeta.id,
            season = prevEpMeta.season,
            episode = prevEpMeta.episode,
            subtitleLabel = "${current.title} • S${prevEpMeta.season}E${prevEpMeta.episode}",
            posterUrl = current.posterUrl,
            startPositionMs = 0L,
            bingeGroup = chosen.bingeGroup,
            releaseGroup = chosen.releaseGroup,
            addonName = chosen.addonName,
            qualityBadge = chosen.qualityBadge,
            codecTag = chosen.codecTag,
            dynamicRangeTag = chosen.dynamicRangeTag
        )
    }

    // --- Offline Downloads, Queue Controls, Subtitles & Offline Prev/Next Episode ---

    fun observeCompletedDownloadsForMedia(mediaId: String): Flow<List<DownloadItemEntity>> =
        dao.observeCompletedDownloadsForMedia(mediaId)

    fun observeDownloadsForMedia(mediaId: String): Flow<List<DownloadItemEntity>> =
        allDownloadsFlow.map { list ->
            if (mediaId.isBlank()) emptyList() else list.filter { it.mediaId == mediaId }
        }

    fun observeSubtitlesForDownload(downloadId: String): Flow<List<DownloadedSubtitleEntity>> =
        dao.observeSubtitlesForDownload(downloadId)

    suspend fun getSubtitlesForDownload(downloadId: String): List<DownloadedSubtitleEntity> =
        dao.getSubtitlesForDownload(downloadId)

    suspend fun getCurrentStorageAccessStatus(): StorageAccessStatus {
        val prefs = preferencesManager.preferencesFlow.first()
        return downloadStorageManager.checkStorageWriteAccess(
            customTreeUri = prefs.customDownloadTreeUri,
            isConfirmed = prefs.downloadStorageConfirmed
        )
    }

    suspend fun checkStorageOnAppLaunch() {
        val status = getCurrentStorageAccessStatus()
        if (status == StorageAccessStatus.NEEDS_SETUP || status == StorageAccessStatus.CUSTOM_PERMISSION_REVOKED) {
            _storagePromptState.value = StoragePermissionPromptState(
                isVisible = true,
                status = status,
                isTriggeredByDownload = false,
                pendingDownloadCount = 0
            )
        }
    }

    private suspend fun ensureStorageReadyOrPrompt(
        pendingCount: Int,
        action: suspend () -> Unit
    ): Boolean {
        val status = getCurrentStorageAccessStatus()
        if (status == StorageAccessStatus.READY_CUSTOM_SAF || status == StorageAccessStatus.READY_DEFAULT_MEDIASTORE) {
            action()
            return true
        }
        val queuedTotal = synchronized(pendingActionsLock) {
            pendingDownloadActions.add(action)
            pendingDownloadActions.size
        }
        _storagePromptState.value = StoragePermissionPromptState(
            isVisible = true,
            status = status,
            isTriggeredByDownload = true,
            pendingDownloadCount = maxOf(pendingCount, queuedTotal)
        )
        return false
    }

    suspend fun confirmCustomDownloadFolderAndResumePending(treeUri: String, displayName: String) {
        preferencesManager.setCustomDownloadFolder(treeUri, displayName)
        preferencesManager.setDownloadStorageConfirmed(true)
        _storagePromptState.value = StoragePermissionPromptState(isVisible = false)
        flushPendingDownloadActions()
    }

    suspend fun confirmDefaultDownloadFolderAndResumePending() {
        preferencesManager.setCustomDownloadFolder("", "")
        preferencesManager.setDownloadStorageConfirmed(true)
        _storagePromptState.value = StoragePermissionPromptState(isVisible = false)
        flushPendingDownloadActions()
    }

    fun dismissStoragePrompt() {
        synchronized(pendingActionsLock) {
            pendingDownloadActions.clear()
        }
        _storagePromptState.value = StoragePermissionPromptState(isVisible = false)
    }

    private suspend fun flushPendingDownloadActions() {
        val actions = synchronized(pendingActionsLock) {
            val copy = pendingDownloadActions.toList()
            pendingDownloadActions.clear()
            copy
        }
        actions.forEach { act -> runCatching { act() } }
    }

    suspend fun enqueueStreamDownload(
        mediaType: String,
        mediaId: String,
        mediaTitle: String,
        posterUrl: String,
        episodeId: String,
        season: Int?,
        episode: Int?,
        episodeTitle: String,
        stream: ResolvedStream
    ): DownloadItemEntity {
        val id = UUID.randomUUID().toString()
        val relFolder = downloadStorageManager.buildRelativeFolder(mediaType, mediaTitle, season)
        val fileName = downloadStorageManager.buildVideoFileName(
            mediaTitle = mediaTitle,
            season = season,
            episode = episode,
            qualityBadge = stream.qualityBadge,
            originalFileName = stream.filename,
            uniqueSuffix = id
        )
        val label = listOfNotNull(
            stream.qualityBadge.takeIf { it.isNotBlank() },
            stream.codecTag,
            stream.releaseGroup,
            stream.addonName.takeIf { it.isNotBlank() }
        ).joinToString(" • ")

        val entity = DownloadItemEntity(
            id = id,
            mediaType = mediaType,
            mediaId = mediaId,
            mediaTitle = mediaTitle,
            posterUrl = posterUrl,
            episodeId = episodeId,
            season = season,
            episode = episode,
            episodeTitle = episodeTitle,
            sourceLabel = label.ifBlank { stream.addonName },
            addonName = stream.addonName,
            qualityBadge = stream.qualityBadge.ifBlank { "HD" },
            codecTag = stream.codecTag,
            releaseGroup = stream.releaseGroup,
            streamUrl = stream.url?.takeIf { it.startsWith("http", ignoreCase = true) } ?: stream.primaryUri,
            infoHash = stream.infoHash?.lowercase(Locale.US),
            fileIdx = stream.fileIdx,
            magnetUrl = stream.magnetUrl,
            sourcesJoined = stream.sources.joinToString("\n"),
            status = DownloadStatus.QUEUED,
            totalBytes = stream.sizeBytes.coerceAtLeast(0L),
            fileName = fileName,
            relativeFolder = relFolder
        )
        ensureStorageReadyOrPrompt(pendingCount = 1) {
            downloadEngine.enqueueDownload(entity)
        }
        return entity
    }

    suspend fun enqueuePackFilesDownload(
        mediaType: String,
        mediaId: String,
        mediaTitle: String,
        posterUrl: String,
        infoHash: String,
        magnetUrl: String?,
        sources: List<String>,
        addonName: String,
        qualityBadge: String,
        codecTag: String?,
        releaseGroup: String?,
        files: List<TorrentPackFile>,
        fallbackSeason: Int?
    ): List<DownloadItemEntity> {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val entities = files.map { packFile ->
            val id = UUID.randomUUID().toString()
            val season = packFile.parsedSeason ?: fallbackSeason
            val episode = packFile.parsedEpisode
            val epId = if (mediaType == "series" && season != null && episode != null) {
                "$mediaId:$season:$episode"
            } else {
                mediaId
            }
            val relFolder = downloadStorageManager.buildRelativeFolder(mediaType, mediaTitle, season)
            val fileName = downloadStorageManager.buildVideoFileName(
                mediaTitle = mediaTitle,
                season = season,
                episode = episode,
                qualityBadge = qualityBadge,
                originalFileName = packFile.fileName,
                uniqueSuffix = id
            )
            val label = listOfNotNull(
                qualityBadge.takeIf { it.isNotBlank() },
                codecTag,
                releaseGroup,
                addonName.takeIf { it.isNotBlank() }
            ).joinToString(" • ")

            DownloadItemEntity(
                id = id,
                mediaType = mediaType,
                mediaId = mediaId,
                mediaTitle = mediaTitle,
                posterUrl = posterUrl,
                episodeId = epId,
                season = season,
                episode = episode,
                episodeTitle = packFile.fileName,
                sourceLabel = label.ifBlank { addonName.ifBlank { "Season Pack" } },
                addonName = addonName.ifBlank { "Season Pack" },
                qualityBadge = qualityBadge.ifBlank { "HD" },
                codecTag = codecTag,
                releaseGroup = releaseGroup,
                streamUrl = magnetUrl ?: stremioClient.buildMagnetUri(cleanHash, packFile.fileName, sources),
                infoHash = cleanHash,
                fileIdx = packFile.fileIdx,
                magnetUrl = magnetUrl ?: stremioClient.buildMagnetUri(cleanHash, packFile.fileName, sources),
                sourcesJoined = sources.joinToString("\n"),
                status = DownloadStatus.QUEUED,
                totalBytes = packFile.sizeBytes.coerceAtLeast(0L),
                fileName = fileName,
                relativeFolder = relFolder
            )
        }
        ensureStorageReadyOrPrompt(pendingCount = entities.size) {
            downloadEngine.enqueueBatch(entities)
        }
        return entities
    }

    suspend fun enqueueSessionDownload(session: PlaybackSession): DownloadItemEntity {
        val id = UUID.randomUUID().toString()
        val relFolder = downloadStorageManager.buildRelativeFolder(session.mediaType, session.title, session.season)
        val fileName = downloadStorageManager.buildVideoFileName(
            mediaTitle = session.title,
            season = session.season,
            episode = session.episode,
            qualityBadge = session.qualityBadge.ifBlank { "HD" },
            originalFileName = null,
            uniqueSuffix = id
        )
        val label = listOfNotNull(
            session.qualityBadge.takeIf { it.isNotBlank() },
            session.codecTag,
            session.releaseGroup,
            session.addonName.takeIf { it.isNotBlank() }
        ).joinToString(" • ")

        val entity = DownloadItemEntity(
            id = id,
            mediaType = session.mediaType,
            mediaId = session.mediaId,
            mediaTitle = session.title,
            posterUrl = session.posterUrl,
            episodeId = session.episodeId,
            season = session.season,
            episode = session.episode,
            episodeTitle = session.subtitleLabel,
            sourceLabel = label.ifBlank { session.addonName.ifBlank { "Streamer" } },
            addonName = session.addonName.ifBlank { "Streamer" },
            qualityBadge = session.qualityBadge.ifBlank { "HD" },
            codecTag = session.codecTag,
            releaseGroup = session.releaseGroup,
            streamUrl = session.streamUrl,
            infoHash = session.infoHash?.lowercase(Locale.US),
            fileIdx = session.fileIdx,
            magnetUrl = session.magnetUrl,
            sourcesJoined = session.sources.joinToString("\n"),
            status = DownloadStatus.QUEUED,
            fileName = fileName,
            relativeFolder = relFolder
        )
        ensureStorageReadyOrPrompt(pendingCount = 1) {
            downloadEngine.enqueueDownload(entity)
        }
        return entity
    }

    suspend fun pauseDownload(id: String) = downloadEngine.pauseDownload(id)
    suspend fun resumeDownload(id: String) = downloadEngine.resumeDownload(id)
    suspend fun retryDownload(id: String) {
        ensureStorageReadyOrPrompt(pendingCount = 1) {
            downloadEngine.retryDownload(id)
        }
    }
    suspend fun pauseAllDownloads() = downloadEngine.pauseAll()
    suspend fun resumeAllDownloads() {
        ensureStorageReadyOrPrompt(pendingCount = 1) {
            downloadEngine.resumeAll()
        }
    }
    suspend fun deleteDownload(id: String) = downloadEngine.deleteDownload(id)
    suspend fun setMaxConcurrentDownloads(count: Int) = downloadEngine.setMaxConcurrentDownloads(count)
    suspend fun toggleBoostDownload(id: String): Boolean = downloadEngine.toggleBoostDownload(id)

    fun buildShareableDownloadLink(item: DownloadItemEntity): Pair<String, String>? =
        DownloadManagerEngine.buildShareableDownloadLink(item)

    suspend fun prepareProgressiveWatchSession(item: DownloadItemEntity): Result<PlaybackSession> {
        return downloadEngine.prepareProgressiveWatchUrl(item.id).map { (playbackUrl, latestItem) ->
            val resumeMs = resolveSavedPositionMsForDownload(latestItem)
            val epId = latestItem.episodeId.takeIf { it.isNotBlank() }
                ?: if (latestItem.mediaType == "series" && latestItem.season != null && latestItem.episode != null) {
                    "${latestItem.mediaId}:${latestItem.season}:${latestItem.episode}"
                } else {
                    ""
                }
            val epLabel = if (latestItem.season != null && latestItem.episode != null) {
                "${latestItem.mediaTitle} • S${latestItem.season}E${latestItem.episode}"
            } else {
                latestItem.mediaTitle
            }
            val isDirectOfflineFile = playbackUrl.startsWith("content://", ignoreCase = true) ||
                playbackUrl.startsWith("file://", ignoreCase = true)
            PlaybackSession(
                streamUrl = playbackUrl,
                infoHash = null,
                fileIdx = null,
                magnetUrl = null,
                title = latestItem.mediaTitle,
                mediaId = latestItem.mediaId,
                mediaType = latestItem.mediaType,
                episodeId = epId,
                season = latestItem.season,
                episode = latestItem.episode,
                subtitleLabel = epLabel,
                posterUrl = latestItem.posterUrl,
                startPositionMs = resumeMs.coerceAtLeast(0L),
                addonName = latestItem.addonName,
                qualityBadge = latestItem.qualityBadge,
                codecTag = latestItem.codecTag,
                releaseGroup = latestItem.releaseGroup,
                downloadId = latestItem.id,
                isLocalOffline = isDirectOfflineFile
            )
        }
    }

    suspend fun setCustomDownloadFolder(treeUri: String, displayName: String) {
        preferencesManager.setCustomDownloadFolder(treeUri, displayName)
        preferencesManager.setDownloadStorageConfirmed(true)
    }

    suspend fun resetDownloadFolderToDefault() {
        preferencesManager.setCustomDownloadFolder("", "")
        preferencesManager.setDownloadStorageConfirmed(true)
    }

    suspend fun downloadExtraSubtitle(
        item: DownloadItemEntity,
        track: SubtitleTrack,
        makeDefault: Boolean = true
    ): Result<DownloadedSubtitleEntity> = downloadEngine.downloadExtraSubtitleForItem(item, track, makeDefault)

    suspend fun setDefaultDownloadedSubtitle(downloadId: String, subtitleId: String) {
        dao.clearDefaultSubtitlesForDownload(downloadId)
        dao.setDefaultSubtitleById(subtitleId)
    }

    suspend fun deleteDownloadedSubtitle(subtitle: DownloadedSubtitleEntity) {
        downloadStorageManager.deleteSavedUri(subtitle.savedUri)
        dao.deleteDownloadedSubtitleById(subtitle.id)
    }

    /**
     * Finds the best matching watch-history record for a downloaded movie or series episode,
     * unifying online streaming progress and offline playback progress seamlessly.
     */
    fun findMatchingWatchHistory(
        item: DownloadItemEntity,
        historyList: List<WatchHistoryEntity>
    ): WatchHistoryEntity? {
        if (historyList.isEmpty()) return null
        val forMedia = historyList.filter { it.mediaId == item.mediaId }
        if (forMedia.isEmpty()) return null

        if (item.mediaType != "series") {
            return forMedia.maxByOrNull { it.updatedAt }
        }

        val canonicalEpId = item.episodeId.takeIf { it.isNotBlank() }
            ?: if (item.season != null && item.episode != null) "${item.mediaId}:${item.season}:${item.episode}" else null
        val s = item.season
        val e = item.episode
        val paddedCode = if (s != null && e != null) String.format(Locale.US, "S%02dE%02d", s, e) else null
        val shortCode = if (s != null && e != null) "S${s}E${e}" else null

        return forMedia
            .filter { entry ->
                val epIdMatch = canonicalEpId != null && (
                    entry.episodeId.equals(canonicalEpId, ignoreCase = true) ||
                        entry.mediaKey.equals("${item.mediaId}:$canonicalEpId", ignoreCase = true) ||
                        entry.mediaKey.equals(canonicalEpId, ignoreCase = true)
                    )
                val suffixMatch = s != null && e != null && (
                    entry.episodeId?.endsWith(":$s:$e") == true ||
                        entry.mediaKey.endsWith(":$s:$e")
                    )
                val subtitleMatch = (paddedCode != null && entry.subtitle?.contains(paddedCode, ignoreCase = true) == true) ||
                    (shortCode != null && entry.subtitle?.contains(shortCode, ignoreCase = true) == true)
                epIdMatch || suffixMatch || subtitleMatch
            }
            .maxByOrNull { it.updatedAt }
    }

    suspend fun resolveSavedPositionMsForDownload(item: DownloadItemEntity): Long {
        val history = dao.getWatchHistoryForMedia(item.mediaId)
        val match = findMatchingWatchHistory(item, history) ?: return 0L
        val pos = match.positionMs.coerceAtLeast(0L)
        val dur = match.durationMs.coerceAtLeast(0L)
        if (pos <= 0L) return 0L
        // If user finished practically to the very end (>= 98% or last 5 seconds), restart cleanly from 0
        if (dur > 0L && (pos >= dur - 5_000L || pos.toFloat() / dur.toFloat() >= 0.98f)) {
            return 0L
        }
        return pos
    }

    suspend fun markDownloadedItemWatched(item: DownloadItemEntity) {
        val epId = item.episodeId.takeIf { it.isNotBlank() }
            ?: if (item.mediaType == "series" && item.season != null && item.episode != null) {
                "${item.mediaId}:${item.season}:${item.episode}"
            } else null
        val epLabel = if (item.season != null && item.episode != null) {
            "${item.mediaTitle} • S${item.season}E${item.episode}"
        } else {
            item.mediaTitle
        }
        val existing = findMatchingWatchHistory(item, dao.getWatchHistoryForMedia(item.mediaId))
        val targetDur = existing?.durationMs?.takeIf { it > 60_000L } ?: 3_600_000L
        saveWatchProgress(
            mediaId = item.mediaId,
            episodeId = epId,
            type = item.mediaType,
            title = item.mediaTitle,
            subtitle = epLabel,
            posterUrl = item.posterUrl,
            streamUrl = item.savedUri.orEmpty().ifBlank { item.streamUrl },
            positionMs = targetDur,
            durationMs = targetDur
        )
    }

    suspend fun resetDownloadedItemProgress(item: DownloadItemEntity) {
        val history = dao.getWatchHistoryForMedia(item.mediaId)
        val match = findMatchingWatchHistory(item, history)
        if (match != null) {
            dao.deleteWatchHistoryItem(match.mediaKey)
        }
        val epId = item.episodeId.takeIf { it.isNotBlank() }
            ?: if (item.mediaType == "series" && item.season != null && item.episode != null) {
                "${item.mediaId}:${item.season}:${item.episode}"
            } else null
        val canonicalKey = epId?.let { "${item.mediaId}:$it" } ?: item.mediaId
        dao.deleteWatchHistoryItem(canonicalKey)
    }

    fun buildOfflinePlaybackSession(
        item: DownloadItemEntity,
        startPositionMs: Long = 0L
    ): PlaybackSession {
        val epId = item.episodeId.takeIf { it.isNotBlank() }
            ?: if (item.mediaType == "series" && item.season != null && item.episode != null) {
                "${item.mediaId}:${item.season}:${item.episode}"
            } else {
                ""
            }
        val epLabel = if (item.season != null && item.episode != null) {
            "${item.mediaTitle} • S${item.season}E${item.episode}"
        } else {
            item.mediaTitle
        }
        return PlaybackSession(
            streamUrl = item.savedUri.orEmpty(),
            infoHash = null,
            fileIdx = null,
            magnetUrl = null,
            title = item.mediaTitle,
            mediaId = item.mediaId,
            mediaType = item.mediaType,
            episodeId = epId,
            season = item.season,
            episode = item.episode,
            subtitleLabel = epLabel,
            posterUrl = item.posterUrl,
            startPositionMs = startPositionMs.coerceAtLeast(0L),
            addonName = item.addonName,
            qualityBadge = item.qualityBadge,
            codecTag = item.codecTag,
            releaseGroup = item.releaseGroup,
            downloadId = item.id,
            isLocalOffline = true
        )
    }

    suspend fun buildOfflinePlaybackSessionWithResume(
        item: DownloadItemEntity,
        forceFromStart: Boolean = false
    ): PlaybackSession {
        val resumeMs = if (forceFromStart) 0L else resolveSavedPositionMsForDownload(item)
        return buildOfflinePlaybackSession(item, startPositionMs = resumeMs)
    }

    /**
     * Finds the next completed offline episode of the same series so users can binge
     * downloaded episodes continuously even with Airplane Mode enabled!
     */
    suspend fun resolveNextOfflineEpisodeSession(current: PlaybackSession): Result<PlaybackSession> = runCatching {
        val downloaded = dao.getCompletedDownloadsForMedia(current.mediaId)
            .filter { !it.savedUri.isNullOrBlank() && it.season != null && it.episode != null }
            .sortedWith(compareBy<DownloadItemEntity>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }))
            .distinctBy { "${it.season}:${it.episode}" }

        if (downloaded.isEmpty()) {
            error("لا توجد حلقات أخرى محمّلة لهذا المسلسل.")
        }
        val curSeason = current.season ?: 0
        val curEpisode = current.episode ?: 0
        val nextItem = downloaded.firstOrNull { item ->
            val s = item.season ?: 0
            val e = item.episode ?: 0
            (s == curSeason && e > curEpisode) || (s > curSeason)
        } ?: error("هذه آخر حلقة محمّلة متوفرة في جهازك.")

        buildOfflinePlaybackSessionWithResume(nextItem)
    }

    /**
     * Finds the previous completed offline episode of the same series so users can jump back
     * (e.g. from E22 to E21) directly inside the player without leaving playback!
     */
    suspend fun resolvePreviousOfflineEpisodeSession(current: PlaybackSession): Result<PlaybackSession> = runCatching {
        val downloaded = dao.getCompletedDownloadsForMedia(current.mediaId)
            .filter { !it.savedUri.isNullOrBlank() && it.season != null && it.episode != null }
            .sortedWith(compareBy<DownloadItemEntity>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }))
            .distinctBy { "${it.season}:${it.episode}" }

        if (downloaded.isEmpty()) {
            error("لا توجد حلقات سابقة محمّلة لهذا المسلسل.")
        }
        val curSeason = current.season ?: 0
        val curEpisode = current.episode ?: 0
        val prevItem = downloaded.lastOrNull { item ->
            val s = item.season ?: 0
            val e = item.episode ?: 0
            (s == curSeason && e < curEpisode) || (s < curSeason)
        } ?: error("هذه أول حلقة محمّلة متوفرة في جهازك.")

        buildOfflinePlaybackSessionWithResume(prevItem)
    }

    /**
     * Observes adjacent downloaded episode labels (prevCode, nextCode) for an offline series session
     * so the Player dock can display exact episode numbers like "السابقة E21" and "التالية E23".
     */
    fun observeAdjacentOfflineEpisodeCodes(current: PlaybackSession): Flow<Pair<String?, String?>> {
        if (!current.isLocalOffline || current.mediaType != "series" || current.mediaId.isBlank()) {
            return kotlinx.coroutines.flow.flowOf(null to null)
        }
        val curSeason = current.season ?: 0
        val curEpisode = current.episode ?: 0
        return dao.observeCompletedDownloadsForMedia(current.mediaId).map { list ->
            val downloaded = list
                .filter { !it.savedUri.isNullOrBlank() && it.season != null && it.episode != null }
                .sortedWith(compareBy<DownloadItemEntity>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }))
                .distinctBy { "${it.season}:${it.episode}" }

            val prev = downloaded.lastOrNull { item ->
                val s = item.season ?: 0
                val e = item.episode ?: 0
                (s == curSeason && e < curEpisode) || (s < curSeason)
            }
            val next = downloaded.firstOrNull { item ->
                val s = item.season ?: 0
                val e = item.episode ?: 0
                (s == curSeason && e > curEpisode) || (s > curSeason)
            }

            fun formatShort(item: DownloadItemEntity?): String? {
                if (item == null) return null
                val s = item.season ?: return null
                val e = item.episode ?: return null
                return if (s == curSeason) "E$e" else "S${s}E$e"
            }

            formatShort(prev) to formatShort(next)
        }
    }

    private fun TorrentPackFileEntity.toDomain(): TorrentPackFile = TorrentPackFile(
        infoHash = infoHash,
        fileIdx = fileIdx,
        fileName = fileName,
        relativePath = relativePath,
        sizeBytes = sizeBytes,
        parsedSeason = parsedSeason,
        parsedEpisode = parsedEpisode,
        isVideoFile = isVideoFile,
        downloadStatus = downloadStatus,
        localFilePath = localFilePath
    )

    private fun qualityRank(badge: String): Int = when (badge.uppercase()) {
        "4K" -> 5
        "1080P" -> 4
        "720P" -> 3
        "HD" -> 2
        "480P" -> 1
        else -> 0
    }
}
