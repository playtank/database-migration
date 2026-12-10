package com.playtank.databasemigration.sync.resolver

import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.RemoteItem

// ❌ Replaces the whole local row with the remote snapshot.
// A background refresh therefore wipes saved/pinned edits that haven't been pushed yet,
// and clears isPendingSync, so the lost edit is never sent to the server either.
object NaiveLastWriteWinsResolver : ConflictResolver {
    override fun resolve(local: SyncItemEntity?, remote: RemoteItem): Resolution =
        Resolution.ReplaceRow(remote.toNewEntity())
}
