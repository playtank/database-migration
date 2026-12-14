package com.playtank.databasemigration.data

import androidx.room.Database
import androidx.room.RoomDatabase

// v4: users(id, name, email, syncState, localVersion, lastSyncedAt, clientMutationId)
@Database(entities = [UserEntityV2::class], version = 4, exportSchema = true)
abstract class AppDatabaseV2 : RoomDatabase() {
    abstract fun userDao(): UserDaoV2

    companion object {
        const val NAME = "app_database"
    }
}
