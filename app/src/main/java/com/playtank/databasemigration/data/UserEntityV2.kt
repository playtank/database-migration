package com.playtank.databasemigration.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

object SyncState {
    const val PENDING = "PENDING"
    const val SYNCED = "SYNCED"
}

// v2: id, name, email. v3 adds sync columns. v4 renames editVersion to localVersion
// and adds clientMutationId.
@Entity(tableName = "users")
data class UserEntityV2(
    @PrimaryKey
    val id: Int,
    val name: String,
    @ColumnInfo(name = "email", defaultValue = "''")
    val email: String,
    // PENDING (unsynced local change) or SYNCED
    @ColumnInfo(name = "syncState", defaultValue = "'PENDING'")
    val syncState: String = SyncState.PENDING,
    // Bumped on every local edit; an upload ACK only marks SYNCED if it still matches
    @ColumnInfo(name = "localVersion", defaultValue = "0")
    val localVersion: Int = 0,
    @ColumnInfo(name = "lastSyncedAt", defaultValue = "0")
    val lastSyncedAt: Long = 0L,
    // Idempotency key of the latest local mutation; new UUID on every local edit.
    // Kept after an ACK, cleared when a remote refresh replaces the row.
    @ColumnInfo(name = "clientMutationId")
    val clientMutationId: String? = null,
)
