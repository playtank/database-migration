package com.playtank.databasemigration.sync.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

// Separate file from the migration demo's app_database, so the two never interfere.
@Database(entities = [SyncItemEntity::class], version = 1, exportSchema = true)
abstract class SyncDatabase : RoomDatabase() {

    abstract fun syncItemDao(): SyncItemDao

    companion object {
        const val NAME = "sync_database"

        fun build(context: Context): SyncDatabase =
            Room.databaseBuilder(context.applicationContext, SyncDatabase::class.java, NAME).build()
    }
}
