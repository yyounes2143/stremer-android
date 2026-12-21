package com.streamer.android.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        FavoriteEntity::class,
        WatchHistoryEntity::class,
        InstalledAddonEntity::class,
        PreferredSeriesSourceEntity::class,
        TorrentPackFileEntity::class,
        DownloadItemEntity::class,
        DownloadedSubtitleEntity::class,
        FollowedPersonEntity::class,
        StreamTrackCacheEntity::class,
        HostReliabilityEntity::class
    ],
    version = 7,
    exportSchema = false
)
abstract class StreamerDatabase : RoomDatabase() {
    abstract fun streamerDao(): StreamerDao

    companion object {
        @Volatile
        private var INSTANCE: StreamerDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `preferred_series_sources` (
                        `seriesMediaId` TEXT NOT NULL,
                        `infoHash` TEXT,
                        `magnetUrl` TEXT,
                        `bingeGroup` TEXT,
                        `addonName` TEXT NOT NULL,
                        `releaseGroup` TEXT,
                        `qualityBadge` TEXT NOT NULL,
                        `codecTag` TEXT,
                        `dynamicRangeTag` TEXT,
                        `sampleTitle` TEXT NOT NULL,
                        `sourcesJoined` TEXT NOT NULL,
                        `isPinnedManually` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`seriesMediaId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `torrent_pack_files` (
                        `infoHash` TEXT NOT NULL,
                        `fileIdx` INTEGER NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `parsedSeason` INTEGER,
                        `parsedEpisode` INTEGER,
                        `isVideoFile` INTEGER NOT NULL,
                        `downloadStatus` TEXT NOT NULL,
                        `localFilePath` TEXT,
                        `discoveredAt` INTEGER NOT NULL,
                        PRIMARY KEY(`infoHash`, `fileIdx`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `download_items` (
                        `id` TEXT NOT NULL,
                        `mediaType` TEXT NOT NULL,
                        `mediaId` TEXT NOT NULL,
                        `mediaTitle` TEXT NOT NULL,
                        `posterUrl` TEXT NOT NULL,
                        `episodeId` TEXT NOT NULL,
                        `season` INTEGER,
                        `episode` INTEGER,
                        `episodeTitle` TEXT NOT NULL,
                        `sourceLabel` TEXT NOT NULL,
                        `addonName` TEXT NOT NULL,
                        `qualityBadge` TEXT NOT NULL,
                        `codecTag` TEXT,
                        `releaseGroup` TEXT,
                        `streamUrl` TEXT NOT NULL,
                        `infoHash` TEXT,
                        `fileIdx` INTEGER,
                        `magnetUrl` TEXT,
                        `sourcesJoined` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `downloadedBytes` INTEGER NOT NULL,
                        `totalBytes` INTEGER NOT NULL,
                        `speedBps` INTEGER NOT NULL,
                        `seeds` INTEGER NOT NULL,
                        `peers` INTEGER NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `relativeFolder` TEXT NOT NULL,
                        `savedUri` TEXT,
                        `stagingPath` TEXT,
                        `errorMessage` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `downloaded_subtitles` (
                        `id` TEXT NOT NULL,
                        `downloadId` TEXT NOT NULL,
                        `languageCode` TEXT NOT NULL,
                        `languageName` TEXT NOT NULL,
                        `providerName` TEXT NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `savedUri` TEXT NOT NULL,
                        `isDefault` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `followed_people` (
                        `personKey` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `photoUrl` TEXT,
                        `knownFor` TEXT,
                        `followedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`personKey`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `stream_track_cache` (
                        `cacheKey` TEXT NOT NULL,
                        `containerFormat` TEXT NOT NULL,
                        `tracksJson` TEXT NOT NULL,
                        `hasArabicSubtitle` INTEGER NOT NULL,
                        `subtitleCount` INTEGER NOT NULL,
                        `inspectedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`cacheKey`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `host_reliability_ewma` (
                        `hostKey` TEXT NOT NULL,
                        `ewmaRttMs` REAL NOT NULL,
                        `ewmaSpeedBps` REAL NOT NULL,
                        `alphaSuccess` REAL NOT NULL,
                        `betaFailure` REAL NOT NULL,
                        `sampleCount` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`hostKey`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `download_items` ADD COLUMN `storageTarget` TEXT NOT NULL DEFAULT 'PHONE'")
                db.execSQL("ALTER TABLE `download_items` ADD COLUMN `remoteRelativePath` TEXT")
                db.execSQL("ALTER TABLE `download_items` ADD COLUMN `remoteShareName` TEXT")
                db.execSQL("ALTER TABLE `download_items` ADD COLUMN `remoteProtocol` TEXT")
                db.execSQL("ALTER TABLE `download_items` ADD COLUMN `remoteRangesJson` TEXT")
            }
        }

        fun getInstance(context: Context): StreamerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    StreamerDatabase::class.java,
                    "streamer_database.db"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7
                    )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
