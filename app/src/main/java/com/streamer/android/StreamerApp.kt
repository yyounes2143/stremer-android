package com.streamer.android

import android.app.Application
import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.DownloadStorageManager
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDatabase
import com.streamer.android.data.probe.AdaptiveTelemetryAndTopsis
import com.streamer.android.data.probe.StreamSpeedAndTrackProber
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
import com.streamer.android.data.torrent.TorrentStreamingEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class StreamerApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database by lazy { StreamerDatabase.getInstance(this) }
    val preferencesManager by lazy { PreferencesManager(this) }
    val stremioClient by lazy { StremioApiClient() }
    val resolverClient by lazy { ResolverAndTraktClient(stremioClient.okHttpClient) }
    val subSourceClient by lazy { SubSourceApiClient(stremioClient.okHttpClient) }
    val mediaEnrichmentClient by lazy { MediaEnrichmentClient(stremioClient.okHttpClient) }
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

    val downloadOkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 64
        }
        okhttp3.OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(64, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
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
                torrentRouter.ensureEmbeddedOrExternalReady(applyAutoTune = true)
            }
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
            torrentEngine = torrentEngine,
            torrentRouter = torrentRouter,
            subtitleParser = subtitleParser,
            downloadStorageManager = downloadStorageManager,
            downloadEngine = downloadEngine,
            streamProber = streamProber
        )
    }

    override fun onCreate() {
        super.onCreate()
        downloadEngine.initialize()

        // 1) Pre-extract bundled Arabic MPV fonts once on IO thread so opening PlayerScreen does ZERO UI-thread disk I/O
        appScope.launch {
            runCatching {
                com.streamer.android.data.player.StreamerMpvSurfaceView.ensureBundledArabicFonts(this@StreamerApp)
            }
        }

        // 2) Start & auto-tune TorrServer (if available) OR pre-warm built-in libtorrent DHT in background!
        appScope.launch {
            runCatching {
                val prefs = preferencesManager.preferencesFlow.first()
                val mode = TorrentEngineMode.fromKey(prefs.torrentEngineMode)
                val profile = com.streamer.android.data.probe.NetworkProfileHelper.resolveProfile(
                    this@StreamerApp,
                    prefs.turboNetworkMode
                )
                if (mode == TorrentEngineMode.BUILTIN_ONLY) {
                    torrentEngine.prewarmSession(profile)
                } else {
                    val status = torrentRouter.refreshTorrServerAvailability(
                        customUrl = if (mode == TorrentEngineMode.EXTERNAL_TORRSERVE) prefs.torrServeUrl else null,
                        applyAutoTune = prefs.torrServeAutoTune
                    )
                    // If TorrServer is not running on this device, pre-warm libtorrent4j SessionManager + DHT
                    // so the very first Play tap skips the 4-8s cold DHT bootstrap completely!
                    if (!status.isAvailable && prefs.warmDhtOnStartup) {
                        torrentEngine.prewarmSession(profile)
                    }
                }
            }
        }
    }
}
