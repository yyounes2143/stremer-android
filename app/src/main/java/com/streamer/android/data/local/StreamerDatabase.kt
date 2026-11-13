package com.streamer.android.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        FavoriteEntity::class,
        WatchHistoryEntity::class,
        InstalledAddonEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class StreamerDatabase : RoomDatabase() {
    abstract fun streamerDao(): StreamerDao

    companion object {
        @Volatile
        private var INSTANCE: StreamerDatabase? = null

        fun getInstance(context: Context): StreamerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    StreamerDatabase::class.java,
                    "streamer_database.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
