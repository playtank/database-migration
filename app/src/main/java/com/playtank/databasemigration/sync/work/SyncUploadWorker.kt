package com.playtank.databasemigration.sync.work

import android.content.Context
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.remote.BatchUploadResponse
import com.playtank.databasemigration.sync.remote.HttpStatusException
import com.playtank.databasemigration.sync.remote.MutationUpload
import com.playtank.databasemigration.sync.remote.UserRemoteApi
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.UUID

// Uploads every PENDING row in one batch request.
//
// - Rows become SYNCED only after a server ACK, and only if localVersion still matches
//   the version that was sent; an edit made during the upload stays PENDING.
// - Failed items stay PENDING. Transient failures (network, 5xx) retry with exponential
//   backoff while runAttemptCount < MAX_RETRIES; permanent 4xx fails immediately.
// - Every item carries its clientMutationId, so a resent item is applied only once.
// - Cancellation keeps every row already marked SYNCED; the rest stay PENDING.
class SyncUploadWorker(
    context: Context,
    params: WorkerParameters,
    private val database: AppDatabaseV2,
    private val api: UserRemoteApi,
    private val clock: () -> Long,
    private val onReport: (String) -> Unit,
) : CoroutineWorker(context, params) {

    private val attempt get() = runAttemptCount + 1

    override suspend fun doWork(): Result {
        val dao = database.userDao()
        val batch = dao.getPendingMutations().mapNotNull { withMutationId(dao, it) }
        if (batch.isEmpty()) return success(synced = 0, "Nothing to upload.")

        setProgress(workDataOf(KEY_MESSAGE to "Uploading ${batch.size} row(s)…"))

        val response = try {
            api.uploadBatch(batch.map { it.toUpload() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            return if (e.isRetryable) retryOrFail("${e.message}") else failPermanently("${e.message}")
        } catch (e: IOException) {
            return retryOrFail("Network error: ${e.message}")
        }

        // Apply every ACK in one transaction.
        val now = clock()
        val sentById = batch.associateBy { it.id }
        var synced = 0
        var superseded = 0
        database.withTransaction {
            for (ack in response.acks) {
                val sent = sentById[ack.id] ?: continue
                if (ack.clientMutationId != sent.clientMutationId) continue
                if (dao.markAsSyncedIfVersionMatches(sent.id, sent.localVersion, now) == 1) synced++
                else superseded++
            }
        }

        val answered = response.results.map { it.id }.toSet()
        val unanswered = batch.count { it.id !in answered } // treated as a transient failure
        val permanent = response.failures.filterNot { it.isRetryable }
        val transient = response.failures.count { it.isRetryable } + unanswered

        val summary = buildString {
            append("$synced ACKed")
            if (superseded > 0) append(", $superseded edited during upload (still PENDING)")
            if (transient > 0) append(", $transient failed (${failureCodes(response)})")
            if (permanent.isNotEmpty()) append(", ${permanent.size} rejected (${permanent.joinToString { "HTTP ${it.httpCode}" }})")
        }
        return when {
            permanent.isNotEmpty() -> failPermanently(summary)
            transient > 0 -> retryOrFail(summary)
            else -> success(synced, summary)
        }
    }

    // Gives a PENDING row an idempotency key if it has none (e.g. created before v4).
    private suspend fun withMutationId(dao: UserDaoV2, row: UserEntityV2): UserEntityV2? {
        if (row.clientMutationId != null) return row
        dao.assignMutationIdIfMissing(row.id, UUID.randomUUID().toString())
        return dao.getById(row.id)?.takeIf { it.syncState == SyncState.PENDING && it.clientMutationId != null }
    }

    private fun success(synced: Int, summary: String): Result {
        report("Attempt $attempt: $summary")
        return Result.success(output("Sync succeeded: $summary", synced))
    }

    private fun retryOrFail(reason: String): Result =
        if (runAttemptCount < MAX_RETRIES) {
            report("Attempt $attempt: $reason → retrying with exponential backoff")
            Result.retry()
        } else {
            val message = "Attempt $attempt: $reason → gave up after $attempt attempts; failed rows stay PENDING"
            report(message)
            Result.failure(output(message))
        }

    private fun failPermanently(reason: String): Result {
        val message = "Attempt $attempt: $reason → permanent error, not retried; rows stay PENDING"
        report(message)
        return Result.failure(output(message))
    }

    private fun report(message: String) = onReport(message)

    private fun output(message: String, synced: Int = 0): Data =
        workDataOf(KEY_MESSAGE to message, KEY_SYNCED to synced)

    private fun failureCodes(response: BatchUploadResponse): String =
        response.failures.filter { it.isRetryable }.map { it.httpCode }.distinct()
            .joinToString { "HTTP $it" }.ifEmpty { "no response" }

    private fun UserEntityV2.toUpload() =
        MutationUpload(id, name, email, localVersion, clientMutationId!!)

    companion object {
        const val MAX_RETRIES = 3
        const val KEY_MESSAGE = "message"
        const val KEY_SYNCED = "synced"
    }
}
