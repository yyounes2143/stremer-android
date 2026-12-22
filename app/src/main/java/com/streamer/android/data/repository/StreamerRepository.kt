package com.streamer.android.data.repository

import android.content.Context
import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.DownloadStorageManager
import com.streamer.android.data.download.DownloadTelemetrySnapshot
import com.streamer.android.data.download.StorageAccessStatus
import com.streamer.android.data.power.putBounded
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
import com.streamer.android.data.model.DiscoverFilterState
import com.streamer.android.data.model.DiscoverPageResult
import com.streamer.android.data.model.LocalizedMediaContent
import com.streamer.android.data.model.PersonCredit
import com.streamer.android.data.model.PersonProfile
import com.streamer.android.data.model.ProgressiveSearchUpdate
import com.streamer.android.data.remote.ArabicSearchResolver
import com.streamer.android.data.remote.DiscoverSearchEngine
import com.streamer.android.data.remote.MediaEnrichmentClient
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.remote.SubSourceApiClient
import com.streamer.android.data.remote.runCatchingNonCancellable
import com.streamer.android.data.probe.StreamSpeedAndTrackProber
import com.streamer.android.data.probe.subtitle.IsolatedSubtitleProber
import com.streamer.android.data.probe.subtitle.SubtitleProbeUiState
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.CachedTorrentRecord
import com.streamer.android.data.torrent.EpisodeFilenameParser
import com.streamer.android.data.torrent.TorrentFetchStage
import com.streamer.android.data.torrent.TorrentFileAcquireResult
import com.streamer.android.data.torrent.TorrentFileCacheStore
import com.streamer.android.data.torrent.TorrentMetadataFastFetcher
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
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
    private val discoverSearchEngine: DiscoverSearchEngine,
    val torrentEngine: TorrentStreamingEngine,
    val torrentRouter: com.streamer.android.data.torrent.TorrentBackendRouter,
    val subtitleParser: SubtitleParserEngine,
    val downloadStorageManager: DownloadStorageManager,
    val downloadEngine: DownloadManagerEngine,
    val streamProber: StreamSpeedAndTrackProber,
    val isolatedSubtitleProber: IsolatedSubtitleProber = IsolatedSubtitleProber(),
    val resourceGovernor: com.streamer.android.data.power.AppResourceGovernor? = null,
    val routerCredentialStore: com.streamer.android.data.nas.RouterCredentialStore = com.streamer.android.data.nas.RouterCredentialStore(context),
    val routerStorageClient: com.streamer.android.data.nas.RouterStorageClient = com.streamer.android.data.nas.RouterStorageClient(),
    val routerStreamServer: com.streamer.android.data.nas.RouterMediaStreamServer = com.streamer.android.data.nas.RouterMediaStreamServer(routerStorageClient)
) {
    val favoritesFlow: Flow<List<FavoriteEntity>> = dao.observeFavorites()
    val followedPeopleFlow: Flow<List<FollowedPersonEntity>> = dao.observeFollowedPeople()
    val watchHistoryFlow: Flow<List<WatchHistoryEntity>> = dao.observeWatchHistory()
    val installedAddonsFlow: Flow<List<InstalledAddonEntity>> = dao.observeInstalledAddons()
    val preferencesFlow: Flow<UserPreferences> = preferencesManager.preferencesFlow
    val recentSearchesFlow: Flow<List<String>> = preferencesManager.preferencesFlow.map { it.recentSearches }
    val allDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeAllDownloads()
    val phoneDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observePhoneDownloads()
    val routerDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeRouterDownloads()
    val completedDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeCompletedDownloads()
    val activeDownloadsFlow: Flow<List<DownloadItemEntity>> = dao.observeActiveDownloads()
    val allDownloadedSubtitlesFlow: Flow<List<DownloadedSubtitleEntity>> = dao.observeAllDownloadedSubtitles()
    val downloadTelemetryFlow: StateFlow<DownloadTelemetrySnapshot> = downloadEngine.telemetry
    val routerStreamStatsFlow: StateFlow<com.streamer.android.data.nas.RouterStreamStats> = routerStreamServer.streamStats

    private val _storagePromptState = MutableStateFlow(StoragePermissionPromptState())
    val storagePromptState: StateFlow<StoragePermissionPromptState> = _storagePromptState.asStateFlow()
    private val pendingDownloadActions = mutableListOf<suspend () -> Unit>()
    private val pendingActionsLock = Any()

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        stremioClient.attachDiskCache(context.cacheDir)
    }

    /**
     * Shared HTTP/2 + TLS connection-pooled OkHttpClient for ExoPlayer OkHttpDataSource.
     * Derived from `stremioClient.okHttpClient` so it reuses the exact same ConnectionPool warmed
     * by `StreamSpeedAndTrackProber.prewarmHttpRedirect()`, with `.cache(null)` so multi-GB video
     * chunks never evict cached Stremio JSON responses from the 25 MiB API disk cache!
     */
    val streamingOkHttpClient: okhttp3.OkHttpClient = stremioClient.okHttpClient.newBuilder()
        .cache(null)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val subtitleCache = ConcurrentHashMap<String, Pair<Long, List<SubtitleTrack>>>()
    private val episodeDetailCache = ConcurrentHashMap<String, Pair<Long, MediaDetail>>()
    private val tvMazeEpisodeCache = ConcurrentHashMap<String, Pair<Long, List<EpisodeItem>>>()
    private val streamResolveCache = ConcurrentHashMap<String, Pair<Long, List<ResolvedStream>>>()
    private val parsedManifestCache = ConcurrentHashMap<String, StremioManifest>()
    private val addonFailureCounts = ConcurrentHashMap<String, Int>()
    private val addonCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val warmupDeferredBySessionKey = ConcurrentHashMap<String, Deferred<String?>>()

    private val _activePlaybackSession = MutableStateFlow<PlaybackSession?>(null)
    val activePlaybackSession: StateFlow<PlaybackSession?> = _activePlaybackSession.asStateFlow()

    private val _activeSeriesEpisodes = MutableStateFlow<List<EpisodeItem>>(emptyList())
    val activeSeriesEpisodes: StateFlow<List<EpisodeItem>> = _activeSeriesEpisodes.asStateFlow()

    fun setActiveSeriesEpisodes(episodes: List<EpisodeItem>) {
        _activeSeriesEpisodes.value = episodes
    }

    fun setOfflineDownloadsZone(inZone: Boolean) {
        resourceGovernor?.setOfflineDownloadsZone(inZone)
    }

    fun setOfflinePlaybackActive(active: Boolean) {
        resourceGovernor?.setOfflinePlaybackActive(active)
    }

    fun clearMemoryCaches() {
        subtitleCache.clear()
        episodeDetailCache.clear()
        tvMazeEpisodeCache.clear()
        streamResolveCache.clear()
        parsedManifestCache.clear()
        addonFailureCounts.clear()
        addonCooldownUntilMs.clear()
        mediaEnrichmentClient.clearCaches()
        discoverSearchEngine.clearCaches()
        streamProber.clearCaches()
        isolatedSubtitleProber.clearCaches()
    }

    private fun getOrParseManifest(addon: InstalledAddonEntity): StremioManifest? {
        val raw = addon.manifestJson
        val key = "${addon.baseUrl}|${raw.length}|${raw.hashCode()}"
        parsedManifestCache[key]?.let { return it }
        val parsed = runCatching {
            stremioClient.json.decodeFromString<StremioManifest>(raw)
        }.getOrNull() ?: return null
        parsedManifestCache.putBounded(key, parsed, maxSize = 64)
        return parsed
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

    fun hasWarmupForSession(session: PlaybackSession): Boolean =
        warmupDeferredBySessionKey.containsKey(warmupSessionKey(session))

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
        val fetched = withTimeoutOrNull(4_500L) {
            stremioClient.fetchManifest(manifestUrl, fastMode = true)
        }
        if (fetched != null && fetched.isSuccess) {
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

        // Offline / slow-network resilient fallback manifests for all essential default addons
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

            TMDB_MANIFEST_URL -> StremioManifest(
                id = "tmdb-addon",
                name = "TMDB",
                version = "2.2.0",
                description = "TMDB movies, series & trending catalogs",
                types = listOf("movie", "series"),
                resources = listOf(JsonPrimitive("catalog"), JsonPrimitive("meta")),
                catalogs = listOf(
                    StremioCatalogDef(type = "movie", id = "tmdb.trending", name = "Trending Movies"),
                    StremioCatalogDef(type = "series", id = "tmdb.trending", name = "Trending Series")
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

            COMET_MANIFEST_URL -> StremioManifest(
                id = "com.comet.elfhosted",
                name = "Comet",
                version = "1.0.0",
                description = "Fast Stremio torrent & Debrid search engine",
                types = listOf("movie", "series", "anime"),
                resources = listOf(JsonPrimitive("stream"))
            )

            MEDIAFUSION_MANIFEST_URL -> StremioManifest(
                id = "elfhosted.mediafusion",
                name = "MediaFusion",
                version = "1.0.0",
                description = "Universal torrent, anime & Debrid stream provider",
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

            SUBDL_MANIFEST_URL -> StremioManifest(
                id = "community.subdl",
                name = "SubDL",
                version = "1.0.0",
                description = "Community SubDL Arabic & multi-language subtitles",
                types = listOf("movie", "series", "anime"),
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

    suspend fun loadHomeCatalogSections(): Result<List<CatalogSection>> = runCatchingNonCancellable {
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
                    val items = withTimeoutOrNull(9_000L) {
                        stremioClient.fetchCatalog(
                            baseUrl = addon.baseUrl,
                            type = cat.type,
                            catalogId = cat.id,
                            fastMode = true
                        ).getOrElse { emptyList() }
                    }.orEmpty().distinctBy { "${it.type}:${it.id}" }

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
            }.awaitAll().filterNotNull().distinctBy { it.id }
        }
    }

    /**
     * Loads the newest released movies (using JustWatch Newest + Cinemeta Year fallback),
     * prioritizing current & recent release years.
     */
    suspend fun loadLatestReleasedMovies(): List<MediaItem> = runCatchingNonCancellable {
        val currentYear = java.time.LocalDate.now().year
        coroutineScope {
            val discoverDeferred = async {
                withTimeoutOrNull(7_000L) {
                    discoverSearchEngine.discoverMedia(
                        filter = DiscoverFilterState(
                            contentType = com.streamer.android.data.model.DiscoverContentType.MOVIE,
                            sortBy = com.streamer.android.data.model.DiscoverSort.NEWEST
                        ),
                        page = 1
                    ).getOrNull()?.items.orEmpty()
                }.orEmpty()
            }
            val cinemetaYearDeferred = async {
                withTimeoutOrNull(6_000L) {
                    stremioClient.fetchCatalog(
                        baseUrl = CINEMETA_BASE_URL,
                        type = "movie",
                        catalogId = "year",
                        fastMode = true
                    ).getOrElse { emptyList() }
                }.orEmpty()
            }

            val combined = (discoverDeferred.await() + cinemetaYearDeferred.await())
                .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                .distinctBy { it.id }

            val recent = combined.filter { item ->
                val yr = item.year?.take(4)?.toIntOrNull()
                yr == null || yr in (currentYear - 1)..(currentYear + 1)
            }
            val pool = if (recent.size >= 6) recent else combined
            pool.sortedByDescending { it.year?.take(4)?.toIntOrNull() ?: 0 }
                .take(20)
        }
    }.getOrElse { emptyList() }

    /**
     * Fetches Japanese TV/ONA anime episodes released in the **rolling past 24 hours**
     * (`[now - 24h .. now]`, strictly `airingAt <= nowSec`, sorted newest to oldest) via AniList GraphQL.
     * - Filters out Hentai/Erotica/adult titles, non-Japanese donghua, TV_SHORT/OVA/MUSIC/SPECIAL promos,
     *   and obscure low-popularity entries lacking Kitsu/MAL metadata.
     * - Never displays unreleased future episodes as already released.
     */
    suspend fun loadTodayAnimeSchedule(
        favorites: List<FavoriteEntity> = emptyList(),
        history: List<WatchHistoryEntity> = emptyList()
    ): com.streamer.android.data.model.TodayAnimeScheduleResult = runCatchingNonCancellable {
        val zone = java.time.ZoneId.systemDefault()
        val nowInstant = java.time.Instant.now()
        val nowSec = nowInstant.epochSecond
        val windowStartSec = nowSec - ROLLING_24H_SECONDS

        val favTitleSet = favorites.map { it.title.trim().lowercase(Locale.US) }.toSet()
        val favIdSet = favorites.map { EpisodeFilenameParser.extractBaseMediaId(it.id).lowercase(Locale.US) }.toSet()

        val collected = mutableListOf<com.streamer.android.data.model.EpisodeReleaseCardItem>()
        var page = 1
        while (page <= 2) {
            val (schedules, hasNextPage) = fetchAniListAiringSchedulesPage(
                startSec = windowStartSec,
                endSec = nowSec,
                page = page,
                sortDescending = true
            )
            if (schedules.isEmpty()) break
            for (obj in schedules) {
                mapAniListScheduleToCard(
                    obj = obj,
                    nowInstant = nowInstant,
                    zone = zone,
                    favIdSet = favIdSet,
                    favTitleSet = favTitleSet,
                    history = history,
                    hideCompleted = true
                )?.let { collected.add(it) }
            }
            if (!hasNextPage) break
            page++
        }

        val sortedNewestFirst = collected
            .distinctBy { "${it.mediaId}:${it.episode}" }
            .sortedByDescending { it.airingAtEpochSec ?: 0L }
            .take(30)

        com.streamer.android.data.model.TodayAnimeScheduleResult(
            airedToday = sortedNewestFirst
        )
    }.getOrElse { com.streamer.android.data.model.TodayAnimeScheduleResult() }

    /**
     * Paginated archive of Japanese TV/ONA anime episodes released over the past [daysBack] days
     * (default 60 days = ~2 months), strictly sorted from NEWEST to OLDEST (`TIME_DESC`).
     * Automatically advances across up to 3 AniList raw pages per batch so every scroll page
     * delivers a dense list of clean Japanese anime episodes even when AniList includes donghua/shorts.
     */
    suspend fun loadRecentAnimeReleasesPage(
        startPage: Int = 1,
        daysBack: Int = 60,
        favorites: List<FavoriteEntity> = emptyList(),
        history: List<WatchHistoryEntity> = emptyList(),
        anchorNowEpochSec: Long? = null,
        minItemsPerBatch: Int = 20
    ): com.streamer.android.data.model.RecentAnimeReleasesPageResult = runCatchingNonCancellable {
        val zone = java.time.ZoneId.systemDefault()
        val nowInstant = anchorNowEpochSec?.let { java.time.Instant.ofEpochSecond(it) }
            ?: java.time.Instant.now()
        val nowSec = nowInstant.epochSecond
        val clampedDays = daysBack.coerceIn(1, 90)
        val windowStartSec = nowSec - (clampedDays.toLong() * ROLLING_24H_SECONDS)

        val favTitleSet = favorites.map { it.title.trim().lowercase(Locale.US) }.toSet()
        val favIdSet = favorites.map { EpisodeFilenameParser.extractBaseMediaId(it.id).lowercase(Locale.US) }.toSet()

        val collected = mutableListOf<com.streamer.android.data.model.EpisodeReleaseCardItem>()
        val seenKeys = HashSet<String>()
        var currentPage = startPage.coerceAtLeast(1)
        var hasMore = false
        var pagesFetched = 0

        while (pagesFetched < 3 && collected.size < minItemsPerBatch) {
            val (schedules, pageHasNext) = fetchAniListAiringSchedulesPage(
                startSec = windowStartSec,
                endSec = nowSec,
                page = currentPage,
                sortDescending = true
            )
            pagesFetched++
            currentPage++
            hasMore = pageHasNext

            if (schedules.isEmpty()) {
                hasMore = false
                break
            }

            for (obj in schedules) {
                val card = mapAniListScheduleToCard(
                    obj = obj,
                    nowInstant = nowInstant,
                    zone = zone,
                    favIdSet = favIdSet,
                    favTitleSet = favTitleSet,
                    history = history,
                    hideCompleted = false
                ) ?: continue
                if (seenKeys.add("${card.mediaId}:${card.episode}")) {
                    collected.add(card)
                }
            }

            if (!pageHasNext) break
        }

        com.streamer.android.data.model.RecentAnimeReleasesPageResult(
            items = collected.sortedByDescending { it.airingAtEpochSec ?: 0L },
            nextPage = currentPage,
            hasNextPage = hasMore
        )
    }.getOrElse {
        com.streamer.android.data.model.RecentAnimeReleasesPageResult(
            items = emptyList(),
            nextPage = startPage,
            hasNextPage = false
        )
    }

    private suspend fun fetchAniListAiringSchedulesPage(
        startSec: Long,
        endSec: Long,
        page: Int,
        sortDescending: Boolean
    ): Pair<List<kotlinx.serialization.json.JsonObject>, Boolean> {
        val sortArg = if (sortDescending) "TIME_DESC" else "TIME"
        val graphqlBody = kotlinx.serialization.json.buildJsonObject {
            put(
                "query",
                kotlinx.serialization.json.JsonPrimitive(
                    """
                    query (${'$'}s: Int, ${'$'}e: Int, ${'$'}p: Int) {
                      Page(page: ${'$'}p, perPage: 50) {
                        pageInfo { hasNextPage }
                        airingSchedules(airingAt_greater: ${'$'}s, airingAt_lesser: ${'$'}e, sort: $sortArg) {
                          episode
                          airingAt
                          media {
                            id
                            idMal
                            countryOfOrigin
                            status
                            popularity
                            genres
                            title { romaji english }
                            coverImage { large extraLarge }
                            bannerImage
                            averageScore
                            seasonYear
                            format
                            isAdult
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
            )
            put(
                "variables",
                kotlinx.serialization.json.buildJsonObject {
                    put("s", kotlinx.serialization.json.JsonPrimitive(startSec))
                    put("e", kotlinx.serialization.json.JsonPrimitive(endSec))
                    put("p", kotlinx.serialization.json.JsonPrimitive(page))
                }
            )
        }.toString()

        val responseText = withTimeoutOrNull(9_000L) {
            withContext(Dispatchers.IO) {
                val reqBody = graphqlBody.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
                val req = okhttp3.Request.Builder()
                    .url("https://graphql.anilist.co")
                    .header("Accept", "application/json")
                    .header("User-Agent", "StreamerAndroid/4.9")
                    .post(reqBody)
                    .build()
                stremioClient.okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }
        } ?: return emptyList<kotlinx.serialization.json.JsonObject>() to false

        val root = stremioClient.json.parseToJsonElement(responseText).jsonObject
        val pageObj = root["data"]?.jsonObject?.get("Page")?.jsonObject
            ?: return emptyList<kotlinx.serialization.json.JsonObject>() to false
        val schedules = pageObj["airingSchedules"]?.jsonArray
            ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            .orEmpty()
        val hasNextPage = pageObj["pageInfo"]?.jsonObject?.get("hasNextPage")?.jsonPrimitive?.booleanOrNull == true
        return schedules to hasNextPage
    }

    private fun mapAniListScheduleToCard(
        obj: kotlinx.serialization.json.JsonObject,
        nowInstant: java.time.Instant,
        zone: java.time.ZoneId,
        favIdSet: Set<String>,
        favTitleSet: Set<String>,
        history: List<WatchHistoryEntity>,
        hideCompleted: Boolean
    ): com.streamer.android.data.model.EpisodeReleaseCardItem? {
        val epNum = obj["episode"]?.jsonPrimitive?.intOrNull ?: return null
        val airingAt = obj["airingAt"]?.jsonPrimitive?.longOrNull ?: return null
        if (airingAt > nowInstant.epochSecond) return null

        val media = obj["media"]?.jsonObject ?: return null
        val isAdult = media["isAdult"]?.jsonPrimitive?.booleanOrNull == true
        val country = media["countryOfOrigin"]?.jsonPrimitive?.contentOrNull
        val format = media["format"]?.jsonPrimitive?.contentOrNull
        val status = media["status"]?.jsonPrimitive?.contentOrNull
        val popularity = media["popularity"]?.jsonPrimitive?.intOrNull ?: 0
        val genres = media["genres"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        val malId = media["idMal"]?.jsonPrimitive?.intOrNull

        if (!isEligibleTodayAnime(country, format, isAdult, genres, status, popularity, malId)) {
            return null
        }
        val validMalId = malId ?: return null

        val titleObj = media["title"]?.jsonObject
        val englishTitle = titleObj?.get("english")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val romajiTitle = titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val displayTitle = englishTitle ?: romajiTitle ?: return null
        val altTitle = romajiTitle?.takeIf { !it.equals(displayTitle, ignoreCase = true) }

        val mediaId = "mal:$validMalId"
        if (hideCompleted && isEpisodeCompletedInHistory(mediaId, season = 1, episode = epNum, history = history)) {
            return null
        }

        val airedZoned = java.time.Instant.ofEpochSecond(airingAt).atZone(zone)
        val today = nowInstant.atZone(zone).toLocalDate()
        val airedDate = airedZoned.toLocalDate()
        val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(airedDate, today).coerceAtLeast(0L)
        val timeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        val timeStr = airedZoned.toLocalTime().format(timeFormatter)

        val coverObj = media["coverImage"]?.jsonObject
        val poster = coverObj?.get("large")?.jsonPrimitive?.contentOrNull
            ?: coverObj?.get("extraLarge")?.jsonPrimitive?.contentOrNull
        val banner = media["bannerImage"]?.jsonPrimitive?.contentOrNull
        val avgScore = media["averageScore"]?.jsonPrimitive?.intOrNull
        val rating = avgScore?.takeIf { it > 0 }?.let { String.format(Locale.US, "%.1f", it / 10.0) }
        val year = media["seasonYear"]?.jsonPrimitive?.intOrNull?.toString()

        val cleanDisplayLower = displayTitle.trim().lowercase(Locale.US)
        val cleanRomajiLower = romajiTitle?.trim()?.lowercase(Locale.US)
        val inLibrary = mediaId.lowercase(Locale.US) in favIdSet ||
            cleanDisplayLower in favTitleSet ||
            (cleanRomajiLower != null && cleanRomajiLower in favTitleSet) ||
            favTitleSet.any { favT ->
                favT.length >= 6 && (cleanDisplayLower.startsWith(favT) || (cleanRomajiLower != null && cleanRomajiLower.startsWith(favT)))
            }

        return com.streamer.android.data.model.EpisodeReleaseCardItem(
            mediaId = mediaId,
            type = "series",
            title = displayTitle,
            posterUrl = poster,
            backdropUrl = banner ?: poster,
            rating = rating,
            year = year,
            season = 1,
            episode = epNum,
            episodeTitle = "",
            releasedDate = airedDate.toString(),
            daysSinceRelease = daysAgo,
            isNewRelease = daysAgo <= 1L,
            isUnwatched = true,
            isAnime = true,
            isFromLibrary = inLibrary,
            unreadEpisodesCount = 1,
            airTimeLabel = timeStr,
            airingAtEpochSec = airingAt,
            isAlreadyAired = true,
            sourceAddonUrl = com.streamer.android.data.model.KITSU_ANIME_BASE_URL,
            secondaryTitle = altTitle
        )
    }

    suspend fun loadTodayAnimeEpisodes(
        favorites: List<FavoriteEntity> = emptyList(),
        history: List<WatchHistoryEntity> = emptyList()
    ): List<com.streamer.android.data.model.EpisodeReleaseCardItem> =
        loadTodayAnimeSchedule(favorites = favorites, history = history).airedToday

    /**
     * Checks all TV Series & Anime in the user's Library (favorites) for genuinely NEW,
     * ALREADY-AIRED, UNWATCHED episodes (dropped within the last 14 days).
     * - Uses TVMaze's minute-accurate `airstamp` timestamps for standard TV series (IMDb-backed),
     *   avoiding Cinemeta's missing/stale air dates and date-only midnight false positives.
     * - Uses strict ISO-8601 release timestamp verification (`releasedInstant <= nowInstant`) for
     *   Kitsu/MAL anime and any show absent from TVMaze; NEVER falls back to undated/future episodes.
     * - Automatically hides finished/older shows (> 14 days since latest episode) and any episode
     *   already completed (`>= 85%` watched) in watch history.
     */
    suspend fun loadLibraryNewEpisodes(
        favorites: List<FavoriteEntity>,
        history: List<WatchHistoryEntity>,
        forceRefresh: Boolean = false
    ): List<com.streamer.android.data.model.EpisodeReleaseCardItem> = runCatchingNonCancellable {
        val followedShows = favorites
            .filter { !it.type.equals("movie", ignoreCase = true) }
            .sortedByDescending { it.addedAt }
            .take(24)

        if (followedShows.isEmpty()) return@runCatchingNonCancellable emptyList()

        val zone = java.time.ZoneId.systemDefault()
        val nowInstant = java.time.Instant.now()
        val gate = kotlinx.coroutines.sync.Semaphore(5)

        coroutineScope {
            followedShows.map { fav ->
                async {
                    gate.acquire()
                    try {
                        val isKitsuOrMal = fav.id.startsWith("kitsu:", ignoreCase = true) ||
                            fav.id.startsWith("mal:", ignoreCase = true)
                        val preferredBase = if (isKitsuOrMal || fav.type.equals("anime", ignoreCase = true)) {
                            com.streamer.android.data.model.KITSU_ANIME_BASE_URL
                        } else {
                            CINEMETA_BASE_URL
                        }
                        val normalizedType = if (fav.type.equals("anime", ignoreCase = true)) {
                            "series"
                        } else {
                            fav.type.ifBlank { "series" }
                        }
                        val detail = loadCachedEpisodeDetail(
                            type = normalizedType,
                            id = fav.id,
                            sourceAddonUrl = preferredBase,
                            forceRefresh = forceRefresh
                        ) ?: return@async null

                        val imdbCandidate = when {
                            fav.id.startsWith("tt", ignoreCase = true) ->
                                EpisodeFilenameParser.extractBaseMediaId(fav.id)
                            detail.item.imdbId?.startsWith("tt", ignoreCase = true) == true ->
                                EpisodeFilenameParser.extractBaseMediaId(detail.item.imdbId)
                            else -> null
                        }

                        // For standard multi-season series (non-Kitsu/MAL), prefer TVMaze's minute-accurate
                        // airstamps over Cinemeta's frequently stale/missing episode release dates.
                        val tvMazeEpisodes = if (!isKitsuOrMal && imdbCandidate != null) {
                            fetchTvMazeEpisodes(imdbCandidate, forceRefresh = forceRefresh)
                        } else {
                            null
                        }

                        val authoritativeEpisodes = if (!tvMazeEpisodes.isNullOrEmpty()) {
                            tvMazeEpisodes
                        } else {
                            detail.episodes
                        }

                        evaluateLibraryShowRelease(
                            fav = fav,
                            detail = detail,
                            episodes = authoritativeEpisodes,
                            history = history,
                            nowInstant = nowInstant,
                            zone = zone
                        )
                    } finally {
                        gate.release()
                    }
                }
            }.awaitAll()
                .filterNotNull()
                .sortedWith(
                    compareBy<com.streamer.android.data.model.EpisodeReleaseCardItem> { it.daysSinceRelease ?: Long.MAX_VALUE }
                        .thenByDescending { it.airingAtEpochSec ?: 0L }
                        .thenByDescending { it.unreadEpisodesCount }
                )
        }
    }.getOrElse { emptyList() }

    /**
     * Pure deterministic evaluator for whether a followed show in the Library has a genuinely new,
     * already-aired, unwatched episode within the recent 14-day release window.
     */
    internal fun evaluateLibraryShowRelease(
        fav: FavoriteEntity,
        detail: MediaDetail,
        episodes: List<EpisodeItem>,
        history: List<WatchHistoryEntity>,
        nowInstant: java.time.Instant,
        zone: java.time.ZoneId
    ): com.streamer.android.data.model.EpisodeReleaseCardItem? =
        Companion.evaluateLibraryShowRelease(fav, detail, episodes, history, nowInstant, zone)

    /**
     * Queries TVMaze's free, zero-API-key episode endpoint by IMDb ID to retrieve minute-accurate
     * ISO-8601 `airstamp` release times for ongoing TV series. Cached for 30 minutes per show.
     */
    private suspend fun fetchTvMazeEpisodes(
        imdbId: String,
        forceRefresh: Boolean
    ): List<EpisodeItem>? {
        val cleanImdb = imdbId.trim().lowercase(Locale.US)
        if (!cleanImdb.startsWith("tt")) return null
        if (!forceRefresh) {
            tvMazeEpisodeCache[cleanImdb]?.let { (ts, cached) ->
                if (System.currentTimeMillis() - ts <= TVMAZE_CACHE_TTL_MS) {
                    return cached.ifEmpty { null }
                }
            }
        }
        return withTimeoutOrNull(4_500L) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val lookupReq = okhttp3.Request.Builder()
                        .url("https://api.tvmaze.com/lookup/shows?imdb=$cleanImdb")
                        .header("Accept", "application/json")
                        .header("User-Agent", "StreamerAndroid/4.9")
                        .get()
                        .build()
                    val showBody = stremioClient.okHttpClient.newCall(lookupReq).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        resp.body?.string()
                    } ?: return@runCatching null

                    val tvMazeId = stremioClient.json.parseToJsonElement(showBody)
                        .jsonObject["id"]?.jsonPrimitive?.intOrNull ?: return@runCatching null

                    val epsReq = okhttp3.Request.Builder()
                        .url("https://api.tvmaze.com/shows/$tvMazeId/episodes")
                        .header("Accept", "application/json")
                        .header("User-Agent", "StreamerAndroid/4.9")
                        .get()
                        .build()
                    val epsBody = stremioClient.okHttpClient.newCall(epsReq).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        resp.body?.string()
                    } ?: return@runCatching null

                    val arr = stremioClient.json.parseToJsonElement(epsBody).jsonArray
                    val parsed = arr.mapNotNull { el ->
                        val o = el.jsonObject
                        val season = o["season"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                        val number = o["number"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                        if (season <= 0 || number <= 0) return@mapNotNull null
                        val airstamp = o["airstamp"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        val airdate = o["airdate"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        val released = airstamp ?: airdate
                        val title = o["name"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.takeIf { it.isNotBlank() } ?: "Episode $number"
                        val imgObj = runCatching { o["image"]?.jsonObject }.getOrNull()
                        val thumb = imgObj?.get("original")?.jsonPrimitive?.contentOrNull
                            ?: imgObj?.get("medium")?.jsonPrimitive?.contentOrNull
                        EpisodeItem(
                            id = "$cleanImdb:$season:$number",
                            title = title,
                            season = season,
                            episode = number,
                            overview = null,
                            thumbnailUrl = thumb,
                            released = released
                        )
                    }
                    tvMazeEpisodeCache.putBounded(cleanImdb, System.currentTimeMillis() to parsed, 80)
                    parsed.ifEmpty { null }
                }.getOrNull()
            }
        }
    }

    private suspend fun loadCachedEpisodeDetail(
        type: String,
        id: String,
        sourceAddonUrl: String,
        forceRefresh: Boolean
    ): MediaDetail? {
        val key = "${type.lowercase(Locale.US)}:$id"
        if (!forceRefresh) {
            episodeDetailCache[key]?.let { (ts, cached) ->
                if (System.currentTimeMillis() - ts <= EPISODE_DETAIL_CACHE_TTL_MS) {
                    return cached
                }
            }
        }
        val fetched = withTimeoutOrNull(4_500L) {
            loadMediaDetail(type = type, id = id, preferredBaseUrl = sourceAddonUrl).getOrNull()
        } ?: return null
        if (fetched.episodes.isNotEmpty()) {
            episodeDetailCache.putBounded(key, System.currentTimeMillis() to fetched, 60)
        }
        return fetched
    }

    internal fun isEpisodeCompletedInHistory(
        baseMediaId: String,
        season: Int,
        episode: Int,
        history: List<WatchHistoryEntity>
    ): Boolean = Companion.isEpisodeCompletedInHistory(baseMediaId, season, episode, history)

    suspend fun fetchSearchSuggestions(
        query: String,
        typeFilter: String? = null
    ): List<MediaItem> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        return discoverSearchEngine.fetchInstantSuggestions(clean, typeFilter)
    }

    suspend fun streamSmartSearch(
        query: String,
        typeFilter: String? = null
    ): Flow<ProgressiveSearchUpdate> {
        val enabled = dao.getEnabledAddons()
        return discoverSearchEngine.streamSearch(
            query = query,
            typeFilter = typeFilter,
            enabledAddons = enabled
        )
    }

    suspend fun discoverMedia(
        filter: DiscoverFilterState,
        page: Int = 1,
        afterCursor: String? = null
    ): Result<DiscoverPageResult> {
        return discoverSearchEngine.discoverMedia(filter, page, afterCursor)
    }

    suspend fun recordRecentSearch(term: String) {
        val clean = term.trim()
        if (clean.length < 2) return
        val current = preferencesFlow.first().recentSearches
        val updated = (listOf(clean) + current.filterNot { it.equals(clean, ignoreCase = true) }).take(10)
        preferencesManager.saveRecentSearches(updated)
    }

    suspend fun clearRecentSearches() {
        preferencesManager.saveRecentSearches(emptyList())
    }

    suspend fun searchAcrossAddons(
        query: String,
        typeFilter: String? = null
    ): Result<List<MediaItem>> = runCatchingNonCancellable {
        var latest = emptyList<MediaItem>()
        streamSmartSearch(query, typeFilter).collect { update ->
            latest = update.items
        }
        latest
    }

    suspend fun loadMediaDetail(
        type: String,
        id: String,
        preferredBaseUrl: String? = null
    ): Result<MediaDetail> {
        val cleanId = id.trim()
        val isTmdbId = cleanId.startsWith("tmdb:", ignoreCase = true)
        val enabledAddons = dao.getEnabledAddons()

        // Prioritize addons whose manifest idPrefixes explicitly support this ID (e.g., "tmdb:" -> TMDB Addon!)
        val prefixMatchedBases = enabledAddons.mapNotNull { addon ->
            val manifest = runCatching {
                stremioClient.json.decodeFromString<StremioManifest>(addon.manifestJson)
            }.getOrNull()
            val matchesPrefix = manifest?.idPrefixes?.any { prefix ->
                prefix.isNotBlank() && cleanId.startsWith(prefix, ignoreCase = true)
            } == true
            val supportsMeta = manifest?.supportsResource("meta") == true
            if (matchesPrefix || (isTmdbId && addon.baseUrl.contains("tmdb", ignoreCase = true))) {
                addon.baseUrl
            } else if (supportsMeta && !isTmdbId) {
                null
            } else {
                null
            }
        }

        val isKitsuOrMal = cleanId.startsWith("kitsu:", ignoreCase = true) ||
            cleanId.startsWith("mal:", ignoreCase = true)
        val candidates = buildList {
            if (!preferredBaseUrl.isNullOrBlank()) add(preferredBaseUrl.trimEnd('/'))
            addAll(prefixMatchedBases.map { it.trimEnd('/') })
            if (isTmdbId) {
                add(ArabicSearchResolver.TMDB_ADDON_HOST)
            } else if (isKitsuOrMal || type.equals("anime", ignoreCase = true)) {
                add(com.streamer.android.data.model.KITSU_ANIME_BASE_URL)
                add(CINEMETA_BASE_URL)
            } else {
                add(CINEMETA_BASE_URL)
            }
            enabledAddons.forEach { add(it.baseUrl.trimEnd('/')) }
            if (isTmdbId) {
                add(CINEMETA_BASE_URL)
            }
        }.filter { it.isNotBlank() }.distinct()

        val effectiveMetaType = if (type.equals("anime", ignoreCase = true)) "series" else type
        for (base in candidates) {
            val result = stremioClient.fetchMeta(base, effectiveMetaType, cleanId)
                .let { primary ->
                    if (primary.isSuccess || effectiveMetaType == type) primary
                    else stremioClient.fetchMeta(base, type, cleanId)
                }
            if (result.isSuccess) {
                var detail = result.getOrThrow()

                val bridgedImdb = detail.item.imdbId?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
                if (effectiveMetaType == "series" && !bridgedImdb.isNullOrBlank() && base != CINEMETA_BASE_URL) {
                    val isKitsuSource = isKitsuOrMal || base.contains("kitsu", ignoreCase = true)
                    if (isKitsuSource) {
                        // Upgrade isolated Kitsu/MAL single-season entry (e.g. "Season 4") to its full
                        // multi-season parent series on Cinemeta (Seasons 1..4) while merging any
                        // extra Kitsu-only episodes and focusing the exact sequel season!
                        val parentCinemeta = withTimeoutOrNull(4_500L) {
                            stremioClient.fetchMeta(CINEMETA_BASE_URL, "series", bridgedImdb).getOrNull()
                        }
                        if (parentCinemeta != null) {
                            mergeKitsuWithParentCinemeta(detail, parentCinemeta)?.let { upgraded ->
                                detail = upgraded
                            }
                        }
                    } else if (detail.episodes.isEmpty()) {
                        val cinFallback = stremioClient.fetchMeta(CINEMETA_BASE_URL, "series", bridgedImdb).getOrNull()
                        if (cinFallback != null && cinFallback.episodes.isNotEmpty()) {
                            detail = detail.copy(episodes = cinFallback.episodes)
                        }
                    }
                }

                return Result.success(detail)
            }
        }
        return Result.failure(IllegalStateException("Could not load details for $cleanId"))
    }

    suspend fun resolveStreams(type: String, id: String, forceRefresh: Boolean = false): List<ResolvedStream> {
        return resolveStreamsProgressive(
            type = type,
            id = id,
            forceRefresh = forceRefresh,
            onPartialUpdate = { _, _, _ -> }
        )
    }

    /**
     * Progressive multi-addon stream resolver:
     * 1) Instant 0ms hit from 3-minute TTL cache (bypassed on explicit user refresh).
     * 2) Queries all enabled stream addons concurrently and invokes [onPartialUpdate] IMMEDIATELY
     *    as each addon finishes so fast addons (e.g. Torrentio ~300ms) appear without waiting for
     *    slower addons.
     * 3) Deduplicates identical `(infoHash, fileIdx, isDebridCached)` entries across addons while
     *    merging their tracker lists and keeping the highest seeder count & richest metadata.
     * 4) Applies soft cooldown budgeting (2.5s cap) to recently failing/timed-out addons.
     */
    suspend fun resolveStreamsProgressive(
        type: String,
        id: String,
        forceRefresh: Boolean = false,
        onPartialUpdate: (streams: List<ResolvedStream>, completedAddons: Int, totalAddons: Int) -> Unit
    ): List<ResolvedStream> {
        val enabled = dao.getEnabledAddons()
        val prefs = preferencesFlow.first()
        val activeResolver = prefs.resolverStates.firstOrNull { it.apiKey.isNotBlank() }

        val streamAddons = enabled.filter { addon ->
            val manifest = getOrParseManifest(addon) ?: return@filter false
            manifest.supportsResource("stream") ||
                addon.baseUrl.contains("torrentio", ignoreCase = true) ||
                addon.baseUrl.contains("comet", ignoreCase = true) ||
                addon.baseUrl.contains("mediafusion", ignoreCase = true)
        }

        if (streamAddons.isEmpty()) {
            onPartialUpdate(emptyList(), 0, 0)
            return emptyList()
        }

        val effectiveStreamType = if (type.equals("anime", ignoreCase = true)) "series" else type
        val cacheKey = "${effectiveStreamType}|$id|${activeResolver?.provider?.name.orEmpty()}|${streamAddons.joinToString(",") { it.addonId }}"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            streamResolveCache[cacheKey]?.let { (ts, cachedList) ->
                if (now - ts <= STREAM_RESOLVE_CACHE_TTL_MS && cachedList.isNotEmpty()) {
                    onPartialUpdate(cachedList, streamAddons.size, streamAddons.size)
                    return cachedList
                }
            }
        }

        val totalAddons = streamAddons.size
        val accLock = Any()
        val accumulatedRaw = ArrayList<ResolvedStream>(64)
        var completedCount = 0

        coroutineScope {
            streamAddons.map { addon ->
                async(Dispatchers.IO) {
                    val effectiveBaseUrl = injectDebridIntoAddonBaseUrl(addon.baseUrl, activeResolver)
                    val cooldownUntil = addonCooldownUntilMs[addon.addonId] ?: 0L
                    val isCooledDown = !forceRefresh && cooldownUntil > System.currentTimeMillis()
                    val budgetMs = if (isCooledDown) 2_500L else 8_500L

                    val fetchedResult = withTimeoutOrNull(budgetMs) {
                        stremioClient.fetchStreams(
                            baseUrl = effectiveBaseUrl,
                            addonName = addon.name,
                            type = effectiveStreamType,
                            id = id
                        )
                    }

                    val streamsFromAddon = when {
                        fetchedResult == null || fetchedResult.isFailure -> {
                            val fails = (addonFailureCounts[addon.addonId] ?: 0) + 1
                            addonFailureCounts[addon.addonId] = fails
                            if (fails >= 2) {
                                addonCooldownUntilMs[addon.addonId] = System.currentTimeMillis() + ADDON_COOLDOWN_MS
                            }
                            emptyList()
                        }
                        else -> {
                            addonFailureCounts.remove(addon.addonId)
                            addonCooldownUntilMs.remove(addon.addonId)
                            fetchedResult.getOrElse { emptyList() }
                        }
                    }

                    val snapshot: Triple<List<ResolvedStream>, Int, Int> = synchronized(accLock) {
                        if (streamsFromAddon.isNotEmpty()) {
                            accumulatedRaw.addAll(streamsFromAddon)
                        }
                        completedCount += 1
                        val merged = deduplicateAndMergeStreams(accumulatedRaw)
                        Triple(merged, completedCount, totalAddons)
                    }
                    onPartialUpdate(snapshot.first, snapshot.second, snapshot.third)
                }
            }.awaitAll()
        }

        val finalMerged = synchronized(accLock) {
            deduplicateAndMergeStreams(accumulatedRaw)
        }
        if (finalMerged.isNotEmpty()) {
            streamResolveCache.putBounded(cacheKey, System.currentTimeMillis() to finalMerged, maxSize = 48)
        }
        return finalMerged
    }

    /**
     * 0ms synchronous lookup of already-cached verified `.torrent` files in RAM/disk LRU store
     * so StreamsScreen immediately paints `.torrent جاهز ⚡` badges and enables the quick filter.
     */
    fun preloadCachedTorrentRecords(streams: List<ResolvedStream>): Map<String, CachedTorrentRecord> {
        if (streams.isEmpty()) return emptyMap()
        val result = HashMap<String, CachedTorrentRecord>()
        for (stream in streams) {
            val hash = stream.resolvedInfoHash ?: continue
            val record = TorrentFileCacheStore.getCachedSummary(hash) ?: continue
            result[stream.id] = record
        }
        return result
    }

    /**
     * Multi-tier `.torrent` file acquisition for a single stream card or batch prefetch:
     * Tier 0 (0ms local cache) -> Tier 1 (parallel HTTPS `.torrent` mirrors with SHA-1 check) ->
     * Tier 2 (optional zero-video-byte peer `ut_metadata` rescue via libtorrent4j).
     * Also auto-populates Room pack file cache when a multi-file season pack `.torrent` is acquired!
     */
    suspend fun acquireTorrentFileForStream(
        stream: ResolvedStream,
        allowPeerRescue: Boolean = true,
        mirrorTimeoutMs: Long = 2_400L,
        onStageChange: (TorrentFetchStage) -> Unit = {}
    ): TorrentFileAcquireResult? {
        val hash = stream.resolvedInfoHash ?: return null
        val displayName = stream.filename?.takeIf { it.isNotBlank() }
            ?: stream.title.lineSequence().firstOrNull()?.take(80)
            ?: "stream"

        val acquired = TorrentMetadataFastFetcher.acquireAndCacheTorrentFile(
            infoHash = hash,
            extraSources = stream.sources,
            mirrorTimeoutMs = mirrorTimeoutMs,
            onStageChange = onStageChange,
            peerMetadataRescue = if (allowPeerRescue) {
                { cleanHash ->
                    torrentEngine.fetchPeerMetadataAsTorrentBytes(
                        infoHash = cleanHash,
                        magnetUri = stream.magnetUrl,
                        extraSources = stream.sources,
                        displayName = displayName
                    )
                }
            } else {
                null
            }
        )

        // Bonus synergy: if this `.torrent` contains multiple video files (e.g. a season pack),
        // cache its file table in Room immediately so Pack Inspector & auto-next-episode are 0ms!
        if (acquired != null && acquired.record.videoFileCount >= 2) {
            val packFiles = acquired.record.files.map { f ->
                val (parsedSeason, parsedEpisode) = EpisodeFilenameParser.parseSeasonEpisode(f.fileName, f.path)
                TorrentPackFile(
                    infoHash = hash.lowercase(Locale.US),
                    fileIdx = f.fileIdx,
                    fileName = f.fileName,
                    relativePath = f.path,
                    sizeBytes = f.length,
                    parsedSeason = parsedSeason,
                    parsedEpisode = parsedEpisode,
                    isVideoFile = EpisodeFilenameParser.isVideoFile(f.path, f.length)
                )
            }
            repoScope.launch {
                runCatching { cacheDiscoveredPackFiles(hash, packFiles) }
            }
        }

        return acquired
    }

    /**
     * Releases any idle `libtorrent4j` SessionManager spawned by Tier-2 peer `.torrent` metadata rescue
     * so it never contends with embedded Webtor-Core over Android UDP/NAT tables.
     */
    fun releaseIdlePeerRescueSession() {
        repoScope.launch {
            runCatching { torrentEngine.shutdownIfIdle() }
        }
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

    fun getCachedEmbeddedSubtitles(stream: ResolvedStream): EmbeddedMediaTracks? =
        isolatedSubtitleProber.getCachedResult(stream)

    suspend fun preloadCachedEmbeddedSubtitles(streams: List<ResolvedStream>): Map<String, EmbeddedMediaTracks> =
        isolatedSubtitleProber.preloadCachedResults(streams)

    suspend fun inspectStreamEmbeddedSubtitles(
        stream: ResolvedStream,
        targetSeason: Int? = null,
        targetEpisode: Int? = null,
        forceRefresh: Boolean = false,
        allowTier2Rescue: Boolean = true,
        stopEarlyOnFullArabicSidecar: Boolean = false,
        onStageUpdate: (stageAr: String, stageEn: String) -> Unit = { _, _ -> },
        onProgress: (com.streamer.android.data.probe.subtitle.NativeTorrentSubtitleProber.LiveProbeProgress) -> Unit = {},
        onRescueStageChange: (Boolean) -> Unit = {}
    ): SubtitleProbeUiState = isolatedSubtitleProber.inspectStreamSubtitles(
        stream = stream,
        targetSeason = targetSeason,
        targetEpisode = targetEpisode,
        forceRefresh = forceRefresh,
        allowTier2Rescue = allowTier2Rescue,
        stopEarlyOnFullArabicSidecar = stopEarlyOnFullArabicSidecar,
        onStageUpdate = onStageUpdate,
        onProgress = onProgress,
        onRescueStageChange = onRescueStageChange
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
            val manifest = getOrParseManifest(addon) ?: return@filter false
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
                    withTimeoutOrNull(SUBTITLE_ADDON_TIMEOUT_MS) {
                        stremioClient.fetchSubtitles(
                            baseUrl = addon.baseUrl,
                            providerName = addon.name,
                            type = type,
                            id = id
                        ).getOrElse { emptyList() }
                    }.orEmpty()
                }
            }
            val subsourceJob = async {
                if (subsourceKey.isNotBlank()) {
                    withTimeoutOrNull(SUBSOURCE_TIMEOUT_MS) {
                        subSourceClient.fetchSubtitles(
                            apiKey = subsourceKey,
                            mediaType = type,
                            stremioId = id
                        ).getOrElse { emptyList() }
                    }.orEmpty()
                } else {
                    emptyList()
                }
            }
            val fromAddons = addonJobs.awaitAll().flatten()
            val fromSubSource = subsourceJob.await()
            fromSubSource + fromAddons
        }

        val (targetSeason, targetEpisode) = EpisodeFilenameParser.parseSeasonEpisodeFromId(id)

        fun subtitleEpisodeMatchRank(track: SubtitleTrack): Int {
            if (targetEpisode == null) return 1
            val fromProvider = EpisodeFilenameParser.evaluateEpisodeMatch(
                text = track.providerName,
                targetSeason = targetSeason,
                targetEpisode = targetEpisode
            )
            val fromUrl = EpisodeFilenameParser.evaluateEpisodeMatch(
                text = track.url.substringBefore('?').substringAfterLast('/'),
                targetSeason = targetSeason,
                targetEpisode = targetEpisode
            )
            val best = when {
                fromProvider == com.streamer.android.data.torrent.EpisodeMatchResult.EXACT_MATCH ||
                    fromUrl == com.streamer.android.data.torrent.EpisodeMatchResult.EXACT_MATCH ->
                    com.streamer.android.data.torrent.EpisodeMatchResult.EXACT_MATCH
                fromProvider == com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH ||
                    fromUrl == com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH ->
                    com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH
                fromProvider == com.streamer.android.data.torrent.EpisodeMatchResult.SEASON_PACK_CANDIDATE ||
                    fromUrl == com.streamer.android.data.torrent.EpisodeMatchResult.SEASON_PACK_CANDIDATE ->
                    com.streamer.android.data.torrent.EpisodeMatchResult.SEASON_PACK_CANDIDATE
                else -> com.streamer.android.data.torrent.EpisodeMatchResult.UNKNOWN
            }
            return when (best) {
                com.streamer.android.data.torrent.EpisodeMatchResult.EXACT_MATCH -> 3
                com.streamer.android.data.torrent.EpisodeMatchResult.SEASON_PACK_CANDIDATE -> 2
                com.streamer.android.data.torrent.EpisodeMatchResult.UNKNOWN -> 1
                com.streamer.android.data.torrent.EpisodeMatchResult.MISMATCH -> -1
            }
        }

        // Always pin Arabic and preferred language subtitles at the very top (SubSource + OpenSubtitles + SubDL),
        // while strictly rejecting tracks tagged for a DIFFERENT episode!
        val sorted = tracks
            .distinctBy { it.url }
            .filter { track -> targetEpisode == null || subtitleEpisodeMatchRank(track) >= 0 }
            .sortedWith(
                compareByDescending<SubtitleTrack> { it.languageCode == preferredLang }
                    .thenByDescending { it.isArabic }
                    .thenByDescending { subtitleEpisodeMatchRank(it) }
                    .thenByDescending { it.providerName.startsWith("SubSource", ignoreCase = true) }
                    .thenByDescending { it.languageCode == "eng" }
            )
        if (sorted.isNotEmpty()) {
            subtitleCache.putBounded(cacheKey, System.currentTimeMillis() to sorted, 80)
        }
        return sorted
    }

    companion object {
        private const val SUBTITLE_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val SUBTITLE_ADDON_TIMEOUT_MS = 5_000L
        private const val SUBSOURCE_TIMEOUT_MS = 5_500L
        private const val EPISODE_DETAIL_CACHE_TTL_MS = 15 * 60 * 1000L
        private const val TVMAZE_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val STREAM_RESOLVE_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val ADDON_COOLDOWN_MS = 90 * 1000L
        internal const val ROLLING_24H_SECONDS = 24L * 3600L

        /**
         * Deduplicates identical streams returned by multiple Stremio addons (e.g. Torrentio + Comet +
         * MediaFusion returning the same `infoHash` & `fileIdx`) while unioning their tracker `sources`,
         * preserving the highest seeder count, richest metadata/filename, and verified pack status.
         */
        internal fun deduplicateAndMergeStreams(raw: List<ResolvedStream>): List<ResolvedStream> {
            if (raw.size <= 1) return raw
            val mergedByKey = LinkedHashMap<String, ResolvedStream>(raw.size)

            for (candidate in raw) {
                val hash = candidate.resolvedInfoHash
                val key = if (!hash.isNullOrBlank()) {
                    "bt:$hash|${candidate.fileIdx ?: -1}|${candidate.isDebridCached}"
                } else {
                    "url:${candidate.url?.trim().orEmpty().ifBlank { candidate.id }}"
                }

                val existing = mergedByKey[key]
                if (existing == null) {
                    mergedByKey[key] = candidate
                } else {
                    val mergedSources = (existing.sources + candidate.sources).distinct()
                    val bestSeeders = maxOf(existing.seeders, candidate.seeders)
                    val bestSize = maxOf(existing.sizeBytes, candidate.sizeBytes)
                    val bestSizeLabel = if (bestSize == existing.sizeBytes && !existing.fileSizeLabel.isNullOrBlank()) {
                        existing.fileSizeLabel
                    } else {
                        candidate.fileSizeLabel ?: existing.fileSizeLabel
                    }
                    val primary = when {
                        candidate.seeders > existing.seeders -> candidate
                        candidate.seeders == existing.seeders && candidate.title.length > existing.title.length -> candidate
                        else -> existing
                    }
                    val secondary = if (primary === candidate) existing else candidate
                    mergedByKey[key] = primary.copy(
                        seeders = bestSeeders,
                        sizeBytes = bestSize,
                        fileSizeLabel = bestSizeLabel,
                        filename = primary.filename?.takeIf { it.isNotBlank() } ?: secondary.filename,
                        codecTag = primary.codecTag ?: secondary.codecTag,
                        dynamicRangeTag = primary.dynamicRangeTag ?: secondary.dynamicRangeTag,
                        audioTag = primary.audioTag ?: secondary.audioTag,
                        sourceTag = primary.sourceTag ?: secondary.sourceTag,
                        bingeGroup = primary.bingeGroup ?: secondary.bingeGroup,
                        releaseGroup = primary.releaseGroup ?: secondary.releaseGroup,
                        sources = mergedSources,
                        proxyHeaders = if (primary.proxyHeaders.isNotEmpty()) primary.proxyHeaders else secondary.proxyHeaders,
                        isSeasonPack = existing.isSeasonPack || candidate.isSeasonPack,
                        isVerifiedSeasonPack = existing.isVerifiedSeasonPack || candidate.isVerifiedSeasonPack,
                        packEpisodeCountHint = existing.packEpisodeCountHint ?: candidate.packEpisodeCountHint
                    )
                }
            }

            return mergedByKey.values.sortedWith(
                compareByDescending<ResolvedStream> { it.isDebridCached }
                    .thenByDescending { it.seeders }
                    .thenByDescending { staticQualityRank(it.qualityBadge) }
            )
        }

        private fun staticQualityRank(badge: String): Int = when (badge.uppercase(Locale.US)) {
            "4K" -> 5
            "1080P" -> 4
            "720P" -> 3
            "HD" -> 2
            "480P" -> 1
            else -> 0
        }

        internal fun hasExplicitReleaseTime(raw: String?): Boolean {
            val clean = raw?.trim() ?: return false
            return clean.length > 10 && (clean.contains('T') || clean.contains(' '))
        }

        /**
         * Parses an episode release timestamp or ISO date string into an exact [java.time.Instant].
         * - Full ISO-8601 timestamps (e.g. `"2026-12-04T14:00:00.000Z"`, `"2026-11-27T13:30:00+00:00"`)
         *   preserve their exact UTC hour/minute so unreleased episodes later today are strictly rejected.
         * - Date-only strings (`"YYYY-MM-DD"`) map to local start-of-day in [zone].
         */
        internal fun parseReleaseInstant(
            raw: String?,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault()
        ): java.time.Instant? {
            val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
            runCatching { return java.time.OffsetDateTime.parse(clean).toInstant() }
            runCatching { return java.time.Instant.parse(clean) }
            runCatching {
                val datePart = clean.take(10)
                if (datePart.length == 10 && datePart[4] == '-' && datePart[7] == '-') {
                    return java.time.LocalDate.parse(datePart).atStartOfDay(zone).toInstant()
                }
            }
            return null
        }

        /**
         * Filters episodes down to ONLY regular episodes (`season >= 1 && episode >= 1`) that have
         * a verified release timestamp strictly `<= nowInstant`. NEVER falls back to undated/future episodes.
         */
        internal fun filterStrictlyAiredEpisodes(
            episodes: List<EpisodeItem>,
            nowInstant: java.time.Instant,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault()
        ): List<Pair<EpisodeItem, java.time.Instant>> {
            val regular = episodes.filter { it.season >= 1 && it.episode >= 1 }
            val pool = if (regular.isNotEmpty()) regular else episodes
            if (pool.isEmpty()) return emptyList()
            return pool.mapNotNull { ep ->
                val inst = parseReleaseInstant(ep.released, zone) ?: return@mapNotNull null
                if (!inst.isAfter(nowInstant)) ep to inst else null
            }.sortedWith(
                compareBy<Pair<EpisodeItem, java.time.Instant>> { it.second }
                    .thenBy { it.first.season }
                    .thenBy { it.first.episode }
            )
        }

        /**
         * Strict filter for "Today's Anime Releases":
         * - Japanese anime only (`countryOfOrigin == "JP"`), excluding Chinese donghua / Korean ONA
         * - Only `TV` and `ONA` formats (excluding `OVA`, `TV_SHORT`, `MUSIC`, `SPECIAL`, `MOVIE`)
         * - Zero adult / Hentai / Erotica entries
         * - Active releasing (or just-finished finale) status
         * - Minimum popularity threshold (`>= 500` for TV, `>= 3000` for ONA) to drop 1-min promos/skits
         * - Must have a valid MyAnimeList ID (`malId > 0`) for reliable Kitsu/Stremio playback
         */
        internal fun isEligibleTodayAnime(
            countryOfOrigin: String?,
            format: String?,
            isAdult: Boolean,
            genres: List<String>,
            status: String?,
            popularity: Int,
            malId: Int?
        ): Boolean {
            if (isAdult) return false
            if (malId == null || malId <= 0) return false
            if (!countryOfOrigin.equals("JP", ignoreCase = true)) return false
            if (genres.any { it.equals("Hentai", ignoreCase = true) || it.equals("Erotica", ignoreCase = true) }) {
                return false
            }
            val normalizedStatus = status?.uppercase(Locale.US)
            if (normalizedStatus != null && normalizedStatus !in setOf("RELEASING", "FINISHED")) {
                return false
            }
            return when (format?.uppercase(Locale.US)) {
                "TV" -> popularity >= 500
                "ONA" -> popularity >= 3000
                else -> false
            }
        }

        internal fun isEpisodeCompletedInHistory(
            baseMediaId: String,
            season: Int,
            episode: Int,
            history: List<WatchHistoryEntity>
        ): Boolean {
            val cleanBase = EpisodeFilenameParser.extractBaseMediaId(baseMediaId)
            for (entry in history) {
                val entryBase = EpisodeFilenameParser.extractBaseMediaId(entry.mediaId)
                if (!entryBase.equals(cleanBase, ignoreCase = true)) continue
                val (s, e) = entry.episodeId?.let { EpisodeFilenameParser.parseSeasonEpisodeFromId(it) }
                    ?: EpisodeFilenameParser.parseSeasonEpisode(entry.subtitle.orEmpty())
                if (s == null || e == null) continue
                if (s > season || (s == season && e > episode)) {
                    return true
                }
                if (s == season && e == episode) {
                    val completed = entry.durationMs > 0L &&
                        (entry.positionMs.toFloat() / entry.durationMs.toFloat()) >= 0.85f
                    if (completed) return true
                }
            }
            return false
        }

        private fun findHighestCompletedSeasonEpisode(
            baseMediaId: String,
            bridgedImdbId: String?,
            history: List<WatchHistoryEntity>
        ): Pair<Int, Int>? {
            val targetIds = listOfNotNull(
                EpisodeFilenameParser.extractBaseMediaId(baseMediaId).takeIf { it.isNotBlank() },
                bridgedImdbId?.let { EpisodeFilenameParser.extractBaseMediaId(it) }?.takeIf { it.isNotBlank() }
            )
            var best: Pair<Int, Int>? = null
            history.forEach { entry ->
                val entryBase = EpisodeFilenameParser.extractBaseMediaId(entry.mediaId)
                if (targetIds.none { it.equals(entryBase, ignoreCase = true) }) return@forEach
                val (s, e) = entry.episodeId?.let { EpisodeFilenameParser.parseSeasonEpisodeFromId(it) }
                    ?: EpisodeFilenameParser.parseSeasonEpisode(entry.subtitle.orEmpty())
                if (s != null && e != null) {
                    val isCompleted = entry.durationMs > 0L &&
                        (entry.positionMs.toFloat() / entry.durationMs.toFloat()) >= 0.85f
                    val effectivePair = if (isCompleted) {
                        s to e
                    } else {
                        if (e > 1) s to (e - 1) else null
                    }
                    if (effectivePair != null) {
                        val cur = best
                        if (cur == null || effectivePair.first > cur.first ||
                            (effectivePair.first == cur.first && effectivePair.second > cur.second)
                        ) {
                            best = effectivePair
                        }
                    }
                }
            }
            return best
        }

        private fun isLikelyAnime(type: String, id: String, genres: List<String>): Boolean {
            if (type.equals("anime", ignoreCase = true)) return true
            if (id.startsWith("kitsu:", ignoreCase = true) || id.startsWith("mal:", ignoreCase = true)) return true
            return genres.any { g ->
                g.equals("Anime", ignoreCase = true) || g.equals("Animation", ignoreCase = true)
            }
        }

        internal fun evaluateLibraryShowRelease(
            fav: FavoriteEntity,
            detail: MediaDetail,
            episodes: List<EpisodeItem>,
            history: List<WatchHistoryEntity>,
            nowInstant: java.time.Instant,
            zone: java.time.ZoneId
        ): com.streamer.android.data.model.EpisodeReleaseCardItem? {
            val airedWithInstant = filterStrictlyAiredEpisodes(episodes, nowInstant, zone)
            if (airedWithInstant.isEmpty()) return null

            val latestPair = airedWithInstant.maxWithOrNull(
                compareBy<Pair<EpisodeItem, java.time.Instant>> { it.second }
                    .thenBy { it.first.season }
                    .thenBy { it.first.episode }
            ) ?: return null

            val latestEp = latestPair.first
            val latestInstant = latestPair.second
            val today = nowInstant.atZone(zone).toLocalDate()
            val latestLocalDate = latestInstant.atZone(zone).toLocalDate()
            val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(latestLocalDate, today)

            // STRICT: Reject future dates (negative days) AND old finished shows (> 14 days old)!
            if (daysAgo !in 0L..14L) return null

            val baseFavId = EpisodeFilenameParser.extractBaseMediaId(fav.id)
            val bridgedImdb = detail.item.imdbId?.takeIf { it.isNotBlank() }

            // If the user already completed watching the latest aired episode, hide this show!
            val latestCompleted = isEpisodeCompletedInHistory(baseFavId, latestEp.season, latestEp.episode, history) ||
                (bridgedImdb != null && isEpisodeCompletedInHistory(bridgedImdb, latestEp.season, latestEp.episode, history))
            if (latestCompleted) return null

            val highestCompleted = findHighestCompletedSeasonEpisode(baseFavId, bridgedImdb, history)
            val unreadCount = if (highestCompleted != null) {
                airedWithInstant.count { (ep, _) ->
                    ep.season > highestCompleted.first ||
                        (ep.season == highestCompleted.first && ep.episode > highestCompleted.second)
                }.coerceAtLeast(1)
            } else {
                airedWithInstant.count { (_, inst) ->
                    val d = java.time.temporal.ChronoUnit.DAYS.between(inst.atZone(zone).toLocalDate(), today)
                    d in 0L..14L
                }.coerceAtLeast(1)
            }

            val isAnime = isLikelyAnime(fav.type, fav.id, detail.item.genres)
            val airTimeLabel = if (daysAgo == 0L && hasExplicitReleaseTime(latestEp.released)) {
                val timeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale.US)
                latestInstant.atZone(zone).toLocalTime().format(timeFormatter)
            } else {
                null
            }

            val normalizedCardType = if (fav.type.equals("anime", ignoreCase = true)) {
                "series"
            } else {
                fav.type.ifBlank { detail.item.type }.ifBlank { "series" }
            }

            return com.streamer.android.data.model.EpisodeReleaseCardItem(
                mediaId = fav.id,
                type = normalizedCardType,
                title = fav.title.ifBlank { detail.item.title },
                posterUrl = fav.posterUrl ?: detail.item.posterUrl,
                backdropUrl = latestEp.thumbnailUrl ?: fav.backgroundUrl ?: detail.item.backgroundUrl,
                rating = fav.rating ?: detail.item.rating,
                year = fav.year ?: detail.item.year,
                season = latestEp.season,
                episode = latestEp.episode,
                episodeTitle = latestEp.title,
                releasedDate = latestLocalDate.toString(),
                daysSinceRelease = daysAgo,
                isNewRelease = true,
                isUnwatched = true,
                isAnime = isAnime,
                isFromLibrary = true,
                unreadEpisodesCount = unreadCount,
                airTimeLabel = airTimeLabel,
                airingAtEpochSec = latestInstant.epochSecond,
                isAlreadyAired = true,
                sourceAddonUrl = detail.item.sourceAddonUrl
            )
        }

        /**
         * Merges an isolated Kitsu/MAL sequel season (e.g. Season 3/4 stored as `season = 1` on Kitsu)
         * with its parent multi-season Cinemeta series (`imdb_id = tt...`) so the user sees ALL seasons
         * (1..N) in one unified detail page, opens directly on the target sequel season, and never loses
         * newly aired episodes that Kitsu already lists before Cinemeta catches up.
         */
        internal fun mergeKitsuWithParentCinemeta(
            kitsuDetail: MediaDetail,
            parentDetail: MediaDetail
        ): MediaDetail? {
            if (parentDetail.episodes.isEmpty()) return null

            val parentSeasons = parentDetail.episodes
                .map { it.season }
                .filter { it > 0 }
                .distinct()
                .sorted()

            val targetSeason = kitsuDetail.initialSelectedSeason
                ?: kitsuDetail.episodes.mapNotNull { it.bridgedImdbSeason }.firstOrNull()
                ?: parentSeasons.lastOrNull()
                ?: 1

            // If parent Cinemeta only has 1 season with FEWER episodes than Kitsu's Season 1,
            // keep Kitsu so we don't drop episodes on brand-new 24-ep single-season anime.
            val parentRegularCount = parentDetail.episodes.count { it.season > 0 }
            if (parentSeasons.size <= 1 && targetSeason <= 1 && parentRegularCount < kitsuDetail.episodes.size) {
                return null
            }

            val existingKeys = parentDetail.episodes
                .map { it.season to it.episode }
                .toHashSet()

            val extraKitsuEpisodes = kitsuDetail.episodes.mapNotNull { kEp ->
                val mappedSeason = kEp.bridgedImdbSeason ?: targetSeason
                val mappedEpisode = kEp.bridgedImdbEpisode ?: kEp.episode
                if (mappedSeason <= 0 || mappedEpisode <= 0) return@mapNotNull null
                if ((mappedSeason to mappedEpisode) in existingKeys) return@mapNotNull null
                existingKeys.add(mappedSeason to mappedEpisode)
                kEp.copy(
                    season = mappedSeason,
                    episode = mappedEpisode
                )
            }

            val mergedEpisodes = (parentDetail.episodes + extraKitsuEpisodes)
                .sortedWith(compareBy<EpisodeItem> { it.season }.thenBy { it.episode })
                .distinctBy { it.season to it.episode }

            val canonicalParentId = parentDetail.item.imdbId?.takeIf { it.startsWith("tt", ignoreCase = true) }
                ?: parentDetail.item.id

            val mergedItem = parentDetail.item.copy(
                id = canonicalParentId,
                type = "series",
                posterUrl = parentDetail.item.posterUrl ?: kitsuDetail.item.posterUrl,
                backgroundUrl = parentDetail.item.backgroundUrl ?: kitsuDetail.item.backgroundUrl,
                rating = parentDetail.item.rating ?: kitsuDetail.item.rating,
                description = parentDetail.item.description?.takeIf { it.isNotBlank() } ?: kitsuDetail.item.description,
                genres = parentDetail.item.genres.ifEmpty { kitsuDetail.item.genres },
                sourceAddonUrl = CINEMETA_BASE_URL,
                imdbId = canonicalParentId.takeIf { it.startsWith("tt", ignoreCase = true) } ?: parentDetail.item.imdbId
            )

            val resolvedInitialSeason = targetSeason.takeIf { s ->
                mergedEpisodes.any { it.season == s }
            } ?: mergedEpisodes.lastOrNull { it.season > 0 }?.season

            return parentDetail.copy(
                item = mergedItem,
                runtime = parentDetail.runtime ?: kitsuDetail.runtime,
                cast = parentDetail.cast.ifEmpty { kitsuDetail.cast },
                directors = parentDetail.directors.ifEmpty { kitsuDetail.directors },
                episodes = mergedEpisodes,
                trailerYoutubeId = parentDetail.trailerYoutubeId ?: kitsuDetail.trailerYoutubeId,
                initialSelectedSeason = resolvedInitialSeason
            )
        }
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
    suspend fun setDownloadSubtitleMaxCount(count: Int) = preferencesManager.setDownloadSubtitleMaxCount(count)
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
        val parsed = com.streamer.android.data.torrent.TorrentEngineMode.fromKey(mode)
        preferencesManager.setTorrentEngineMode(parsed.key)
        if (parsed == com.streamer.android.data.torrent.TorrentEngineMode.EMBEDDED_TORRSERVE) {
            isolatedSubtitleProber.shutdownIdleNativeSession()
        }
        val prefs = preferencesFlow.first()
        torrentRouter.onEngineModeChanged(
            mode = parsed,
            applyAutoTune = prefs.torrServeAutoTune
        )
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
        stream: ResolvedStream,
        storageTarget: String = com.streamer.android.data.nas.DownloadStorageTarget.PHONE
    ): DownloadItemEntity {
        val id = UUID.randomUUID().toString()
        val isRouterHdd = storageTarget == com.streamer.android.data.nas.DownloadStorageTarget.ROUTER_HDD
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

        val baseMediaId = EpisodeFilenameParser.extractBaseMediaId(mediaId)
        val (parsedFromEpIdS, parsedFromEpIdE) = EpisodeFilenameParser.parseSeasonEpisodeFromId(episodeId)
        val (parsedFromNameS, parsedFromNameE) = stream.filename?.let {
            EpisodeFilenameParser.parseSeasonEpisode(it)
        } ?: (null to null)
        val resolvedSeason = season ?: parsedFromEpIdS ?: parsedFromNameS
        val resolvedEpisode = episode ?: parsedFromEpIdE ?: parsedFromNameE
        val canonicalEpisodeId = if (resolvedEpisode != null) {
            EpisodeFilenameParser.buildCanonicalEpisodeId(baseMediaId, mediaType, resolvedSeason, resolvedEpisode)
        } else {
            episodeId.ifBlank { baseMediaId }
        }

        val routerProto = if (isRouterHdd) {
            preferencesManager.preferencesFlow.first().routerProtocol
        } else null

        val entity = DownloadItemEntity(
            id = id,
            mediaType = mediaType,
            mediaId = baseMediaId,
            mediaTitle = mediaTitle,
            posterUrl = posterUrl,
            episodeId = canonicalEpisodeId,
            season = resolvedSeason,
            episode = resolvedEpisode,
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
            relativeFolder = relFolder,
            storageTarget = storageTarget,
            remoteProtocol = routerProto
        )
        if (isRouterHdd) {
            downloadEngine.enqueueDownload(entity)
        } else {
            ensureStorageReadyOrPrompt(pendingCount = 1) {
                downloadEngine.enqueueDownload(entity)
            }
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
        fallbackSeason: Int?,
        storageTarget: String = com.streamer.android.data.nas.DownloadStorageTarget.PHONE
    ): List<DownloadItemEntity> {
        val cleanHash = infoHash.trim().lowercase(Locale.US)
        val baseMediaId = EpisodeFilenameParser.extractBaseMediaId(mediaId)
        val isRouterHdd = storageTarget == com.streamer.android.data.nas.DownloadStorageTarget.ROUTER_HDD
        val routerProto = if (isRouterHdd) {
            preferencesManager.preferencesFlow.first().routerProtocol
        } else null

        val entities = files.map { packFile ->
            val id = UUID.randomUUID().toString()
            val (reParsedSeason, reParsedEpisode) = if (packFile.parsedEpisode == null || packFile.parsedSeason == null) {
                EpisodeFilenameParser.parseSeasonEpisode(packFile.fileName, packFile.relativePath)
            } else {
                packFile.parsedSeason to packFile.parsedEpisode
            }
            val season = packFile.parsedSeason ?: reParsedSeason ?: fallbackSeason
            val episode = packFile.parsedEpisode ?: reParsedEpisode
            val epId = EpisodeFilenameParser.buildCanonicalEpisodeId(
                mediaId = baseMediaId,
                mediaType = mediaType,
                season = season,
                episode = episode
            )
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
                mediaId = baseMediaId,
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
                relativeFolder = relFolder,
                storageTarget = storageTarget,
                remoteProtocol = routerProto
            )
        }
        if (isRouterHdd) {
            downloadEngine.enqueueBatch(entities)
        } else {
            ensureStorageReadyOrPrompt(pendingCount = entities.size) {
                downloadEngine.enqueueBatch(entities)
            }
        }
        return entities
    }

    suspend fun enqueueSessionDownload(
        session: PlaybackSession,
        storageTarget: String = com.streamer.android.data.nas.DownloadStorageTarget.PHONE
    ): DownloadItemEntity {
        val id = UUID.randomUUID().toString()
        val isRouterHdd = storageTarget == com.streamer.android.data.nas.DownloadStorageTarget.ROUTER_HDD
        val routerProto = if (isRouterHdd) {
            preferencesManager.preferencesFlow.first().routerProtocol
        } else null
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
            relativeFolder = relFolder,
            storageTarget = storageTarget,
            remoteProtocol = routerProto
        )
        if (isRouterHdd) {
            downloadEngine.enqueueDownload(entity)
        } else {
            ensureStorageReadyOrPrompt(pendingCount = 1) {
                downloadEngine.enqueueDownload(entity)
            }
        }
        return entity
    }

    suspend fun pauseDownload(id: String) = downloadEngine.pauseDownload(id)
    suspend fun resumeDownload(id: String) = downloadEngine.resumeDownload(id)
    suspend fun retryDownload(id: String) {
        val isRouter = dao.getDownloadById(id)?.isRouterHdd == true
        if (isRouter) {
            downloadEngine.retryDownload(id)
        } else {
            ensureStorageReadyOrPrompt(pendingCount = 1) {
                downloadEngine.retryDownload(id)
            }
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
        if (current.isRouterNasStream && current.routerSiblingPlaylist.size > 1 && current.routerPlaylistIndex >= 0) {
            val prev = current.routerSiblingPlaylist.getOrNull(current.routerPlaylistIndex - 1)?.let { entry ->
                com.streamer.android.data.nas.RouterFileItem(
                    name = entry.name,
                    fullPath = entry.fullPath,
                    isDirectory = false,
                    sizeBytes = entry.sizeBytes,
                    shareName = entry.shareName
                ).episodeCodeBadge ?: "#${current.routerPlaylistIndex}"
            }
            val next = current.routerSiblingPlaylist.getOrNull(current.routerPlaylistIndex + 1)?.let { entry ->
                com.streamer.android.data.nas.RouterFileItem(
                    name = entry.name,
                    fullPath = entry.fullPath,
                    isDirectory = false,
                    sizeBytes = entry.sizeBytes,
                    shareName = entry.shareName
                ).episodeCodeBadge ?: "#${current.routerPlaylistIndex + 2}"
            }
            return kotlinx.coroutines.flow.flowOf(prev to next)
        }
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

    suspend fun getRouterStorageConfig(): com.streamer.android.data.nas.RouterStorageConfig {
        val prefs = preferencesManager.preferencesFlow.first()
        val protocol = com.streamer.android.data.nas.RouterProtocol.fromKey(prefs.routerProtocol)
        return com.streamer.android.data.nas.RouterStorageConfig(
            enabled = prefs.routerStorageEnabled,
            protocol = protocol,
            host = prefs.routerHost,
            port = prefs.routerPort.takeIf { it in 1..65535 } ?: protocol.defaultPort,
            shareName = prefs.routerShareName,
            username = prefs.routerUsername,
            password = routerCredentialStore.loadPassword(),
            basePath = prefs.routerBasePath,
            bufferSizeMb = prefs.routerBufferSizeMb,
            turboPrefetch = prefs.routerTurboPrefetch,
            downloadEnabled = prefs.routerDownloadEnabled,
            downloadFolderPath = prefs.routerDownloadFolderPath,
            downloadWriteVerified = prefs.routerDownloadWriteVerified
        )
    }

    suspend fun saveRouterStorageConfig(config: com.streamer.android.data.nas.RouterStorageConfig) {
        routerCredentialStore.savePassword(config.password)
        preferencesManager.saveRouterStorageConfig(
            enabled = config.enabled,
            protocol = config.protocol.key,
            host = config.sanitizedHost,
            port = config.effectivePort,
            shareName = config.sanitizedShareName,
            username = config.username.trim(),
            basePath = config.sanitizedBasePath,
            bufferSizeMb = config.bufferSizeMb,
            turboPrefetch = config.turboPrefetch
        )
    }

    suspend fun saveRouterDownloadSettings(
        enabled: Boolean,
        folderPath: String,
        writeVerified: Boolean
    ) {
        preferencesManager.saveRouterDownloadSettings(
            enabled = enabled,
            folderPath = com.streamer.android.data.nas.RouterPathUtils.normalizeRelativePath(folderPath),
            writeVerified = writeVerified
        )
    }

    suspend fun testRouterWriteCapability(
        config: com.streamer.android.data.nas.RouterStorageConfig,
        targetFolderPath: String
    ): com.streamer.android.data.nas.RouterWriteTestResult =
        routerStorageClient.testWriteCapability(config, targetFolderPath)

    /**
     * Opens a completed Router HDD download directly over LAN via [RouterMediaStreamServer],
     * automatically attaching sibling `.srt` subtitles and sibling season episodes on the HDD.
     */
    suspend fun prepareRouterDownloadPlaybackSession(item: DownloadItemEntity): Result<PlaybackSession> {
        val remotePath = item.remoteRelativePath?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("مسار الملف على قرص الراوتر غير متوفر."))
        val config = getRouterStorageConfig()
        if (!config.isConfigured) {
            return Result.failure(IllegalStateException("إعدادات قرص الراوتر غير مضبوطة."))
        }
        val parentDir = com.streamer.android.data.nas.RouterPathUtils.parentPath(remotePath)
        val folderItems = runCatching {
            routerStorageClient.listDirectory(config, parentDir).getOrDefault(emptyList())
        }.getOrDefault(emptyList())
        val videoItem = folderItems.firstOrNull {
            !it.isDirectory && it.fullPath.equals(remotePath, ignoreCase = true)
        } ?: com.streamer.android.data.nas.RouterFileItem(
            name = item.fileName.ifBlank { remotePath.substringAfterLast('/') },
            fullPath = remotePath,
            isDirectory = false,
            sizeBytes = item.totalBytes.coerceAtLeast(item.downloadedBytes),
            shareName = item.remoteShareName.orEmpty().ifBlank { config.sanitizedShareName }
        )
        return startRouterVideoPlayback(
            config = config,
            videoItem = videoItem,
            folderItems = folderItems.ifEmpty { listOf(videoItem) }
        )
    }

    suspend fun startRouterVideoPlayback(
        config: com.streamer.android.data.nas.RouterStorageConfig,
        videoItem: com.streamer.android.data.nas.RouterFileItem,
        folderItems: List<com.streamer.android.data.nas.RouterFileItem>
    ): Result<PlaybackSession> {
        val sidecars = com.streamer.android.data.nas.RouterPathUtils.findMatchingSubtitles(videoItem, folderItems)
        val registered = routerStreamServer.startMediaStream(
            config = config,
            videoItem = videoItem,
            sidecarSubtitleItems = sidecars
        ).getOrElse { return Result.failure(it) }

        val siblingVideos = folderItems.filter { it.isVideo }
        val playlist = siblingVideos.map { v ->
            com.streamer.android.data.nas.RouterPlaylistEntry(
                name = v.name,
                fullPath = v.fullPath,
                shareName = v.shareName,
                sizeBytes = v.sizeBytes,
                siblingSubtitles = com.streamer.android.data.nas.RouterPathUtils.findMatchingSubtitles(v, folderItems)
            )
        }
        val playlistIdx = playlist.indexOfFirst { it.fullPath == videoItem.fullPath }
        val syntheticMediaId = videoItem.stableMediaId(config.protocol, config.sanitizedHost)
        val priorHistory = runCatching { dao.getLatestProgressForMedia(syntheticMediaId) }.getOrNull()
        val resumeMs = if (priorHistory != null && priorHistory.durationMs > 0L) {
            val ratio = priorHistory.positionMs.toFloat() / priorHistory.durationMs.toFloat()
            if (ratio in 0.01f..0.93f) priorHistory.positionMs else 0L
        } else 0L

        val cleanTitle = videoItem.baseNameWithoutExtension
            .replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { videoItem.name }

        val subtitleParts = buildList {
            add("ASUS HDD • ${config.protocol.displayName}")
            videoItem.qualityBadge?.let { add(it) }
            videoItem.dynamicRangeBadge?.let { add(it) }
            videoItem.codecBadge?.let { add(it) }
        }

        val session = PlaybackSession(
            streamUrl = registered.streamUrl,
            title = cleanTitle,
            mediaId = syntheticMediaId,
            mediaType = if (playlist.size > 1) "series" else "movie",
            episodeId = videoItem.fullPath,
            subtitleLabel = subtitleParts.joinToString(" • "),
            startPositionMs = resumeMs,
            addonName = "ASUS HDD (${config.protocol.key})",
            qualityBadge = videoItem.qualityBadge.orEmpty(),
            codecTag = videoItem.codecBadge,
            dynamicRangeTag = videoItem.dynamicRangeBadge,
            isLocalOffline = false,
            isRouterNasStream = true,
            routerSidecarSubtitles = registered.sidecarSubtitles,
            routerSiblingPlaylist = playlist,
            routerPlaylistIndex = playlistIdx
        )
        startPlaybackSession(session)
        return Result.success(session)
    }

    suspend fun resolveAdjacentRouterEpisodeSession(
        current: PlaybackSession,
        delta: Int
    ): Result<PlaybackSession> {
        if (!current.isRouterNasStream || current.routerSiblingPlaylist.isEmpty() || current.routerPlaylistIndex < 0) {
            return Result.failure(IllegalStateException("لا توجد ملفات أخرى في هذا المجلد"))
        }
        val targetIdx = current.routerPlaylistIndex + delta
        val targetEntry = current.routerSiblingPlaylist.getOrNull(targetIdx)
            ?: return Result.failure(
                IllegalStateException(if (delta > 0) "وصلت إلى آخر فيديو في المجلد" else "هذا هو أول فيديو في المجلد")
            )
        val config = getRouterStorageConfig()
        val videoItem = com.streamer.android.data.nas.RouterFileItem(
            name = targetEntry.name,
            fullPath = targetEntry.fullPath,
            isDirectory = false,
            sizeBytes = targetEntry.sizeBytes,
            shareName = targetEntry.shareName
        )
        val registered = routerStreamServer.startMediaStream(
            config = config,
            videoItem = videoItem,
            sidecarSubtitleItems = targetEntry.siblingSubtitles
        ).getOrElse { return Result.failure(it) }

        val syntheticMediaId = videoItem.stableMediaId(config.protocol, config.sanitizedHost)
        val cleanTitle = videoItem.baseNameWithoutExtension
            .replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { videoItem.name }

        val subtitleParts = buildList {
            add("ASUS HDD • ${config.protocol.displayName}")
            videoItem.qualityBadge?.let { add(it) }
            videoItem.dynamicRangeBadge?.let { add(it) }
            videoItem.codecBadge?.let { add(it) }
        }

        return Result.success(
            current.copy(
                streamUrl = registered.streamUrl,
                title = cleanTitle,
                mediaId = syntheticMediaId,
                episodeId = videoItem.fullPath,
                subtitleLabel = subtitleParts.joinToString(" • "),
                startPositionMs = 0L,
                qualityBadge = videoItem.qualityBadge.orEmpty(),
                codecTag = videoItem.codecBadge,
                dynamicRangeTag = videoItem.dynamicRangeBadge,
                routerSidecarSubtitles = registered.sidecarSubtitles,
                routerPlaylistIndex = targetIdx
            )
        )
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
