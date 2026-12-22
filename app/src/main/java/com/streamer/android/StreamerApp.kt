package com.streamer.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.DownloadStorageManager
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDatabase
import com.streamer.android.data.power.AppResourceGovernor
import com.streamer.android.data.power.StorageCacheCleaner
import com.streamer.android.data.probe.AdaptiveTelemetryAndTopsis
import com.streamer.android.data.probe.StreamSpeedAndTrackProber
import com.streamer.android.data.probe.subtitle.IsolatedSubtitleProber
import com.streamer.android.data.probe.subtitle.NativeTorrentSubtitleProber
import com.streamer.android.data.probe.subtitle.PrimaryP2pHeaderProber
import com.streamer.android.data.probe.subtitle.TrackCacheStore
import com.streamer.android.data.probe.subtitle.WebtorSubtitleRescueProvider
import com.streamer.android.data.local.StreamTrackCacheEntity
import com.streamer.android.data.model.EmbeddedMediaTracks
import com.streamer.android.data.remote.ArabicSearchResolver
import com.streamer.android.data.remote.DiscoverSearchEngine
import com.streamer.android.data.remote.JustWatchGraphqlClient
import com.streamer.android.data.remote.MediaEnrichmentClient
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.remote.SubSourceApiClient
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.EmbeddedTorrServerManager
import com.streamer.android.data.torrent.TorrServerClient
import com.streamer.android.data.torrent.TorrentBackendRouter
import com.streamer.android.data.torrent.TorrentEngineMode
import com.streamer.android.data.torrent.TorrentStreamState
import com.streamer.android.data.nas.RouterCredentialStore
import com.streamer.android.data.nas.RouterMediaStreamServer
import com.streamer.android.data.nas.RouterStorageClient
import com.streamer.android.data.torrent.TorrentStreamingEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class StreamerApp : Application(), ImageLoaderFactory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startedActivityCount = AtomicInteger(0)
    @Volatile private var coilInitialized = false

    val database by lazy { StreamerDatabase.getInstance(this) }
    val preferencesManager by lazy { PreferencesManager(this) }
    val stremioClient by lazy { StremioApiClient() }
    val resolverClient by lazy { ResolverAndTraktClient(stremioClient.okHttpClient) }
    val subSourceClient by lazy { SubSourceApiClient(stremioClient.okHttpClient) }
    val mediaEnrichmentClient by lazy { MediaEnrichmentClient(stremioClient.okHttpClient) }
    val arabicSearchResolver by lazy { ArabicSearchResolver(stremioClient.okHttpClient, stremioClient.json) }
    val justWatchClient by lazy { JustWatchGraphqlClient(stremioClient.okHttpClient, stremioClient.json) }
    val discoverSearchEngine by lazy { DiscoverSearchEngine(stremioClient, justWatchClient, arabicSearchResolver) }
    val torrentEngine by lazy { TorrentStreamingEngine(this) }
    val torrServerClient by lazy { TorrServerClient(stremioClient.okHttpClient) }
    val embeddedTorrServer by lazy {
        EmbeddedTorrServerManager(
            context = this,
            torrServerClient = torrServerClient
        )
    }
    val torrentRouter by lazy {
        TorrentBackendRouter(
            builtinBackend = torrentEngine,
            torrServerClient = torrServerClient,
            embeddedTorrServer = embeddedTorrServer,
            engineModeProvider = {
                val prefs = preferencesManager.preferencesFlow.first()
                TorrentEngineMode.fromKey(prefs.torrentEngineMode)
            },
            torrServeUrlProvider = {
                preferencesManager.preferencesFlow.first().torrServeUrl
            },
            torrServeAutoTuneProvider = {
                preferencesManager.preferencesFlow.first().torrServeAutoTune
            }
        )
    }
    val subtitleParser by lazy { SubtitleParserEngine(stremioClient.okHttpClient) }
    val downloadStorageManager by lazy { DownloadStorageManager(this) }
    val adaptiveTelemetry by lazy { AdaptiveTelemetryAndTopsis(database.streamerDao()) }
    val routerCredentialStore by lazy { RouterCredentialStore(this) }
    val routerStorageClient by lazy { RouterStorageClient() }
    val routerStreamServer by lazy { RouterMediaStreamServer(routerStorageClient) }

    val downloadOkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 64
        }
        // High-BDP TCP SocketFactory: enlarges kernel SO_RCVBUF (512 KB) and enables TCP_NODELAY
        // so parallel multi-segment Range sockets saturate fast Wi-Fi & 5G links cleanly.
        val tunedSocketFactory = object : javax.net.SocketFactory() {
            private val delegate = getDefault()
            private fun tune(socket: java.net.Socket): java.net.Socket {
                runCatching { socket.receiveBufferSize = 512 * 1024 }
                runCatching { socket.tcpNoDelay = true }
                return socket
            }
            override fun createSocket(): java.net.Socket = tune(delegate.createSocket())
            override fun createSocket(host: String?, port: Int): java.net.Socket = tune(delegate.createSocket(host, port))
            override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int): java.net.Socket =
                tune(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: java.net.InetAddress?, port: Int): java.net.Socket =
                tune(delegate.createSocket(host, port))
            override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int): java.net.Socket =
                tune(delegate.createSocket(address, port, localAddress, localPort))
        }
        okhttp3.OkHttpClient.Builder()
            // CRITICAL FOR MULTI-SEGMENT DOWNLOAD SPEED:
            // Force HTTP/1.1 so all 16 parallel Range workers open 16 genuinely independent TCP sockets
            // with separate congestion windows instead of fighting over ONE HTTP/2 multiplexed TCP socket!
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .socketFactory(tunedSocketFactory)
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(32, 3, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val streamProber by lazy {
        StreamSpeedAndTrackProber(
            context = this,
            baseOkHttpClient = stremioClient.okHttpClient,
            telemetry = adaptiveTelemetry
        )
    }

    val nativeSubtitleProber by lazy {
        NativeTorrentSubtitleProber(
            context = this,
            maxConcurrentProbes = NativeTorrentSubtitleProber.DEFAULT_MAX_CONCURRENT_PROBES
        )
    }

    val isolatedSubtitleProber by lazy {
        val dao = database.streamerDao()
        val json = stremioClient.json
        val roomTrackCacheStore = object : TrackCacheStore {
            private val ttlMs = 7L * 24L * 60L * 60L * 1000L

            override suspend fun load(cacheKey: String): EmbeddedMediaTracks? {
                val row = dao.getStreamTrackCache(cacheKey) ?: return null
                if (System.currentTimeMillis() - row.inspectedAt > ttlMs) return null
                if (row.tracksJson.isBlank()) return null
                return runCatching {
                    json.decodeFromString(EmbeddedMediaTracks.serializer(), row.tracksJson)
                }.getOrNull()
            }

            override suspend fun loadBatch(cacheKeys: List<String>): Map<String, EmbeddedMediaTracks> {
                if (cacheKeys.isEmpty()) return emptyMap()
                val now = System.currentTimeMillis()
                val out = LinkedHashMap<String, EmbeddedMediaTracks>(cacheKeys.size)
                cacheKeys.distinct().chunked(400).forEach { chunk ->
                    val rows = dao.getStreamTrackCaches(chunk)
                    rows.forEach { row ->
                        if (now - row.inspectedAt <= ttlMs && row.tracksJson.isNotBlank()) {
                            runCatching {
                                json.decodeFromString(EmbeddedMediaTracks.serializer(), row.tracksJson)
                            }.getOrNull()?.let { decoded ->
                                out[row.cacheKey] = decoded
                            }
                        }
                    }
                }
                return out
            }

            override suspend fun save(cacheKey: String, tracks: EmbeddedMediaTracks) {
                val encoded = runCatching {
                    json.encodeToString(EmbeddedMediaTracks.serializer(), tracks)
                }.getOrNull() ?: return
                dao.upsertStreamTrackCache(
                    StreamTrackCacheEntity(
                        cacheKey = cacheKey,
                        containerFormat = tracks.containerFormat,
                        tracksJson = encoded,
                        hasArabicSubtitle = tracks.hasArabicSubtitle,
                        subtitleCount = tracks.subtitleTracks.size,
                        inspectedAt = System.currentTimeMillis()
                    )
                )
            }
        }

        IsolatedSubtitleProber(
            primaryP2pProber = PrimaryP2pHeaderProber { infoHash, stream, targetSeason, targetEpisode, stopEarlyOnFullArabicSidecar, onProgress ->
                val mode = TorrentEngineMode.fromKey(preferencesManager.preferencesFlow.first().torrentEngineMode)
                if (mode == TorrentEngineMode.EMBEDDED_TORRSERVE) {
                    // Strict Webtor-only lock: never launch libtorrent4j!
                    com.streamer.android.data.probe.subtitle.NativeTorrentSubtitleProber.NativeProbeResult.EngineUnavailable
                } else {
                    nativeSubtitleProber.probeTorrent(
                        infoHash = infoHash,
                        stream = stream,
                        targetSeason = targetSeason,
                        targetEpisode = targetEpisode,
                        stopEarlyOnFullArabicSidecar = stopEarlyOnFullArabicSidecar,
                        onProgress = onProgress
                    )
                }
            },
            rescueProvider = WebtorSubtitleRescueProvider(
                torrServerClient = torrServerClient,
                ensureServerReady = { torrentRouter.ensureEmbeddedOrExternalReady(applyAutoTune = true) },
                isHashInActiveUse = { hash ->
                    torrentRouter.isHashActive(hash) || downloadEngine.isInfoHashActive(hash)
                },
                maxConcurrentRescues = 2
            ),
            trackCacheStore = roomTrackCacheStore,
            isHashHotInWebtor = { hash ->
                embeddedTorrServer.isProcessAlive() &&
                    (torrentRouter.isHashActive(hash) || downloadEngine.isInfoHashActive(hash))
            },
            cachedCdnUrlProvider = { rawUrl ->
                streamProber.getCachedFinalCdnUrl(rawUrl)
            },
            shutdownIdleNativeCallback = {
                nativeSubtitleProber.shutdownIfIdle()
            }
        )
    }

    val downloadEngine: DownloadManagerEngine by lazy {
        DownloadManagerEngine(
            context = this,
            dao = database.streamerDao(),
            preferencesManager = preferencesManager,
            okHttpClient = downloadOkHttpClient,
            subtitleParser = subtitleParser,
            storageManager = downloadStorageManager,
            resolveDirectHttpProvider = { hash, fileIdx ->
                repository.resolveInfoHashToDirectHttp(hash, fileIdx)
            },
            fetchSubtitlesProvider = { mediaType, lookupId ->
                repository.fetchSubtitles(mediaType, lookupId)
            },
            cachedCdnUrlProvider = { rawUrl ->
                streamProber.getCachedFinalCdnUrl(rawUrl)
            },
            torrServerClient = torrServerClient,
            ensureTorrServerReadyProvider = {
                embeddedTorrServer.ensureRunning(applyAutoTune = true)
            },
            routerStorageClient = routerStorageClient,
            routerConfigProvider = {
                repository.getRouterStorageConfig()
            }
        ).apply {
            onDownloadsIdleCallback = { resourceGovernor.onDownloadsBecameIdle() }
        }
    }

    val resourceGovernor: AppResourceGovernor by lazy {
        AppResourceGovernor(
            hasActiveDownloads = { downloadEngine.hasActiveOrQueuedWork() },
            hasActiveOnlineStream = {
                val st = torrentRouter.state.value
                st is TorrentStreamState.Connecting ||
                    st is TorrentStreamState.Buffering ||
                    st is TorrentStreamState.Ready
            },
            stopEmbeddedTorrServer = { embeddedTorrServer.stopSafely() },
            shutdownIdleBuiltinTorrent = {
                torrentEngine.shutdownIfIdle()
                isolatedSubtitleProber.shutdownIdleNativeSession()
            },
            shutdownIdleDownloadBt = { downloadEngine.shutdownIfIdleNow() },
            cancelSubtitleProbes = { isolatedSubtitleProber.shutdownIdleNativeSession() },
            evictIdleHttpConnections = { includeDownloadPool ->
                runCatching { stremioClient.okHttpClient.connectionPool.evictAll() }
                if (includeDownloadPool) {
                    runCatching { downloadOkHttpClient.connectionPool.evictAll() }
                }
            },
            trimMemoryCaches = { clearImageMemoryCache ->
                repository.clearMemoryCaches()
                arabicSearchResolver.clearCaches()
                if (clearImageMemoryCache && coilInitialized) {
                    runCatching { Coil.imageLoader(this@StreamerApp).memoryCache?.clear() }
                }
            },
            prewarmStreamingEngine = { prewarmPreferredStreamingEngine() }
        )
    }

    val repository: StreamerRepository by lazy {
        StreamerRepository(
            context = this,
            dao = database.streamerDao(),
            preferencesManager = preferencesManager,
            stremioClient = stremioClient,
            resolverClient = resolverClient,
            subSourceClient = subSourceClient,
            mediaEnrichmentClient = mediaEnrichmentClient,
            discoverSearchEngine = discoverSearchEngine,
            torrentEngine = torrentEngine,
            torrentRouter = torrentRouter,
            subtitleParser = subtitleParser,
            downloadStorageManager = downloadStorageManager,
            downloadEngine = downloadEngine,
            streamProber = streamProber,
            isolatedSubtitleProber = isolatedSubtitleProber,
            resourceGovernor = resourceGovernor,
            routerCredentialStore = routerCredentialStore,
            routerStorageClient = routerStorageClient,
            routerStreamServer = routerStreamServer
        )
    }

    override fun newImageLoader(): ImageLoader {
        coilInitialized = true
        return ImageLoader.Builder(this)
            .okHttpClient { stremioClient.okHttpClient.newBuilder().cache(null).build() }
            .allowRgb565(true)
            .crossfade(false)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(100L * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        registerAppForegroundCallbacks()
        downloadEngine.initialize()

        // 1) Initialize .torrent disk index & run startup stale cache sweep off the main thread
        appScope.launch {
            runCatching {
                com.streamer.android.data.torrent.TorrentFileCacheStore.initialize(cacheDir)
            }
            runCatching {
                if (torrentEngine.isIdle()) {
                    StorageCacheCleaner.sweepDirectoryContents(File(cacheDir, "torrent_fallback"))
                }
                StorageCacheCleaner.sweepDirectoryContents(File(cacheDir, "mpv_subs"))
                nativeSubtitleProber.sweepStaleProbeCache()
            }
        }

        // 2) Pre-extract bundled Arabic MPV fonts once on IO thread so opening PlayerScreen does ZERO UI-thread disk I/O
        appScope.launch {
            runCatching {
                com.streamer.android.data.player.StreamerMpvSurfaceView.ensureBundledArabicFonts(this@StreamerApp)
            }
        }

        // 3) Load cached fresh public trackers immediately & refresh daily in background for weak/medium swarms
        appScope.launch {
            com.streamer.android.data.torrent.VerifiedPublicTrackers.refreshLiveTrackersIfStale(
                cacheDir = cacheDir,
                client = stremioClient.okHttpClient
            )
        }

        // 4) Start & auto-tune TorrServer (if available) OR pre-warm built-in libtorrent DHT in background!
        appScope.launch {
            prewarmPreferredStreamingEngine()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        resourceGovernor.onSystemTrimMemory(level)
    }

    private fun registerAppForegroundCallbacks() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val prev = startedActivityCount.getAndIncrement()
                if (prev == 0) {
                    resourceGovernor.onAppForegrounded()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivityCount.decrementAndGet().coerceAtLeast(0)
                startedActivityCount.set(remaining)
                // Ignore orientation rotations (e.g. PlayerScreen portrait <-> landscape)!
                if (remaining == 0 && !activity.isChangingConfigurations) {
                    resourceGovernor.onAppBackgrounded()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private suspend fun prewarmPreferredStreamingEngine() {
        runCatching {
            val prefs = preferencesManager.preferencesFlow.first()
            val mode = TorrentEngineMode.fromKey(prefs.torrentEngineMode)
            val profile = com.streamer.android.data.probe.NetworkProfileHelper.resolveProfile(
                this@StreamerApp,
                prefs.turboNetworkMode
            )
            when (mode) {
                TorrentEngineMode.BUILTIN_ONLY -> {
                    // Strict libtorrent RAM only — never start Webtor-Core
                    embeddedTorrServer.stopSafely()
                    if (prefs.warmDhtOnStartup) {
                        torrentEngine.prewarmSession(profile)
                    }
                }

                TorrentEngineMode.EMBEDDED_TORRSERVE -> {
                    // Strict Webtor-Core only — never start or prewarm libtorrent4j
                    torrentEngine.shutdownIfIdle()
                    torrentRouter.refreshTorrServerAvailability(
                        customUrl = null,
                        applyAutoTune = prefs.torrServeAutoTune
                    )
                }

                TorrentEngineMode.AUTO -> {
                    val status = torrentRouter.refreshTorrServerAvailability(
                        customUrl = null,
                        applyAutoTune = prefs.torrServeAutoTune
                    )
                    if (!status.isAvailable && prefs.warmDhtOnStartup) {
                        torrentEngine.prewarmSession(profile)
                    }
                }
            }
        }
    }
}
