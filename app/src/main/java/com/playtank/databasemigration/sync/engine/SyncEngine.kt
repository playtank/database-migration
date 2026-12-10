package com.playtank.databasemigration.sync.engine

import androidx.room.withTransaction
import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.data.updateServerMetadata
import com.playtank.databasemigration.sync.remote.RemoteItem
import com.playtank.databasemigration.sync.remote.SyncApi
import com.playtank.databasemigration.sync.resolver.ConflictResolver
import com.playtank.databasemigration.sync.resolver.Resolution

data class PushReport(
    val sent: Int,
    val synced: Int,
    // Acked by the server, but the user edited the row again meanwhile, so it stays pending.
    val superseded: List<String>,
    val rejected: List<String>,
)

data class SyncReport(val push: PushReport, val pulled: Int, val pendingAfter: Int)

class SyncEngine(
    private val db: SyncDatabase,
    private val api: SyncApi,
    private val resolver: ConflictResolver,
) {
    private val dao = db.syncItemDao()

    // Push local intent first so the following pull sees our latest accepted state.
    suspend fun sync(): SyncReport {
        val push = push()
        val pulled = pull()
        return SyncReport(push, pulled, dao.countPending())
    }

    // Sends every pending row. If api.push throws, nothing is marked synced and the
    // rows stay pending; the retry resends them with the same idempotency keys.
    suspend fun push(): PushReport {
        val batch = SyncBatch.from(dao.getPending())
        if (batch.items.isEmpty()) return PushReport(0, 0, emptyList(), emptyList())

        val response = api.push(batch.items.map { it.toPush() })

        var synced = 0
        val superseded = mutableListOf<String>()
        for (ack in response.acked) {
            val item = batch.item(ack.id) ?: continue          // not part of this batch
            if (ack.intentVersion != item.batchItemVersion) continue
            // Version-guarded: a no-op if the user edited the row while the request was in flight.
            if (dao.markSynced(item.id, item.batchItemVersion) == 1) synced++ else superseded += item.id
        }
        return PushReport(batch.items.size, synced, superseded, response.rejected)
    }

    // Applies the remote snapshot through the configured resolver.
    // Each item is read and written in one transaction, so a local edit can't slip in between.
    suspend fun pull(): Int {
        val snapshot = api.fetchSnapshot()
        snapshot.forEach { remote -> db.withTransaction { apply(remote) } }
        return snapshot.size
    }

    private suspend fun apply(remote: RemoteItem) {
        when (val resolution = resolver.resolve(dao.getById(remote.id), remote)) {
            is Resolution.ReplaceRow -> dao.upsert(resolution.row)
            is Resolution.RefreshServer -> dao.updateServerMetadata(remote.id, resolution.server)
            is Resolution.RefreshServerAndFlag -> {
                dao.updateServerMetadata(remote.id, resolution.server)
                dao.flagConflict(
                    id = remote.id,
                    remoteIsSaved = resolution.remoteIsSaved,
                    remoteIsPinned = resolution.remoteIsPinned,
                    remoteIntentVersion = resolution.remoteIntentVersion,
                )
            }
        }
    }
}
