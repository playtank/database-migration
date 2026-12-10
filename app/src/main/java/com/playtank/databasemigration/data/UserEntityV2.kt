package com.playtank.databasemigration.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// v2: id, name, email. v3 adds the sync columns.
@Entity(tableName = "users")
data class UserEntityV2(
    @PrimaryKey
    val id: Int,
    val name: String,
    @ColumnInfo(name = "email", defaultValue = "''")
    val email: String,
    // PENDING or SYNCED
    @ColumnInfo(name = "syncState", defaultValue = "'PENDING'")
    val syncState: String = "PENDING",
    // Bumped on every local edit
    @ColumnInfo(name = "editVersion", defaultValue = "0")
    val editVersion: Int = 0,
    @ColumnInfo(name = "lastSyncedAt", defaultValue = "0")
    val lastSyncedAt: Long = 0L
)
