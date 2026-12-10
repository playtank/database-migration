package com.playtank.databasemigration.data

import androidx.room.Database
import androidx.room.RoomDatabase

// v2: users(id, name, email)
// v3: users(id, name, email, syncState, editVersion, lastSyncedAt)
@Database(entities = [UserEntityV2::class], version = 3, exportSchema = true)
abstract class AppDatabaseV2 : RoomDatabase() {
    abstract fun userDao(): UserDaoV2
}
