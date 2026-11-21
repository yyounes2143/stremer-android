package com.streamer.android

import android.app.Application
import com.streamer.android.data.local.PreferencesManager
import com.streamer.android.data.local.StreamerDatabase
import com.streamer.android.data.remote.ResolverAndTraktClient
import com.streamer.android.data.remote.StremioApiClient
import com.streamer.android.data.repository.StreamerRepository
import com.streamer.android.data.subtitle.SubtitleParserEngine
import com.streamer.android.data.torrent.TorrentStreamingEngine

class StreamerApp : Application() {
    val database by lazy { StreamerDatabase.getInstance(this) }
    val preferencesManager by lazy { PreferencesManager(this) }
    val stremioClient by lazy { StremioApiClient() }
    val resolverClient by lazy { ResolverAndTraktClient(stremioClient.okHttpClient) }
    val torrentEngine by lazy { TorrentStreamingEngine(this) }
    val subtitleParser by lazy { SubtitleParserEngine(stremioClient.okHttpClient) }

    val repository by lazy {
        StreamerRepository(
            dao = database.streamerDao(),
            preferencesManager = preferencesManager,
            stremioClient = stremioClient,
            resolverClient = resolverClient,
            torrentEngine = torrentEngine,
            subtitleParser = subtitleParser
        )
    }
}
