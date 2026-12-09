package com.playtank.databasemigration.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE users ADD COLUMN email TEXT NOT NULL DEFAULT ''")
    }
}

// Existing rows default to PENDING so they are pushed rather than overwritten by remote data.
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE users ADD COLUMN syncState TEXT NOT NULL DEFAULT 'PENDING'")
        db.execSQL("ALTER TABLE users ADD COLUMN editVersion INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE users ADD COLUMN lastSyncedAt INTEGER NOT NULL DEFAULT 0")
    }
}
