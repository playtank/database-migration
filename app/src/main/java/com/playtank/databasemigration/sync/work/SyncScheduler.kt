package com.playtank.databasemigration.sync.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object SyncScheduler {
    const val UNIQUE_WORK_NAME = "batch_sync_upload"
    const val BACKOFF_SECONDS = 10L

    fun buildRequest(): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<SyncUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

    // One upload chain at a time. APPEND_OR_REPLACE queues a new run after a running one,
    // and replaces a chain that already failed instead of failing with it.
    fun enqueueBatchUpload(context: Context): Operation =
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, buildRequest())

    fun cancel(context: Context): Operation =
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
}
