package com.playtank.databasemigration.sync.engine

import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.IntentPush

// Snapshot of one pending row at the moment the batch was built.
data class SyncBatchItem(
    val id: String,
    val isSaved: Boolean,
    val isPinned: Boolean,
    val batchItemVersion: Long,
) {
    fun toPush() = IntentPush(id, isSaved, isPinned, intentVersion = batchItemVersion)
}

class SyncBatch(val items: List<SyncBatchItem>) {
    private val byId = items.associateBy { it.id }

    fun item(id: String): SyncBatchItem? = byId[id]

    companion object {
        fun from(pending: List<SyncItemEntity>) = SyncBatch(
            pending.map {
                SyncBatchItem(it.id, it.intent.isSaved, it.intent.isPinned, it.intent.localIntentVersion)
            }
        )
    }
}
