package com.playtank.databasemigration.sync

import androidx.work.ListenableWorker.Result
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.remote.ChaosMode
import com.playtank.databasemigration.sync.remote.FakeUserRemoteApi
import com.playtank.databasemigration.sync.support.HeldUploadApi
import com.playtank.databasemigration.sync.support.inMemoryDb
import com.playtank.databasemigration.sync.support.seedPending
import com.playtank.databasemigration.sync.support.state
import com.playtank.databasemigration.sync.support.uploadWorker
import com.playtank.databasemigration.sync.work.SyncUploadWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// 2–4. Batch upload: partial failure, idempotent retry, chaos/backoff policy, in-flight edits.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncUploadWorkerTest {

    private lateinit var db: AppDatabaseV2
    private lateinit var dao: UserDaoV2
    private val server = FakeUserRemoteApi()

    @Before fun setUp() {
        db = inMemoryDb()
        dao = db.userDao()
    }

    @After fun tearDown() = db.close()

    @Test
    fun emptyQueue_succeedsWithoutCallingServer() = runTest {
        server.mode = ChaosMode.PERMANENT_4XX // would fail if called

        assertTrue(uploadWorker(db, server).doWork() is Result.Success)
    }

    @Test
    fun normal_acksEveryItem_andMarksRowsSynced() = runTest {
        dao.seedPending(1, 2)

        val result = uploadWorker(db, server, clock = { 7_000L }).doWork()

        assertTrue(result is Result.Success)
        assertEquals(SyncState.SYNCED, dao.state(1))
        assertEquals(SyncState.SYNCED, dao.state(2))
        assertEquals(7_000L, dao.getById(1)!!.lastSyncedAt)
        assertEquals("User 1", server.serverUser(1)!!.name)
    }

    // Test 2: partial batch failure, then an idempotent retry.
    @Test
    fun partialBatchFailure_acksFirstItem_keepsSecondPending_andRetryCompletesIt() = runTest {
        dao.seedPending(1, 2)
        server.mode = ChaosMode.PARTIAL_BATCH_FAILURE

        assertEquals(Result.retry(), uploadWorker(db, server, attempt = 0).doWork())

        assertEquals(SyncState.SYNCED, dao.state(1))
        assertEquals(SyncState.PENDING, dao.state(2))
        assertEquals("seed-2", dao.getById(2)!!.clientMutationId) // same key for the retry
        assertEquals(0, server.timesApplied(2))

        server.mode = ChaosMode.NORMAL
        assertTrue(uploadWorker(db, server, attempt = 1).doWork() is Result.Success)

        assertEquals(SyncState.SYNCED, dao.state(2))
        assertEquals(1, server.timesReceived("seed-1")) // the ACKed row was not resent
        assertEquals(2, server.timesReceived("seed-2"))
        assertEquals(1, server.timesApplied(1))
        assertEquals(1, server.timesApplied(2))
    }

    // The server applied the batch but the reply was lost; the resend must not apply it twice.
    @Test
    fun responseLostAfterServerApplied_retryWithSameMutationIdIsDeduplicated() = runTest {
        dao.seedPending(1, 2)
        server.mode = ChaosMode.NETWORK_CHAOS

        assertEquals(Result.retry(), uploadWorker(db, server, attempt = 0).doWork())
        assertEquals(SyncState.PENDING, dao.state(1))
        assertEquals(SyncState.PENDING, dao.state(2))
        assertEquals(1, server.timesApplied(1)) // the server did apply it

        server.mode = ChaosMode.NORMAL
        assertTrue(uploadWorker(db, server, attempt = 1).doWork() is Result.Success)

        assertEquals(SyncState.SYNCED, dao.state(1))
        assertEquals(SyncState.SYNCED, dao.state(2))
        listOf("seed-1", "seed-2").forEach { assertEquals("received $it", 2, server.timesReceived(it)) }
        listOf(1, 2).forEach { assertEquals("applied $it", 1, server.timesApplied(it)) }
    }

    // Test 3: network chaos retries with backoff, then gives up; permanent 4xx fails at once.
    @Test
    fun networkChaos_retriesWhileAttemptsRemain_andKeepsRowsPending() = runTest {
        dao.seedPending(1)
        server.mode = ChaosMode.NETWORK_CHAOS

        for (attempt in 0 until SyncUploadWorker.MAX_RETRIES) {
            assertEquals("attempt $attempt", Result.retry(), uploadWorker(db, server, attempt).doWork())
            assertEquals(SyncState.PENDING, dao.state(1))
        }

        val last = uploadWorker(db, server, attempt = SyncUploadWorker.MAX_RETRIES).doWork()
        assertTrue(last is Result.Failure)
        assertEquals(SyncState.PENDING, dao.state(1))
    }

    @Test
    fun permanent4xx_failsImmediately_withoutRetrying_andKeepsRowsPending() = runTest {
        dao.seedPending(1, 2)
        server.mode = ChaosMode.PERMANENT_4XX

        val result = uploadWorker(db, server, attempt = 0).doWork()

        assertTrue(result is Result.Failure)
        val message = (result as Result.Failure).outputData.getString(SyncUploadWorker.KEY_MESSAGE)!!
        assertTrue(message, message.contains("HTTP 400"))
        assertEquals(SyncState.PENDING, dao.state(1))
        assertEquals(SyncState.PENDING, dao.state(2))
        assertEquals(0, server.timesApplied(1))
    }

    // Test 4: an edit made while the upload is in flight survives the stale ACK.
    @Test
    fun editWhileUploadInFlight_staleAckDoesNotMarkNewerEditSynced() = runTest {
        dao.seedPending(1)
        val held = HeldUploadApi(server)
        val upload = async { uploadWorker(db, held).doWork() }
        held.serverApplied.await() // server applied localVersion 0; ACK not delivered yet

        dao.applyUserEdit(1, "Edited in flight", "inflight@example.com", "mut-inflight")
        held.release()
        val result = upload.await()

        assertTrue(result is Result.Success)
        val row = dao.getById(1)!!
        assertEquals(SyncState.PENDING, row.syncState)
        assertEquals(1, row.localVersion)
        assertEquals("Edited in flight", row.name)
        assertEquals("mut-inflight", row.clientMutationId)
        assertEquals("User 1", server.serverUser(1)!!.name) // server only has the old version

        // The next upload sends the newer edit and marks it SYNCED.
        assertTrue(uploadWorker(db, server).doWork() is Result.Success)
        assertEquals(SyncState.SYNCED, dao.state(1))
        assertEquals("Edited in flight", server.serverUser(1)!!.name)
    }

    @Test
    fun pendingRowWithoutMutationId_getsOneBeforeUpload() = runTest {
        dao.insert(UserEntityV2(id = 1, name = "Legacy", email = "l@example.com")) // no key

        assertTrue(uploadWorker(db, server).doWork() is Result.Success)

        val row = dao.getById(1)!!
        assertEquals(SyncState.SYNCED, row.syncState)
        assertTrue(row.clientMutationId!!.isNotBlank())
        assertEquals(1, server.timesReceived(row.clientMutationId!!))
    }

    @Test
    fun successOutput_reportsSyncedCount() = runTest {
        dao.seedPending(1, 2, 3)

        val result = uploadWorker(db, server).doWork() as Result.Success

        assertEquals(3, result.outputData.getInt(SyncUploadWorker.KEY_SYNCED, -1))
    }
}
