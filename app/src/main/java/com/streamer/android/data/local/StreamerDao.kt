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
}
