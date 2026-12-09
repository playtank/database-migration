package com.playtank.databasemigration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV2
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UserDaoSyncTest {

    private lateinit var db: AppDatabaseV2
    private lateinit var dao: UserDaoV2

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabaseV2::class.java).build()
        dao = db.userDao()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed() = dao.insert(UserEntityV2(id = 1, name = "Alice", email = "a@example.com"))

    @Test
    fun applyRemote_doesNotOverwritePending_butRefreshMetadataStillUpdates() = runBlocking {
        seed() // defaults to PENDING

        assertEquals(0, dao.applyRemote(1, "Remote", "r@example.com", 100L))
        assertEquals(1, dao.refreshMetadata(1, 100L))

        val row = dao.getById(1)!!
        assertEquals("Alice", row.name)
        assertEquals("a@example.com", row.email)
        assertEquals("PENDING", row.syncState)
        assertEquals(100L, row.lastSyncedAt)

        // Once synced, remote data is allowed through.
        val sent = dao.claimAndGetInFlight().single()
        assertEquals(1, dao.markSynced(1, sent.editVersion, 200L))
        assertEquals(1, dao.applyRemote(1, "Remote", "r@example.com", 300L))
        assertEquals("Remote", dao.getById(1)!!.name)
    }

    @Test
    fun editAfterClaim_keepsRowPendingWithNewValues() = runBlocking {
        seed()
        val sent = dao.claimAndGetInFlight().single()
        assertEquals("IN_FLIGHT", dao.getById(1)!!.syncState)
        assertEquals(0, sent.editVersion)

        // User edits while the push is in flight.
        dao.applyUserEdit(1, "Alice B", "b@example.com")

        // The late result of the old push must not clobber the newer edit.
        assertEquals(0, dao.markSynced(1, sent.editVersion, 500L))
        assertEquals(0, dao.markFailed(1, sent.editVersion))

        val row = dao.getById(1)!!
        assertEquals("Alice B", row.name)
        assertEquals("b@example.com", row.email)
        assertEquals("PENDING", row.syncState)
        assertEquals(1, row.editVersion)
        assertEquals(0L, row.lastSyncedAt)

        // The next sync pushes the newer version and converges.
        val resent = dao.claimAndGetInFlight().single()
        assertEquals(1, resent.editVersion)
        assertEquals(1, dao.markSynced(1, resent.editVersion, 600L))
        assertEquals("SYNCED", dao.getById(1)!!.syncState)
    }

    @Test
    fun failedPush_keepsData_andRetryConvergesToSynced() = runBlocking {
        seed()
        val sent = dao.claimAndGetInFlight().single()

        assertEquals(1, dao.markFailed(1, sent.editVersion))
        val failed = dao.getById(1)!!
        assertEquals("FAILED", failed.syncState)
        assertEquals("Alice", failed.name)
        assertEquals("a@example.com", failed.email)
        assertEquals(0L, failed.lastSyncedAt)

        // Retry picks the FAILED row up again.
        val retry = dao.claimAndGetInFlight().single()
        assertEquals(1, dao.markSynced(1, retry.editVersion, 700L))
        val done = dao.getById(1)!!
        assertEquals("SYNCED", done.syncState)
        assertEquals("Alice", done.name)
        assertEquals(700L, done.lastSyncedAt)
    }

    @Test
    fun resetInFlight_turnsOrphanedRowBackIntoPending() = runBlocking {
        seed()
        dao.claimForSync()
        assertEquals("IN_FLIGHT", dao.getById(1)!!.syncState)

        assertEquals(1, dao.resetInFlight())

        val row = dao.getById(1)!!
        assertEquals("PENDING", row.syncState)
        assertEquals("Alice", row.name)
    }

    // A fetch starts at t0, a local edit syncs at t1, the t0 response arrives at t2.
    @Test
    fun stalePullRace_doesNotOverwriteNewerSyncedValue() = runBlocking {
        val t0 = 1_000L
        val t1 = 2_000L
        seed()

        // Local edit + sync completes at t1 (after the fetch started at t0).
        dao.applyUserEdit(1, "Alice Local", "local@example.com")
        val sent = dao.claimAndGetInFlight().single()
        assertEquals(1, dao.markSynced(1, sent.editVersion, t1))

        // t2: the response of the fetch that started at t0 arrives.
        assertEquals(0, dao.applyRemote(1, "Stale Remote", "stale@example.com", t0))
        assertEquals(1, dao.refreshMetadata(1, t0)) // metadata refresh is allowed...

        val row = dao.getById(1)!!
        assertEquals("Alice Local", row.name)
        assertEquals("local@example.com", row.email)
        assertEquals("SYNCED", row.syncState)
        assertEquals(t1, row.lastSyncedAt) // ...but never moves lastSyncedAt backwards

        // A fetch that started after the sync is accepted.
        assertEquals(1, dao.applyRemote(1, "Fresh Remote", "fresh@example.com", 3_000L))
        assertEquals("Fresh Remote", dao.getById(1)!!.name)
    }

    // 3 rows are pushed: 2 succeed, 1 fails.
    @Test
    fun partialFailureAcrossThreeRows_marksEachRowIndependently() = runBlocking {
        (1..3).forEach { dao.insert(UserEntityV2(id = it, name = "User $it", email = "u$it@example.com")) }
        val claimed = dao.claimAndGetInFlight()
        assertEquals(3, claimed.size)

        // The remote accepts ids 1 and 3 and fails id 2.
        claimed.forEach { u ->
            if (u.id == 2) assertEquals(1, dao.markFailed(u.id, u.editVersion))
            else assertEquals(1, dao.markSynced(u.id, u.editVersion, 100L))
        }

        assertEquals("SYNCED", dao.getById(1)!!.syncState)
        assertEquals("FAILED", dao.getById(2)!!.syncState)
        assertEquals("SYNCED", dao.getById(3)!!.syncState)
        assertEquals("User 2", dao.getById(2)!!.name) // failed row keeps its data
        assertEquals(0L, dao.getById(2)!!.lastSyncedAt)

        // Unsynced rows stay protected from remote refreshes, whatever fetchedAt is.
        assertEquals(0, dao.applyRemote(2, "Remote", "r@example.com", 9_999L))

        // Retry only picks up the failed row and converges.
        val retry = dao.claimAndGetInFlight()
        assertEquals(listOf(2), retry.map { it.id })
        assertEquals(1, dao.markSynced(2, retry.single().editVersion, 200L))
        assertEquals(setOf("SYNCED"), dao.getAll().map { it.syncState }.toSet())
    }

    // Push succeeds, then the process dies before markSynced. The retry re-pushes the same
    // (id, editVersion); the (fake) server deduplicates on that key.
    @Test
    fun interruptedMarkSynced_retryWithSameVersionConverges() = runBlocking {
        dao.insert(UserEntityV2(id = 1, name = "Done", email = "d@example.com"))
        dao.insert(UserEntityV2(id = 2, name = "Interrupted", email = "i@example.com"))

        val serverApplied = mutableSetOf<Pair<Int, Int>>() // dedup key: (id, editVersion)
        var pushes = 0
        fun push(u: UserEntityV2) {
            pushes++
            serverApplied.add(u.id to u.editVersion)
        }

        val claimed = dao.claimAndGetInFlight()
        // Row 1 completes fully.
        push(claimed.first { it.id == 1 })
        assertEquals(1, dao.markSynced(1, 0, 100L))
        // Row 2: push reaches the server, then "crash" before markSynced runs.
        push(claimed.first { it.id == 2 })
        assertEquals("IN_FLIGHT", dao.getById(2)!!.syncState)

        // Next open: recovery. Already SYNCED rows are not rolled back.
        assertEquals(1, dao.resetInFlight())
        assertEquals("SYNCED", dao.getById(1)!!.syncState)
        assertEquals("PENDING", dao.getById(2)!!.syncState)

        // Retry pushes row 2 again with the same (id, editVersion) and converges.
        val retry = dao.claimAndGetInFlight().single()
        assertEquals(0, retry.editVersion)
        push(retry)
        assertEquals(1, dao.markSynced(2, retry.editVersion, 200L))

        assertEquals(3, pushes)                 // row 2 was pushed twice
        assertEquals(2, serverApplied.size)     // the server applied each (id, editVersion) once
        assertEquals(setOf("SYNCED"), dao.getAll().map { it.syncState }.toSet())
        assertEquals("Interrupted", dao.getById(2)!!.name)
        assertEquals(0, dao.getById(2)!!.editVersion) // no spurious version bump

        // Repeating markSynced for the same version is a harmless no-op.
        assertEquals(0, dao.markSynced(2, 0, 300L))
        assertEquals(200L, dao.getById(2)!!.lastSyncedAt)
    }
}
