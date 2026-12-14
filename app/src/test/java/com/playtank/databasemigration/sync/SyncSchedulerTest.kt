package com.playtank.databasemigration.sync

import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.sync.remote.FakeUserRemoteApi
import com.playtank.databasemigration.sync.support.inMemoryDb
import com.playtank.databasemigration.sync.support.testContext
import com.playtank.databasemigration.sync.work.SyncScheduler
import com.playtank.databasemigration.sync.work.SyncWorkerFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

// Test 3 (scheduling half): network constraint, exponential backoff, unique APPEND_OR_REPLACE work.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncSchedulerTest {

    private lateinit var db: AppDatabaseV2

    @Before fun setUp() {
        db = inMemoryDb()
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(SyncWorkerFactory(database = { db }, api = { FakeUserRemoteApi() }))
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(testContext, config)
    }

    @After fun tearDown() = db.close()

    @Test
    fun request_requiresNetwork_andUsesExponentialBackoffOf10Seconds() {
        val spec = SyncScheduler.buildRequest().workSpec

        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(10), spec.backoffDelayDuration)
    }

    @Test
    fun enqueue_isUniqueWork_andAppendsWhileAnEarlierRunIsPending() {
        SyncScheduler.enqueueBatchUpload(testContext).result.get()
        SyncScheduler.enqueueBatchUpload(testContext).result.get()

        val infos = WorkManager.getInstance(testContext)
            .getWorkInfosForUniqueWork(SyncScheduler.UNIQUE_WORK_NAME).get()

        // Network constraint not met yet: the first waits, the appended one is blocked on it.
        assertEquals(setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED), infos.map { it.state }.toSet())
        assertEquals(2, infos.size)
    }
}
