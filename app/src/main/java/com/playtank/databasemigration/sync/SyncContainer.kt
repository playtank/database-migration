package com.playtank.databasemigration.sync

import android.content.Context
import androidx.room.Room
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.migration.ALL_MIGRATIONS
import com.playtank.databasemigration.sync.remote.FakeUserRemoteApi
import com.playtank.databasemigration.sync.work.SyncWorkerFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Process-wide objects shared by the screen and SyncUploadWorker: one database instance
// (so Room's Flow sees the worker's writes) and one fake server.
class SyncContainer(context: Context) {

    private val appContext = context.applicationContext

    // Slow enough to tap "Edit row 1" while an upload is in flight.
    val remoteApi = FakeUserRemoteApi(latencyMs = 1_500)

    private val _lastReport = MutableStateFlow("")
    // Latest worker attempt summary, e.g. "Attempt 1: 1 ACKed, 2 failed (HTTP 503) → retrying".
    val lastReport: StateFlow<String> = _lastReport.asStateFlow()

    @Volatile private var db: AppDatabaseV2? = null

    // Opens app_database at v4, running any pending migrations on first use.
    fun database(): AppDatabaseV2 =
        db ?: synchronized(this) {
            db ?: Room.databaseBuilder(appContext, AppDatabaseV2::class.java, AppDatabaseV2.NAME)
                .addMigrations(*ALL_MIGRATIONS)
                .build()
                .also { db = it }
        }

    // Call only when no worker is running (see MigrationViewModel.stopSyncWork).
    fun closeDatabase() = synchronized(this) {
        db?.close()
        db = null
    }

    fun report(message: String) {
        _lastReport.value = message
    }

    val workerFactory = SyncWorkerFactory(
        database = ::database,
        api = { remoteApi },
        onReport = ::report,
    )
}
