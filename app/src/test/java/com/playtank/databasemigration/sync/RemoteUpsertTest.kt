package com.playtank.databasemigration.sync

import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.support.inMemoryDb
import com.playtank.databasemigration.sync.support.seedPending
import com.playtank.databasemigration.sync.support.seedSynced
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// 1. Conflict & insert: what a remote refresh may and may not change.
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

    // The server's copy of a user, as MainViewModel.refreshRemote builds it.
    private fun remote(id: Int, name: String, fetchedAt: Long) = UserEntityV2(
        id = id,
        name = name,
        email = "$id@server.example",
        syncState = SyncState.SYNCED,
        lastSyncedAt = fetchedAt,
    )

    @Test
    fun upsertFromRemote_insertsBrandNewRemoteRow() = runTest {
        dao.upsertFromRemote(remote(3, "Brand new", fetchedAt = 2_000))

        val inserted = dao.getById(3)!!
        assertEquals("Brand new", inserted.name)
        assertEquals(SyncState.SYNCED, inserted.syncState)
        assertEquals(0, inserted.localVersion)
        assertEquals(2_000L, inserted.lastSyncedAt)
        assertNull(inserted.clientMutationId)
    }

    @Test
    fun upsertFromRemote_updatesSyncedRow() = runTest {
        dao.seedSynced(2, lastSyncedAt = 1_000)

        dao.upsertFromRemote(remote(2, "Server 2", fetchedAt = 2_000))

        val updated = dao.getById(2)!!
        assertEquals("Server 2", updated.name)
        assertEquals(SyncState.SYNCED, updated.syncState)
        assertEquals(2_000L, updated.lastSyncedAt)
    }

    @Test
    fun upsertFromRemote_doesNotOverwritePendingLocalEdit() = runTest {
        dao.seedPending(1)
        dao.applyUserEdit(1, "Local edit", "local@example.com", "mut-local")

        dao.upsertFromRemote(remote(1, "Server 1", fetchedAt = 2_000))

        val pending = dao.getById(1)!!
        assertEquals("Local edit", pending.name)
        assertEquals(SyncState.PENDING, pending.syncState)
        assertEquals(1, pending.localVersion)
        assertEquals("mut-local", pending.clientMutationId)
    }

    @Test
    fun upsertFromRemote_rejectsFetchThatStartedBeforeLastSync() = runTest {
        dao.seedSynced(1, lastSyncedAt = 5_000)

        dao.upsertFromRemote(remote(1, "Stale", fetchedAt = 4_000))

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
    }
}
