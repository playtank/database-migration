package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.engine.SyncEngine
import com.playtank.databasemigration.sync.resolver.IntentPreservingMergeResolver
import com.playtank.databasemigration.sync.support.FakeSyncApi
import com.playtank.databasemigration.sync.support.assertIntentPreserved
import com.playtank.databasemigration.sync.support.inMemorySyncDb
import com.playtank.databasemigration.sync.support.remoteItem
import kotlinx.coroutines.async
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConcurrentLocalEditTest {

    private lateinit var db: SyncDatabase
    private val api = FakeSyncApi()
    private lateinit var engine: SyncEngine
    private lateinit var repo: SyncRepository

    @Before fun setUp() {
        db = inMemorySyncDb()
        engine = SyncEngine(db, api, IntentPreservingMergeResolver)
        repo = SyncRepository(db.syncItemDao())
        api.seed(remoteItem("a"))
    }

    @After fun tearDown() { db.close() }

    @Test
    fun editWhileReplyInFlight_staysPending_andIsNotClobbered() = runTest {
        engine.pull()
        repo.setSaved("a", true) // v1: this is what the batch will capture

        val gate = api.holdNextReply()
        val inFlight = async { engine.push() }
        gate.requestReceived.await() // server has applied v1; reply not delivered yet

        // User changes their mind before the reply arrives.
        repo.setSaved("a", false)
        repo.setPinned("a", true) // now v3

        gate.release()
        val report = inFlight.await()

        // The stale ack for v1 must not clear pending or touch the newer edit.
        assertEquals(0, report.synced)
        assertEquals(listOf("a"), report.superseded)
        assertIntentPreserved(
            db.syncItemDao().getById("a"),
            isSaved = false, isPinned = true, localIntentVersion = 3, isPendingSync = true,
        )
        assertEquals(1L, api.row("a").intentVersion)

        // The next push sends v3 and only then clears pending.
        val next = engine.push()
        assertEquals(1, next.synced)
        assertIntentPreserved(
            db.syncItemDao().getById("a"),
            isSaved = false, isPinned = true, localIntentVersion = 3, isPendingSync = false,
        )
        assertFalse(api.row("a").isSaved)
        assertTrue(api.row("a").isPinned)
        assertEquals(3L, api.row("a").intentVersion)
    }

    @Test
    fun refreshWhilePushInFlight_keepsNewerLocalEdit() = runTest {
        engine.pull()
        repo.setSaved("a", true) // v1

        val gate = api.holdNextReply()
        val inFlight = async { engine.push() }
        gate.requestReceived.await()

        repo.setPinned("a", true) // v2 during flight
        api.updateCatalog("a", priceCents = 650)
        engine.pull() // background refresh while the push reply is still pending

        gate.release()
        inFlight.await()

        val row = db.syncItemDao().getById("a")
        assertEquals(650L, row!!.server.priceCents)
        assertIntentPreserved(row, isSaved = true, isPinned = true, localIntentVersion = 2, isPendingSync = true)
    }
}
