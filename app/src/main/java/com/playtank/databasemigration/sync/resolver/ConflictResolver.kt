package com.playtank.databasemigration.sync.resolver

import com.playtank.databasemigration.sync.data.ServerMetadata
import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.RemoteItem

// What the sync engine should write for one remote item.
sealed interface Resolution {
    // Writes every column, intent included.
    data class ReplaceRow(val row: SyncItemEntity) : Resolution

    // Writes server columns only; intent columns are untouched.
    data class RefreshServer(val server: ServerMetadata) : Resolution

    // Writes server columns and flags the row; intent columns are untouched.
    data class RefreshServerAndFlag(
        val server: ServerMetadata,
        val remoteIsSaved: Boolean,
        val remoteIsPinned: Boolean,
        val remoteIntentVersion: Long,
    ) : Resolution
}

// Decides how a remote snapshot combines with the local row. `local` is null for new items.
fun interface ConflictResolver {
    fun resolve(local: SyncItemEntity?, remote: RemoteItem): Resolution
}
