package com.playtank.databasemigration.sync.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.playtank.databasemigration.sync.engine.SyncEngine
import kotlinx.coroutines.CancellationException

// Runs one push + pull. Retries (with the request's backoff) while anything is still pending,
// including after a mid-batch network failure. Pending rows live in the database, so a retry
// always rebuilds its batch from current state and never loses a local edit.
class SyncWorker(
    context: Context,
    params: WorkerParameters,
    private val engine: SyncEngine,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (runAttemptCount >= MAX_ATTEMPTS) return Result.failure()

        return try {
            val report = engine.sync()
            if (report.pendingAfter == 0) {
                Result.success(workDataOf(KEY_SYNCED to report.push.synced, KEY_PULLED to report.pulled))
            } else {
                Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 10
        const val KEY_SYNCED = "synced"
        const val KEY_PULLED = "pulled"
    }
}
