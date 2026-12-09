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
}
