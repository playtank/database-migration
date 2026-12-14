package com.playtank.databasemigration.sync.work

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.sync.remote.UserRemoteApi

// Supplies SyncUploadWorker's dependencies; the app and tests choose the DB and API.
class SyncWorkerFactory(
    private val database: () -> AppDatabaseV2,
    private val api: () -> UserRemoteApi,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onReport: (String) -> Unit = {},
) : WorkerFactory() {

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? =
        if (workerClassName == SyncUploadWorker::class.java.name) {
            SyncUploadWorker(appContext, workerParameters, database(), api(), clock, onReport)
        } else {
            null // fall back to the default factory
        }
}
