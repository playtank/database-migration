package com.playtank.databasemigration.sync.remote

import com.playtank.databasemigration.sync.data.Availability
import com.playtank.databasemigration.sync.data.ServerMetadata
import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.data.UserIntent

// A row as the server sees it: catalog metadata plus the server's last accepted intent.
data class RemoteItem(
    val id: String,
    val title: String,
    val priceCents: Long,
    val availability: Availability,
    val sortOrder: Int,
    val remoteVersion: Long,
    val isSaved: Boolean = false,
    val isPinned: Boolean = false,
    val intentVersion: Long = 0,
) {
    fun toServerMetadata() = ServerMetadata(title, priceCents, availability, sortOrder, remoteVersion)

    // A row we have never seen locally: take everything from the server, nothing pending.
    fun toNewEntity() = SyncItemEntity(
        id = id,
        server = toServerMetadata(),
        intent = UserIntent(isSaved = isSaved, isPinned = isPinned, localIntentVersion = intentVersion),
    )
}

// One item in a push request. The key lets the server ignore an item it already applied.
data class IntentPush(
    val id: String,
    val isSaved: Boolean,
    val isPinned: Boolean,
    val intentVersion: Long,
) {
    val idempotencyKey: String get() = "$id:$intentVersion"
}

data class PushAck(val id: String, val intentVersion: Long)

// `rejected` holds ids the server did not accept this time; they stay pending locally.
data class PushResponse(val acked: List<PushAck>, val rejected: List<String> = emptyList())

interface SyncApi {
    suspend fun fetchSnapshot(): List<RemoteItem>

    // May throw part-way through; items the server applied before the failure are not acked.
    suspend fun push(items: List<IntentPush>): PushResponse
}
