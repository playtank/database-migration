package com.playtank.databasemigration.sync.remote

// A user as the server returns it.
data class RemoteUser(val id: Int, val name: String, val email: String)

// One local mutation in a batch upload. clientMutationId is the idempotency key:
// the server applies each key at most once, so resending it is safe.
data class MutationUpload(
    val id: Int,
    val name: String,
    val email: String,
    val localVersion: Int,
    val clientMutationId: String,
)

sealed interface ItemResult {
    val id: Int
    val clientMutationId: String

    data class Ack(override val id: Int, override val clientMutationId: String) : ItemResult

    data class Failed(
        override val id: Int,
        override val clientMutationId: String,
        val httpCode: Int,
    ) : ItemResult {
        val isRetryable: Boolean get() = isRetryableHttpCode(httpCode)
    }
}

data class BatchUploadResponse(val results: List<ItemResult>) {
    val acks: List<ItemResult.Ack> get() = results.filterIsInstance<ItemResult.Ack>()
    val failures: List<ItemResult.Failed> get() = results.filterIsInstance<ItemResult.Failed>()
}

// The whole request was rejected with an HTTP status (no per-item results).
class HttpStatusException(val code: Int, message: String) : Exception("HTTP $code: $message") {
    val isRetryable: Boolean get() = isRetryableHttpCode(code)
}

// 5xx, 408 (timeout) and 429 (rate limit) are transient; other 4xx are permanent.
fun isRetryableHttpCode(code: Int): Boolean = code >= 500 || code == 408 || code == 429

interface UserRemoteApi {
    // Throws IOException when the network is unavailable.
    suspend fun fetchUsers(): List<RemoteUser>

    // Throws IOException (transient network failure) or HttpStatusException (whole request).
    // Otherwise returns one result per uploaded item.
    suspend fun uploadBatch(items: List<MutationUpload>): BatchUploadResponse
}
