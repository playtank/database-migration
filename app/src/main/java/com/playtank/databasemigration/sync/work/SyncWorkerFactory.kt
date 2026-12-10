package com.playtank.databasemigration.sync.work

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.playtank.databasemigration.sync.engine.SyncEngine

// Lets the app (or a test) choose which SyncApi and ConflictResolver the worker uses.
class SyncWorkerFactory(private val engineProvider: () -> SyncEngine) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? =
        if (workerClassName == SyncWorker::class.java.name) {
            SyncWorker(appContext, workerParameters, engineProvider())
        } else {
            null // fall back to WorkManager's default factory
        }
}
