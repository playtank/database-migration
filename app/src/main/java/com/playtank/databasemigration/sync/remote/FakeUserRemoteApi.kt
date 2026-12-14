package com.playtank.databasemigration.sync.remote

import kotlinx.coroutines.delay
import java.io.IOException

enum class ChaosMode {
    // Every item is applied and ACKed.
    NORMAL,

    // The first item of each batch is ACKed; the rest fail with 503 and are not applied.
    PARTIAL_BATCH_FAILURE,

    // The server applies the batch, then the connection drops before the reply arrives.
    // The client sees a timeout and retries; the server dedupes the resent keys.
    // Remote fetches fail too (network unreachable).
    NETWORK_CHAOS,

    // The whole upload is rejected with 400; nothing is applied.
    PERMANENT_4XX,
}

// In-memory backend for the demo and tests. Thread-safe.
class FakeUserRemoteApi(private val latencyMs: Long = 0) : UserRemoteApi {

    @Volatile var mode: ChaosMode = ChaosMode.NORMAL

    private val users = linkedMapOf<Int, RemoteUser>()
    private val appliedMutationIds = mutableSetOf<String>()
    private val receivedCounts = mutableMapOf<String, Int>()
    private val applyCounts = mutableMapOf<Int, Int>()

    init {
        seedDefaults()
    }

    // Server copies of the three seeded local rows, plus one user the device has never seen.
    private fun seedDefaults() {
        listOf(
            RemoteUser(1, "Alice (server)", "alice@server.example"),
            RemoteUser(2, "Bob (server)", "bob@server.example"),
            RemoteUser(3, "Carol (server)", "carol@server.example"),
            RemoteUser(4, "Dana (remote only)", "dana@server.example"),
        ).forEach { users[it.id] = it }
    }

    fun reset() = synchronized(this) {
        users.clear(); appliedMutationIds.clear(); receivedCounts.clear(); applyCounts.clear()
        seedDefaults()
        mode = ChaosMode.NORMAL
    }

    // Creates a user on the server only; a later refresh inserts it locally.
    fun addNewRemoteUser(): RemoteUser = synchronized(this) {
        val id = (users.keys.maxOrNull() ?: 0) + 1
        RemoteUser(id, "Remote user $id", "user$id@server.example").also { users[id] = it }
    }

    // Changes a user on the server, as another device would.
    fun editOnServer(id: Int, name: String, email: String) = synchronized(this) {
        users[id] = RemoteUser(id, name, email)
    }

    fun serverUser(id: Int): RemoteUser? = synchronized(this) { users[id] }

    // Times a mutation key reached the server, duplicates included.
    fun timesReceived(clientMutationId: String): Int = synchronized(this) { receivedCounts[clientMutationId] ?: 0 }

    // Times the server actually changed a user; duplicate keys don't count.
    fun timesApplied(id: Int): Int = synchronized(this) { applyCounts[id] ?: 0 }

    override suspend fun fetchUsers(): List<RemoteUser> {
        delay(latencyMs)
        if (mode == ChaosMode.NETWORK_CHAOS) throw IOException("Network unreachable")
        return synchronized(this) { users.values.toList() }
    }

    override suspend fun uploadBatch(items: List<MutationUpload>): BatchUploadResponse {
        delay(latencyMs)
        synchronized(this) {
            items.forEach { receivedCounts[it.clientMutationId] = (receivedCounts[it.clientMutationId] ?: 0) + 1 }
            return when (mode) {
                ChaosMode.NORMAL ->
                    BatchUploadResponse(items.map { applyLocked(it); ItemResult.Ack(it.id, it.clientMutationId) })

                ChaosMode.PARTIAL_BATCH_FAILURE ->
                    BatchUploadResponse(items.mapIndexed { index, item ->
                        if (index == 0) {
                            applyLocked(item)
                            ItemResult.Ack(item.id, item.clientMutationId)
                        } else {
                            ItemResult.Failed(item.id, item.clientMutationId, httpCode = 503)
                        }
                    })

                ChaosMode.NETWORK_CHAOS -> {
                    items.forEach(::applyLocked)
                    throw IOException("Timeout: connection dropped before the server replied")
                }

                ChaosMode.PERMANENT_4XX ->
                    throw HttpStatusException(400, "Bad Request: payload failed validation")
            }
        }
    }

    // Applies a mutation once per clientMutationId; a repeated key is ACKed without changes.
    private fun applyLocked(item: MutationUpload) {
        if (!appliedMutationIds.add(item.clientMutationId)) return
        users[item.id] = RemoteUser(item.id, item.name, item.email)
        applyCounts[item.id] = (applyCounts[item.id] ?: 0) + 1
    }
}
