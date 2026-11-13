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
