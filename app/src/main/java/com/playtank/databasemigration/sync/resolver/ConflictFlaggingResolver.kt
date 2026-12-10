package com.playtank.databasemigration.sync.resolver

import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.RemoteItem

// ✅ Same as IntentPreservingMergeResolver, but flags the row for review when the server
// holds a newer intent that differs from ours (e.g. changed on another device).
// A remote intent that is older than ours is just stale and is not flagged.
object ConflictFlaggingResolver : ConflictResolver {
    override fun resolve(local: SyncItemEntity?, remote: RemoteItem): Resolution {
        if (local == null) return Resolution.ReplaceRow(remote.toNewEntity())

        val intent = local.intent
        val remoteIsNewer = remote.intentVersion > intent.localIntentVersion
        val differs = remote.isSaved != intent.isSaved || remote.isPinned != intent.isPinned

        return if (remoteIsNewer && differs) {
            Resolution.RefreshServerAndFlag(
                server = remote.toServerMetadata(),
                remoteIsSaved = remote.isSaved,
                remoteIsPinned = remote.isPinned,
                remoteIntentVersion = remote.intentVersion,
            )
        } else {
            Resolution.RefreshServer(remote.toServerMetadata())
        }
    }
}
