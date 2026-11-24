package com.streamer.android

import android.app.Application
import com.streamer.android.data.download.DownloadManagerEngine
import com.streamer.android.data.download.DownloadStorageManager
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDatabase
import com.streamer.android.data.probe.AdaptiveTelemetryAndTopsis
import com.streamer.android.data.probe.NetworkProfileHelper
import com.streamer.android.data.probe.StreamSpeedAndTrackProber
import com.streamer.android.data.remote.MediaEnrichmentClient
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.remote.SubSourceApiClient
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleParserEngine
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
    val subtitleParser by lazy { SubtitleParserEngine(stremioClient.okHttpClient) }
    val downloadStorageManager by lazy { DownloadStorageManager(this) }
    val adaptiveTelemetry by lazy { AdaptiveTelemetryAndTopsis(database.streamerDao()) }

    val downloadOkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        okhttp3.OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(32, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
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
            torrentEngine = torrentEngine,
            telemetry = adaptiveTelemetry,
            resolverClient = resolverClient,
            preferencesManager = preferencesManager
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
            cachedTorrentInfoProvider = { hash ->
                torrentEngine.getCachedTorrentInfo(hash)
            },
            cachedCdnUrlProvider = { rawUrl ->
                streamProber.getCachedFinalCdnUrl(rawUrl)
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
            subtitleParser = subtitleParser,
            downloadStorageManager = downloadStorageManager,
            downloadEngine = downloadEngine,
            streamProber = streamProber
        )
    }

    override fun onCreate() {
        super.onCreate()
        downloadEngine.initialize()

        // Warm persistent libtorrent4j DHT routing table in background on app launch
        // so P2P auto-probing & playback start instantly without cold DHT bootstrap lag!
        appScope.launch {
            runCatching {
                val prefs = preferencesManager.preferencesFlow.first()
                if (prefs.warmDhtOnStartup) {
                    val profile = NetworkProfileHelper.resolveProfile(this@StreamerApp, prefs.turboNetworkMode)
                    torrentEngine.prewarmSession(profile)
                }
            }
        }
    }
}
