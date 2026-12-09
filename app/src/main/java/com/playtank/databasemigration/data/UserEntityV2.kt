package com.playtank.databasemigration.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// v2: id, name, email
// v3: + syncState, editVersion, lastSyncedAt (sync metadata)
//
// User-authoritative fields: name, email (only changed by UserDaoV2.applyUserEdit).
// Sync metadata: syncState, editVersion, lastSyncedAt.
@Entity(tableName = "users")
data class UserEntityV2(
    @PrimaryKey
    val id: Int,
    val name: String,
    @ColumnInfo(name = "email", defaultValue = "''")
    val email: String,
    // PENDING | IN_FLIGHT | SYNCED | FAILED
    @ColumnInfo(name = "syncState", defaultValue = "'PENDING'")
    val syncState: String = "PENDING",
    // Incremented on every user edit; lets sync detect edits made while a push was in flight.
    @ColumnInfo(name = "editVersion", defaultValue = "0")
    val editVersion: Int = 0,
    @ColumnInfo(name = "lastSyncedAt", defaultValue = "0")
    val lastSyncedAt: Long = 0L
)
