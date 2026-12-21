package com.streamer.android.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "favorites")
data class FavoriteEntity(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val posterUrl: String?,
    val backgroundUrl: String?,
    val year: String?,
    val rating: String?,
    val description: String?,
    val addedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "watch_history")
data class WatchHistoryEntity(
    @PrimaryKey val mediaKey: String,
    val mediaId: String,
    val episodeId: String?,
    val type: String,
    val title: String,
    val subtitle: String?,
    val posterUrl: String?,
    val streamUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "installed_addons")
data class InstalledAddonEntity(
    @PrimaryKey val manifestUrl: String,
    val baseUrl: String,
    val addonId: String,
    val name: String,
    val description: String,
    val version: String,
    val logoUrl: String?,
    val manifestJson: String,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    val installedAt: Long = System.currentTimeMillis()
)

/**
 * Remembers the user's preferred torrent/source profile for each TV series or anime
 * so future episodes automatically highlight or jump to the same Season Pack / release group.
 */
@Entity(tableName = "preferred_series_sources")
data class PreferredSeriesSourceEntity(
    @PrimaryKey val seriesMediaId: String,
    val infoHash: String? = null,
    val magnetUrl: String? = null,
    val bingeGroup: String? = null,
    val addonName: String = "",
    val releaseGroup: String? = null,
    val qualityBadge: String = "",
    val codecTag: String? = null,
    val dynamicRangeTag: String? = null,
    val sampleTitle: String = "",
    val sourcesJoined: String = "",
    val isPinnedManually: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Structured table of video files inside a torrent pack (Season Pack).
 * Cached locally after metadata inspection and designed with downloadStatus / localFilePath
 * so single & batch episode downloading can plug directly into this table in a future update.
 */
@Entity(
    tableName = "torrent_pack_files",
    primaryKeys = ["infoHash", "fileIdx"]
)
data class TorrentPackFileEntity(
    val infoHash: String,
    val fileIdx: Int,
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val parsedSeason: Int? = null,
    val parsedEpisode: Int? = null,
    val isVideoFile: Boolean = true,
    val downloadStatus: String = "NONE", // NONE, QUEUED, DOWNLOADING, COMPLETED
    val localFilePath: String? = null,
    val discoveredAt: Long = System.currentTimeMillis()
)

/**
 * Persistent record of a queued, active, paused, or completed offline download.
 * Multiple sources for the same movie or episode are supported via unique `id`.
 */
@Entity(tableName = "download_items")
data class DownloadItemEntity(
    @PrimaryKey val id: String,
    val mediaType: String, // "movie" or "series"
    val mediaId: String,
    val mediaTitle: String,
    val posterUrl: String = "",
    val episodeId: String = "",
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String = "",
    val sourceLabel: String = "",
    val addonName: String = "",
    val qualityBadge: String = "HD",
    val codecTag: String? = null,
    val releaseGroup: String? = null,
    val streamUrl: String = "",
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val magnetUrl: String? = null,
    val sourcesJoined: String = "",
    val status: String = "QUEUED", // QUEUED, DOWNLOADING, PAUSED, EXPORTING, COMPLETED, FAILED
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Long = 0L,
    val seeds: Int = 0,
    val peers: Int = 0,
    val fileName: String = "",
    val relativeFolder: String = "",
    val savedUri: String? = null,
    val stagingPath: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val storageTarget: String = "PHONE", // "PHONE" or "ROUTER_HDD"
    val remoteRelativePath: String? = null,
    val remoteShareName: String? = null,
    val remoteProtocol: String? = null, // "SMB" or "FTP"
    val remoteRangesJson: String? = null
) {
    val isRouterHdd: Boolean
        get() = storageTarget == "ROUTER_HDD"
}

/**
 * Saved offline subtitle (.srt) stored inside the exact same folder as its parent video download.
 */
@Entity(tableName = "downloaded_subtitles")
data class DownloadedSubtitleEntity(
    @PrimaryKey val id: String,
    val downloadId: String,
    val languageCode: String,
    val languageName: String,
    val providerName: String,
    val fileName: String,
    val savedUri: String,
    val isDefault: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * Saved actor or director followed by the user for quick access to their filmography in the Library.
 */
@Entity(tableName = "followed_people")
data class FollowedPersonEntity(
    @PrimaryKey val personKey: String,
    val name: String,
    val role: String = "actor", // "actor" or "director"
    val photoUrl: String? = null,
    val knownFor: String? = null,
    val followedAt: Long = System.currentTimeMillis()
)

/**
 * Local Room cache of verified embedded subtitle & audio tracks extracted from MKV/MP4 headers.
 * Prevents redundant header probes on repeat visits to the same stream or season pack episode.
 */
@Entity(tableName = "stream_track_cache")
data class StreamTrackCacheEntity(
    @PrimaryKey val cacheKey: String,
    val containerFormat: String = "MKV",
    val tracksJson: String = "",
    val hasArabicSubtitle: Boolean = false,
    val subtitleCount: Int = 0,
    val inspectedAt: Long = System.currentTimeMillis()
)

/**
 * Persistent adaptive network telemetry per CDN host, BitTorrent tracker, or Debrid provider.
 * Powers Peak EWMA latency/throughput memory (with 3000ms fast-fail penalty) and
 * Discounted Thompson Sampling (DS-TS) reliability scoring in TOPSIS.
 */
@Entity(tableName = "host_reliability_ewma")
data class HostReliabilityEntity(
    @PrimaryKey val hostKey: String,
    val ewmaRttMs: Double = 250.0,
    val ewmaSpeedBps: Double = 0.0,
    val alphaSuccess: Double = 1.0,
    val betaFailure: Double = 1.0,
    val sampleCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)
