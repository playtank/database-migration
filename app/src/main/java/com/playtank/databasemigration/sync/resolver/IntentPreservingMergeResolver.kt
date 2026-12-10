package com.playtank.databasemigration.sync.resolver

import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.RemoteItem

// ✅ Takes the server's catalog metadata and never touches the user's intent.
// Intent only changes through local edits, and reaches the server through push.
object IntentPreservingMergeResolver : ConflictResolver {
    override fun resolve(local: SyncItemEntity?, remote: RemoteItem): Resolution =
        if (local == null) Resolution.ReplaceRow(remote.toNewEntity())
        else Resolution.RefreshServer(remote.toServerMetadata())
}
