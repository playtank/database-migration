package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.engine.SyncEngine
import com.playtank.databasemigration.sync.resolver.ConflictFlaggingResolver
import com.playtank.databasemigration.sync.support.FakeSyncApi
import com.playtank.databasemigration.sync.support.assertIntentPreserved
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConflictFlaggingResolverTest {

    private lateinit var db: SyncDatabase
    private val api = FakeSyncApi()
    private lateinit var engine: SyncEngine
    private lateinit var repo: SyncRepository

    @Before fun setUp() {
        db = inMemorySyncDb()
        engine = SyncEngine(db, api, ConflictFlaggingResolver)
        repo = SyncRepository(db.syncItemDao())
        api.seed(remoteItem("a"))
    }

    @After fun tearDown() { db.close() }

    @Test
    fun newerDifferentRemoteIntent_flagsRow_andKeepsLocalIntent() = runTest {
        engine.pull()
        repo.setSaved("a", true) // local v1

        // Another device changed intent to v3 on the server.
        api.setRemoteIntent("a", isSaved = false, isPinned = true, intentVersion = 3)
        api.updateCatalog("a", priceCents = 800)
        engine.pull()

        val row = db.syncItemDao().getById("a")!!
        assertEquals(800L, row.server.priceCents)
        assertIntentPreserved(row, isSaved = true, isPinned = false, localIntentVersion = 1, isPendingSync = true)
        assertTrue(row.intent.needsReview)
        assertEquals(false, row.intent.conflictRemoteIsSaved)
        assertEquals(true, row.intent.conflictRemoteIsPinned)
        assertEquals(3L, row.intent.conflictRemoteIntentVersion)
    }

    @Test
    fun staleRemoteIntent_isNotFlagged() = runTest {
        engine.pull()
        repo.setSaved("a", true)
        repo.setPinned("a", true) // local v2; server still has v0 with different values

        api.updateCatalog("a", priceCents = 800)
        engine.pull()

        val row = db.syncItemDao().getById("a")!!
        assertFalse(row.intent.needsReview)
        assertNull(row.intent.conflictRemoteIntentVersion)
        assertIntentPreserved(row, isSaved = true, isPinned = true, localIntentVersion = 2, isPendingSync = true)
    }

    @Test
    fun newerRemoteIntentWithSameValues_isNotFlagged() = runTest {
        engine.pull()
        repo.setSaved("a", true) // local v1

        api.setRemoteIntent("a", isSaved = true, isPinned = false, intentVersion = 4)
        engine.pull()

        assertFalse(db.syncItemDao().getById("a")!!.intent.needsReview)
    }
}
