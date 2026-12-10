package com.playtank.databasemigration.sync.support

import com.playtank.databasemigration.sync.data.Availability
import com.playtank.databasemigration.sync.remote.IntentPush
import com.playtank.databasemigration.sync.remote.PushAck
import com.playtank.databasemigration.sync.remote.PushResponse
import com.playtank.databasemigration.sync.remote.RemoteItem
import com.playtank.databasemigration.sync.remote.SyncApi
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

// In-memory server. Applies each idempotency key at most once, can fail part-way through
// a push, and can hold a push reply so the test can edit locally while it is "in flight".
class FakeSyncApi : SyncApi {

    enum class FailureMode {
        // Server applies the first N items, then the connection drops: the client gets no acks.
        THROW,
        // Server applies the first N items and reports the rest as rejected.
        REJECT_REST,
    }

    // Pauses one push after the server has applied it, before the reply reaches the client.
    class ReplyGate {
        val requestReceived = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()
        fun release() = release.complete(Unit)
        internal suspend fun hold() {
            requestReceived.complete(Unit)
            release.await()
        }
    }

    private val rows = linkedMapOf<String, RemoteItem>()
    private val appliedKeys = mutableSetOf<String>()
    private val applyCounts = mutableMapOf<String, Int>()
    private val calls = mutableListOf<List<IntentPush>>()
    private var failure: Pair<Int, FailureMode>? = null
    private var gate: ReplyGate? = null

    // Every push request received, in order.
    val pushCalls: List<List<IntentPush>> get() = synchronized(this) { calls.toList() }

    // How many times the server actually changed an item's intent (duplicates excluded).
    fun applyCount(id: String): Int = synchronized(this) { applyCounts[id] ?: 0 }

    fun row(id: String): RemoteItem = synchronized(this) { rows.getValue(id) }

    fun seed(vararg items: RemoteItem) = synchronized(this) { items.forEach { rows[it.id] = it } }

    // Catalog change on the server; bumps remoteVersion. Server-side intent is unchanged.
    fun updateCatalog(id: String, priceCents: Long? = null, availability: Availability? = null) =
        synchronized(this) {
            val r = rows.getValue(id)
            rows[id] = r.copy(
                priceCents = priceCents ?: r.priceCents,
                availability = availability ?: r.availability,
                remoteVersion = r.remoteVersion + 1,
            )
        }

    // Simulates another device having changed intent on the server.
    fun setRemoteIntent(id: String, isSaved: Boolean, isPinned: Boolean, intentVersion: Long) =
        synchronized(this) {
            rows[id] = rows.getValue(id).copy(isSaved = isSaved, isPinned = isPinned, intentVersion = intentVersion)
        }

    // The next push applies `succeedCount` items, then fails as described by `mode`. One-shot.
    fun failNextPushAfter(succeedCount: Int, mode: FailureMode = FailureMode.THROW) =
        synchronized(this) { failure = succeedCount to mode }

    // The next push is held after the server applies it, until the returned gate is released.
    fun holdNextReply(): ReplyGate = ReplyGate().also { synchronized(this) { gate = it } }

    override suspend fun fetchSnapshot(): List<RemoteItem> = synchronized(this) { rows.values.toList() }

    override suspend fun push(items: List<IntentPush>): PushResponse {
        val acked = mutableListOf<PushAck>()
        val heldGate: ReplyGate?
        synchronized(this) {
            calls += items
            val pendingFailure = failure.also { failure = null }
            for ((index, item) in items.withIndex()) {
                if (pendingFailure != null && index >= pendingFailure.first) {
                    when (pendingFailure.second) {
                        FailureMode.THROW -> throw IOException("Injected failure after $index item(s)")
                        FailureMode.REJECT_REST -> return PushResponse(acked, items.drop(index).map { it.id })
                    }
                }
                applyIntent(item)
                acked += PushAck(item.id, item.intentVersion)
            }
            heldGate = gate.also { gate = null }
        }
        heldGate?.hold() // outside the lock, so fetchSnapshot still works while the reply is held
        return PushResponse(acked)
    }

    private fun applyIntent(item: IntentPush) {
        if (!appliedKeys.add(item.idempotencyKey)) return // already applied: ack again, change nothing
        val current = rows.getValue(item.id)
        if (item.intentVersion <= current.intentVersion) return // older than what the server has
        rows[item.id] = current.copy(isSaved = item.isSaved, isPinned = item.isPinned, intentVersion = item.intentVersion)
        applyCounts[item.id] = (applyCounts[item.id] ?: 0) + 1
    }
}
