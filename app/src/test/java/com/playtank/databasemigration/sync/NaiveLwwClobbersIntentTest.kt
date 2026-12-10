package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.engine.SyncEngine
import com.playtank.databasemigration.sync.resolver.NaiveLastWriteWinsResolver
import com.playtank.databasemigration.sync.support.FakeSyncApi
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Documents the failure the other resolvers exist to prevent.
// These assertions describe the bug: under the domain rule, this outcome is wrong.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NaiveLwwClobbersIntentTest {

    private lateinit var db: SyncDatabase
    private val api = FakeSyncApi()

    @Before fun setUp() { db = inMemorySyncDb() }
    @After fun tearDown() { db.close() }

    @Test
    fun backgroundRefresh_wipesUnpushedUserIntent() = runTest {
        val engine = SyncEngine(db, api, NaiveLastWriteWinsResolver)
        val repo = SyncRepository(db.syncItemDao())
        api.seed(remoteItem("a", priceCents = 1_000))
        engine.pull()

        // User saves and pins the item, but there is no network yet, so nothing is pushed.
        repo.setSaved("a", true)
        repo.setPinned("a", true)

        // Server changes the price; a background refresh brings it in.
        api.updateCatalog("a", priceCents = 900)
        engine.pull()

        val row = db.syncItemDao().getById("a")!!
        assertEquals("metadata refresh applied", 900L, row.server.priceCents)

        // ❌ The user's edits are gone and the row is no longer pending.
        assertFalse("isSaved was clobbered", row.intent.isSaved)
        assertFalse("isPinned was clobbered", row.intent.isPinned)
        assertEquals("version reset to the server's", 0L, row.intent.localIntentVersion)
        assertFalse("pending flag was cleared", row.intent.isPendingSync)

        // ❌ So the edit is never sent: the server never learns the user saved the item.
        val report = engine.push()
        assertEquals(0, report.sent)
        assertTrue(api.pushCalls.isEmpty())
        assertFalse(api.row("a").isSaved)
    }
}
