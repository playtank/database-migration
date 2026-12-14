package com.playtank.databasemigration.sync

import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.RemoteApplySummary
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.sync.remote.RemoteUser
import com.playtank.databasemigration.sync.support.inMemoryDb
import com.playtank.databasemigration.sync.support.seedPending
import com.playtank.databasemigration.sync.support.seedSynced
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// 1. Conflict & insert: upsertFromRemote and the local-edit / ACK guards.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteUpsertTest {

    private lateinit var db: AppDatabaseV2
    private lateinit var dao: UserDaoV2

    @Before fun setUp() {
        db = inMemoryDb()
        dao = db.userDao()
    }

    @After fun tearDown() = db.close()

    @Test
    fun upsertFromRemote_preservesPending_updatesSynced_insertsNew() = runTest {
        dao.seedPending(1)
        dao.applyUserEdit(1, "Local edit", "local@example.com", "mut-local")
        dao.seedSynced(2, lastSyncedAt = 1_000)

        val summary = dao.upsertFromRemote(
            listOf(
                RemoteUser(1, "Server 1", "s1@server.example"),
                RemoteUser(2, "Server 2", "s2@server.example"),
                RemoteUser(3, "Brand new", "new@server.example"),
            ),
            fetchedAt = 2_000,
        )

        assertEquals(RemoteApplySummary(inserted = 1, updated = 1, preservedPending = 1, skippedStale = 0), summary)

        val pending = dao.getById(1)!!
        assertEquals("Local edit", pending.name)
        assertEquals(SyncState.PENDING, pending.syncState)
        assertEquals(1, pending.localVersion)
        assertEquals("mut-local", pending.clientMutationId)

        val updated = dao.getById(2)!!
        assertEquals("Server 2", updated.name)
        assertEquals(SyncState.SYNCED, updated.syncState)
        assertEquals(2_000L, updated.lastSyncedAt)
        assertNull(updated.clientMutationId)

        val inserted = dao.getById(3)!!
        assertEquals("Brand new", inserted.name)
        assertEquals(SyncState.SYNCED, inserted.syncState)
        assertEquals(0, inserted.localVersion)
        assertEquals(2_000L, inserted.lastSyncedAt)
        assertNull(inserted.clientMutationId)
    }

    @Test
    fun upsertFromRemote_rejectsFetchThatStartedBeforeLastSync() = runTest {
        dao.seedSynced(1, lastSyncedAt = 5_000)

        val summary = dao.upsertFromRemote(listOf(RemoteUser(1, "Stale", "stale@server.example")), fetchedAt = 4_000)

        assertEquals(1, summary.skippedStale)
        assertEquals("User 1", dao.getById(1)!!.name)
        assertEquals(5_000L, dao.getById(1)!!.lastSyncedAt)
    }

    @Test
    fun applyUserEdit_setsNewMutationId_bumpsVersion_andMarksPending() = runTest {
        dao.seedSynced(1, lastSyncedAt = 1_000)

        dao.applyUserEdit(1, "Edit A", "a@example.com", "mut-a")
        dao.applyUserEdit(1, "Edit B", "b@example.com", "mut-b")

        val row = dao.getById(1)!!
        assertEquals(SyncState.PENDING, row.syncState)
        assertEquals(2, row.localVersion)
        assertEquals("mut-b", row.clientMutationId)
        assertNotEquals("mut-a", row.clientMutationId)
    }

    @Test
    fun markAsSynced_onlyWhenPendingAndVersionMatches() = runTest {
        dao.seedPending(1)
        dao.applyUserEdit(1, "Edit", "e@example.com", "mut-1") // localVersion 1

        assertEquals(0, dao.markAsSyncedIfVersionMatches(1, expectedVersion = 0, syncedAt = 9_000))
        assertEquals(SyncState.PENDING, dao.getById(1)!!.syncState)

        assertEquals(1, dao.markAsSyncedIfVersionMatches(1, expectedVersion = 1, syncedAt = 9_000))
        assertEquals(SyncState.SYNCED, dao.getById(1)!!.syncState)
        assertEquals(9_000L, dao.getById(1)!!.lastSyncedAt)

        // A repeated ACK for an already SYNCED row changes nothing.
        assertEquals(0, dao.markAsSyncedIfVersionMatches(1, expectedVersion = 1, syncedAt = 10_000))
        assertEquals(9_000L, dao.getById(1)!!.lastSyncedAt)
    }
}
