package com.playtank.databasemigration.sync.data

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.PrimaryKey

// One table, two column groups: server-owned metadata and user-owned intent.
@Entity(tableName = "sync_items")
data class SyncItemEntity(
    @PrimaryKey val id: String,
    @Embedded val server: ServerMetadata,
    @Embedded val intent: UserIntent = UserIntent(),
)
