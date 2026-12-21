package com.streamer.android.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface StreamerDao {

    @Query("SELECT * FROM favorites ORDER BY addedAt DESC")
    fun observeFavorites(): Flow<List<FavoriteEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM favorites WHERE id = :id)")
    fun observeIsFavorite(id: String): Flow<Boolean>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFavorite(favorite: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE id = :id")
    suspend fun deleteFavorite(id: String)

    @Query("SELECT * FROM watch_history ORDER BY updatedAt DESC")
    fun observeWatchHistory(): Flow<List<WatchHistoryEntity>>

    @Query("SELECT * FROM watch_history WHERE mediaId = :mediaId ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestProgressForMedia(mediaId: String): WatchHistoryEntity?

    @Query("SELECT * FROM watch_history WHERE mediaId = :mediaId ORDER BY updatedAt DESC")
    suspend fun getWatchHistoryForMedia(mediaId: String): List<WatchHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWatchHistory(entry: WatchHistoryEntity)

    @Query("DELETE FROM watch_history WHERE mediaKey = :mediaKey")
    suspend fun deleteWatchHistoryItem(mediaKey: String)

    @Query("DELETE FROM watch_history")
    suspend fun clearWatchHistory()

    @Query("SELECT * FROM installed_addons ORDER BY isBuiltIn DESC, installedAt ASC")
    fun observeInstalledAddons(): Flow<List<InstalledAddonEntity>>

    @Query("SELECT * FROM installed_addons WHERE isEnabled = 1 ORDER BY isBuiltIn DESC, installedAt ASC")
    suspend fun getEnabledAddons(): List<InstalledAddonEntity>

    @Query("SELECT COUNT(*) FROM installed_addons")
    suspend fun getAddonCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAddon(addon: InstalledAddonEntity)

    @Query("UPDATE installed_addons SET isEnabled = :enabled WHERE manifestUrl = :manifestUrl")
    suspend fun setAddonEnabled(manifestUrl: String, enabled: Boolean)

    @Query("DELETE FROM installed_addons WHERE manifestUrl = :manifestUrl AND isBuiltIn = 0")
    suspend fun deleteAddon(manifestUrl: String)

    // --- Preferred Series Source (Binge / Season Pack Continuity) ---

    @Query("SELECT * FROM preferred_series_sources WHERE seriesMediaId = :seriesMediaId LIMIT 1")
    fun observePreferredSource(seriesMediaId: String): Flow<PreferredSeriesSourceEntity?>

    @Query("SELECT * FROM preferred_series_sources WHERE seriesMediaId = :seriesMediaId LIMIT 1")
    suspend fun getPreferredSource(seriesMediaId: String): PreferredSeriesSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPreferredSource(source: PreferredSeriesSourceEntity)

    @Query("DELETE FROM preferred_series_sources WHERE seriesMediaId = :seriesMediaId")
    suspend fun deletePreferredSource(seriesMediaId: String)

    // --- Torrent Pack Files Inventory (Season Pack Inspector & Future Download Ready) ---

    @Query(
        "SELECT * FROM torrent_pack_files WHERE infoHash = :infoHash AND isVideoFile = 1 " +
            "ORDER BY COALESCE(parsedSeason, 999) ASC, COALESCE(parsedEpisode, 9999) ASC, fileName ASC"
    )
    fun observePackVideoFiles(infoHash: String): Flow<List<TorrentPackFileEntity>>

    @Query(
        "SELECT * FROM torrent_pack_files WHERE infoHash = :infoHash AND isVideoFile = 1 " +
            "ORDER BY COALESCE(parsedSeason, 999) ASC, COALESCE(parsedEpisode, 9999) ASC, fileName ASC"
    )
    suspend fun getPackVideoFiles(infoHash: String): List<TorrentPackFileEntity>

    @Query("SELECT COUNT(*) FROM torrent_pack_files WHERE infoHash = :infoHash AND isVideoFile = 1")
    suspend fun getPackVideoCount(infoHash: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPackFiles(files: List<TorrentPackFileEntity>)

    @Query("DELETE FROM torrent_pack_files WHERE infoHash = :infoHash")
    suspend fun deletePackFiles(infoHash: String)

    @Query(
        "UPDATE torrent_pack_files SET downloadStatus = :status, localFilePath = :localPath " +
            "WHERE infoHash = :infoHash AND fileIdx = :fileIdx"
    )
    suspend fun updatePackFileDownloadStatus(
        infoHash: String,
        fileIdx: Int,
        status: String,
        localPath: String?
    )

    // --- Offline Downloads & Subtitles ---

    @Query("SELECT * FROM download_items ORDER BY createdAt DESC")
    fun observeAllDownloads(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE storageTarget != 'ROUTER_HDD' ORDER BY createdAt DESC")
    fun observePhoneDownloads(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE storageTarget = 'ROUTER_HDD' ORDER BY createdAt DESC")
    fun observeRouterDownloads(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE status = 'COMPLETED' ORDER BY updatedAt DESC")
    fun observeCompletedDownloads(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE status != 'COMPLETED' ORDER BY createdAt ASC")
    fun observeActiveDownloads(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE mediaId = :mediaId AND status = 'COMPLETED' ORDER BY COALESCE(season, 0) ASC, COALESCE(episode, 0) ASC, updatedAt DESC")
    fun observeCompletedDownloadsForMedia(mediaId: String): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE mediaId = :mediaId AND status = 'COMPLETED' ORDER BY COALESCE(season, 0) ASC, COALESCE(episode, 0) ASC, updatedAt DESC")
    suspend fun getCompletedDownloadsForMedia(mediaId: String): List<DownloadItemEntity>

    @Query("SELECT * FROM download_items WHERE id = :id LIMIT 1")
    suspend fun getDownloadById(id: String): DownloadItemEntity?

    @Query("SELECT * FROM download_items ORDER BY createdAt ASC")
    suspend fun getAllDownloadsOnce(): List<DownloadItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownload(item: DownloadItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloads(items: List<DownloadItemEntity>)

    @Query(
        "UPDATE download_items SET status = :status, downloadedBytes = :downloadedBytes, " +
            "totalBytes = :totalBytes, speedBps = :speedBps, seeds = :seeds, peers = :peers, " +
            "updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateDownloadProgress(
        id: String,
        status: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speedBps: Long,
        seeds: Int,
        peers: Int,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("UPDATE download_items SET status = :status, speedBps = 0, errorMessage = :errorMessage, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateDownloadStatus(
        id: String,
        status: String,
        errorMessage: String? = null,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE download_items SET status = 'COMPLETED', downloadedBytes = :totalBytes, totalBytes = :totalBytes, " +
            "speedBps = 0, fileName = :fileName, relativeFolder = :relativeFolder, savedUri = :savedUri, " +
            "stagingPath = NULL, errorMessage = NULL, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun markDownloadCompleted(
        id: String,
        totalBytes: Long,
        fileName: String,
        relativeFolder: String,
        savedUri: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("UPDATE download_items SET stagingPath = :stagingPath, fileName = :fileName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateDownloadStagingInfo(
        id: String,
        stagingPath: String?,
        fileName: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE download_items SET fileName = :fileName, relativeFolder = :relativeFolder, " +
            "remoteRelativePath = :remoteRelativePath, remoteShareName = :remoteShareName, " +
            "remoteProtocol = :remoteProtocol, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateDownloadRemoteTargetInfo(
        id: String,
        fileName: String,
        relativeFolder: String,
        remoteRelativePath: String,
        remoteShareName: String?,
        remoteProtocol: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE download_items SET remoteRangesJson = :remoteRangesJson, downloadedBytes = :downloadedBytes, " +
            "totalBytes = :totalBytes, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateDownloadRemoteRanges(
        id: String,
        remoteRangesJson: String?,
        downloadedBytes: Long,
        totalBytes: Long,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE download_items SET status = 'COMPLETED', downloadedBytes = :totalBytes, totalBytes = :totalBytes, " +
            "speedBps = 0, fileName = :fileName, relativeFolder = :relativeFolder, savedUri = :savedUri, " +
            "remoteRelativePath = :remoteRelativePath, remoteShareName = :remoteShareName, " +
            "remoteProtocol = :remoteProtocol, remoteRangesJson = NULL, stagingPath = NULL, " +
            "errorMessage = NULL, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun markRouterDownloadCompleted(
        id: String,
        totalBytes: Long,
        fileName: String,
        relativeFolder: String,
        savedUri: String,
        remoteRelativePath: String,
        remoteShareName: String?,
        remoteProtocol: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM download_items WHERE id = :id")
    suspend fun deleteDownloadById(id: String)

    @Query("SELECT * FROM downloaded_subtitles ORDER BY isDefault DESC, createdAt DESC")
    fun observeAllDownloadedSubtitles(): Flow<List<DownloadedSubtitleEntity>>

    @Query("SELECT * FROM downloaded_subtitles WHERE downloadId = :downloadId ORDER BY isDefault DESC, createdAt DESC")
    fun observeSubtitlesForDownload(downloadId: String): Flow<List<DownloadedSubtitleEntity>>

    @Query("SELECT * FROM downloaded_subtitles WHERE downloadId = :downloadId ORDER BY isDefault DESC, createdAt DESC")
    suspend fun getSubtitlesForDownload(downloadId: String): List<DownloadedSubtitleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloadedSubtitle(subtitle: DownloadedSubtitleEntity)

    @Query("UPDATE downloaded_subtitles SET isDefault = 0 WHERE downloadId = :downloadId")
    suspend fun clearDefaultSubtitlesForDownload(downloadId: String)

    @Query("UPDATE downloaded_subtitles SET isDefault = 1 WHERE id = :id")
    suspend fun setDefaultSubtitleById(id: String)

    @Query("DELETE FROM downloaded_subtitles WHERE id = :id")
    suspend fun deleteDownloadedSubtitleById(id: String)

    @Query("DELETE FROM downloaded_subtitles WHERE downloadId = :downloadId")
    suspend fun deleteSubtitlesForDownload(downloadId: String)

    // --- Followed Actors & Directors ---

    @Query("SELECT * FROM followed_people ORDER BY followedAt DESC")
    fun observeFollowedPeople(): Flow<List<FollowedPersonEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM followed_people WHERE personKey = :personKey)")
    fun observeIsPersonFollowed(personKey: String): Flow<Boolean>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFollowedPerson(person: FollowedPersonEntity)

    @Query("DELETE FROM followed_people WHERE personKey = :personKey")
    suspend fun deleteFollowedPerson(personKey: String)

    // --- Embedded Stream Tracks Cache (MKV/MP4 Header Inspection) ---

    @Query("SELECT * FROM stream_track_cache WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun getStreamTrackCache(cacheKey: String): StreamTrackCacheEntity?

    @Query("SELECT * FROM stream_track_cache WHERE cacheKey IN (:cacheKeys)")
    suspend fun getStreamTrackCaches(cacheKeys: List<String>): List<StreamTrackCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStreamTrackCache(entry: StreamTrackCacheEntity)

    // --- Adaptive Host / Tracker Peak EWMA & DS-TS Reliability Memory ---

    @Query("SELECT * FROM host_reliability_ewma WHERE hostKey = :hostKey LIMIT 1")
    suspend fun getHostReliability(hostKey: String): HostReliabilityEntity?

    @Query("SELECT * FROM host_reliability_ewma")
    suspend fun getAllHostReliabilities(): List<HostReliabilityEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHostReliability(entry: HostReliabilityEntity)
}
