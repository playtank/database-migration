package com.playtank.databasemigration.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE users ADD COLUMN email TEXT NOT NULL DEFAULT ''")
    }
}

// Adds sync columns; existing rows start PENDING.
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE users ADD COLUMN syncState TEXT NOT NULL DEFAULT 'PENDING'")
        db.execSQL("ALTER TABLE users ADD COLUMN editVersion INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE users ADD COLUMN lastSyncedAt INTEGER NOT NULL DEFAULT 0")
    }
}

// Renames editVersion to localVersion and adds the clientMutationId idempotency key.
// Unsynced rows get a key now so they can be uploaded; any older sync state
// (e.g. IN_FLIGHT, FAILED) becomes PENDING, the only unsynced state in v4.
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE users RENAME COLUMN editVersion TO localVersion")
        db.execSQL("ALTER TABLE users ADD COLUMN clientMutationId TEXT")
        db.execSQL("UPDATE users SET syncState = 'PENDING' WHERE syncState NOT IN ('PENDING', 'SYNCED')")
        db.execSQL("UPDATE users SET clientMutationId = lower(hex(randomblob(16))) WHERE syncState = 'PENDING'")
    }
}

val ALL_MIGRATIONS = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
