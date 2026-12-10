package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.data.SyncItemDao
import com.playtank.databasemigration.sync.data.updateServerMetadata
import com.playtank.databasemigration.sync.support.assertIntentPreserved
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncItemDaoTest {

    private lateinit var db: SyncDatabase
    private lateinit var dao: SyncItemDao

    @Before fun setUp() {
        db = inMemorySyncDb()
        dao = db.syncItemDao()
    }

    @After fun tearDown() { db.close() }

    @Test
    fun localEdit_bumpsVersion_andMarksPending() = runTest {
        dao.upsert(remoteItem("a").toNewEntity())

        dao.setSaved("a", true)
        dao.setPinned("a", true)

        assertIntentPreserved(dao.getById("a"), isSaved = true, isPinned = true, localIntentVersion = 2, isPendingSync = true)
    }

    @Test
    fun updateServerMetadata_neverTouchesIntentColumns() = runTest {
        dao.upsert(remoteItem("a").toNewEntity())
        dao.setSaved("a", true)

        val changed = dao.updateServerMetadata("a", remoteItem("a", priceCents = 1, remoteVersion = 2).toServerMetadata())

        assertEquals(1, changed)
        assertEquals(1L, dao.getById("a")!!.server.priceCents)
        assertIntentPreserved(dao.getById("a"), isSaved = true, isPinned = false, localIntentVersion = 1, isPendingSync = true)
    }

    @Test
    fun updateServerMetadata_ignoresOlderSnapshot() = runTest {
        dao.upsert(remoteItem("a", priceCents = 500, remoteVersion = 5).toNewEntity())

        val changed = dao.updateServerMetadata("a", remoteItem("a", priceCents = 999, remoteVersion = 4).toServerMetadata())

        assertEquals(0, changed)
        assertEquals(500L, dao.getById("a")!!.server.priceCents)
    }

    @Test
    fun markSynced_withStaleBatchVersion_keepsPending() = runTest {
        dao.upsert(remoteItem("a").toNewEntity())
        dao.setSaved("a", true)  // v1, captured by a batch
        dao.setSaved("a", false) // v2, edited before the ack

        assertEquals(0, dao.markSynced("a", batchItemVersion = 1))
        assertEquals(1, dao.countPending())

        assertEquals(1, dao.markSynced("a", batchItemVersion = 2))
        assertEquals(0, dao.countPending())
    }

    @Test
    fun observeAll_emitsRowsInSortOrder() = runTest {
        dao.upsert(remoteItem("b").toNewEntity().let { it.copy(server = it.server.copy(sortOrder = 2)) })
        dao.upsert(remoteItem("a").toNewEntity().let { it.copy(server = it.server.copy(sortOrder = 1)) })

        assertEquals(listOf("a", "b"), dao.observeAll().first().map { it.id })
    }
}
