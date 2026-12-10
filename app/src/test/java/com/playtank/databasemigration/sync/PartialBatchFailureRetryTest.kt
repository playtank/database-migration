package com.playtank.databasemigration.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.engine.SyncEngine
import com.playtank.databasemigration.sync.resolver.IntentPreservingMergeResolver
import com.playtank.databasemigration.sync.support.FakeSyncApi
import com.playtank.databasemigration.sync.support.FakeSyncApi.FailureMode
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
import com.playtank.databasemigration.sync.work.SyncWorker
import com.playtank.databasemigration.sync.work.SyncWorkerFactory
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PartialBatchFailureRetryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: SyncDatabase
    private val api = FakeSyncApi()
    private lateinit var engine: SyncEngine
    private lateinit var repo: SyncRepository

    @Before fun setUp() {
        db = inMemorySyncDb()
        engine = SyncEngine(db, api, IntentPreservingMergeResolver)
        repo = SyncRepository(db.syncItemDao())
        api.seed(remoteItem("a"), remoteItem("b"), remoteItem("c"))
    }

    @After fun tearDown() { db.close() }

    // Runs the real SyncWorker, as WorkManager would on attempt number `attempt`.
    private suspend fun runWorker(attempt: Int): Result =
        TestListenableWorkerBuilder<SyncWorker>(context)
            .setWorkerFactory(SyncWorkerFactory { engine })
            .setRunAttemptCount(attempt)
            .build()
            .doWork()

    @Test
    fun connectionDropsMidBatch_retryResendsWithoutDuplicates() = runTest {
        engine.pull()
        listOf("a", "b", "c").forEach { repo.setSaved(it, true) } // each at v1

        // Server applies "a", then the connection drops: the client receives no acks at all.
        api.failNextPushAfter(1, FailureMode.THROW)
        assertEquals(Result.retry(), runWorker(attempt = 0))

        assertEquals(1, api.applyCount("a"))
        assertEquals(0, api.applyCount("b"))
        assertEquals(3, db.syncItemDao().countPending()) // nothing lost locally

        // User edits "c" again before WorkManager retries.
        repo.setPinned("c", true) // c is now v2

        assertTrue(runWorker(attempt = 1) is Result.Success)

        // The retry resent "a" with the same key; the server did not apply it twice.
        val retryKeys = api.pushCalls[1].map { it.idempotencyKey }
        assertEquals(listOf("a:1", "b:1", "c:2"), retryKeys)
        assertEquals(1, api.applyCount("a"))
        assertEquals(1, api.applyCount("b"))
        assertEquals(1, api.applyCount("c"))

        // The newer local edit for "c" reached the server; nothing is pending.
        assertTrue(api.row("c").isSaved && api.row("c").isPinned)
        assertEquals(2L, api.row("c").intentVersion)
        assertEquals(0, db.syncItemDao().countPending())
    }

    @Test
    fun serverRejectsRestOfBatch_retrySendsOnlyUnackedItems() = runTest {
        engine.pull()
        listOf("a", "b", "c").forEach { repo.setSaved(it, true) }

        // Server applies and acks "a", rejects "b" and "c".
        api.failNextPushAfter(1, FailureMode.REJECT_REST)
        assertEquals(Result.retry(), runWorker(attempt = 0))

        val dao = db.syncItemDao()
        assertEquals(listOf("b", "c"), dao.getPending().map { it.id })

        assertTrue(runWorker(attempt = 1) is Result.Success)

        assertEquals(listOf("b", "c"), api.pushCalls[1].map { it.id })
        listOf("a", "b", "c").forEach { assertEquals("applyCount($it)", 1, api.applyCount(it)) }
        assertEquals(0, dao.countPending())
    }

    @Test
    fun workerGivesUp_afterMaxAttempts_withoutDroppingPendingRows() = runTest {
        engine.pull()
        repo.setSaved("a", true)

        assertEquals(Result.failure(), runWorker(attempt = SyncWorker.MAX_ATTEMPTS))
        assertEquals(1, db.syncItemDao().countPending())
    }
}
