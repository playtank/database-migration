package com.playtank.databasemigration

import android.app.Application
import androidx.work.Configuration
import com.playtank.databasemigration.sync.SyncContainer

// Supplies WorkManager with SyncWorkerFactory. The default WorkManager initializer is
// removed in AndroidManifest.xml so this configuration is used.
class DatabaseMigrationApp : Application(), Configuration.Provider {

    val syncContainer: SyncContainer by lazy { SyncContainer(this) }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(syncContainer.workerFactory)
            .build()
}
