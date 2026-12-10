package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.Availability
import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.engine.SyncEngine
import com.playtank.databasemigration.sync.resolver.IntentPreservingMergeResolver
import com.playtank.databasemigration.sync.support.FakeSyncApi
import com.playtank.databasemigration.sync.support.assertIntentPreserved
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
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
class IntentPreservingMergeTest {

    private lateinit var db: SyncDatabase
    private val api = FakeSyncApi()
    private lateinit var engine: SyncEngine
    private lateinit var repo: SyncRepository

    @Before fun setUp() {
        db = inMemorySyncDb()
        engine = SyncEngine(db, api, IntentPreservingMergeResolver)
        repo = SyncRepository(db.syncItemDao())
    }

    @After fun tearDown() { db.close() }

    @Test
    fun backgroundRefresh_updatesMetadata_andKeepsUnpushedIntent() = runTest {
        api.seed(remoteItem("a", priceCents = 1_000))
        engine.pull()
        repo.setSaved("a", true)
        repo.setPinned("a", true)

        // Same sequence as the naive test: server changes metadata, background refresh runs.
        api.updateCatalog("a", priceCents = 900, availability = Availability.LOW_STOCK)
        engine.pull()

        val row = db.syncItemDao().getById("a")
        assertEquals(900L, row!!.server.priceCents)
        assertEquals(Availability.LOW_STOCK, row.server.availability)
        assertEquals(2L, row.server.remoteVersion)
        assertIntentPreserved(row, isSaved = true, isPinned = true, localIntentVersion = 2, isPendingSync = true)
    }

    @Test
    fun conflictingRemoteIntent_doesNotOverwriteLocalIntent() = runTest {
        api.seed(remoteItem("a"))
        engine.pull()
        repo.setSaved("a", true) // local v1, pending

        // Server snapshot disagrees on intent and also carries new metadata.
        api.setRemoteIntent("a", isSaved = false, isPinned = true, intentVersion = 5)
        api.updateCatalog("a", priceCents = 750)
        engine.pull()

        val row = db.syncItemDao().getById("a")
        assertEquals(750L, row!!.server.priceCents)
        assertIntentPreserved(row, isSaved = true, isPinned = false, localIntentVersion = 1, isPendingSync = true)
    }

    @Test
    fun pendingIntentIsPushed_thenClearedOnAck() = runTest {
        api.seed(remoteItem("a"))
        engine.pull()
        repo.setSaved("a", true)
        api.updateCatalog("a", priceCents = 900)

        val report = engine.sync()

        assertEquals(1, report.push.synced)
        assertEquals(0, report.pendingAfter)
        assertTrue(api.row("a").isSaved)
        val row = db.syncItemDao().getById("a")
        assertEquals(900L, row!!.server.priceCents)
        assertIntentPreserved(row, isSaved = true, isPinned = false, localIntentVersion = 1, isPendingSync = false)
    }
}
