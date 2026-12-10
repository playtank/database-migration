package com.playtank.databasemigration.sync.support

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.playtank.databasemigration.sync.data.Availability
import com.playtank.databasemigration.sync.data.SyncDatabase
import com.playtank.databasemigration.sync.data.SyncItemEntity
import com.playtank.databasemigration.sync.remote.RemoteItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull

fun inMemorySyncDb(): SyncDatabase =
    Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SyncDatabase::class.java).build()

fun remoteItem(
    id: String,
    priceCents: Long = 1_000,
    availability: Availability = Availability.IN_STOCK,
    remoteVersion: Long = 1,
) = RemoteItem(
    id = id,
    title = "Item $id",
    priceCents = priceCents,
    availability = availability,
    sortOrder = id.hashCode(),
    remoteVersion = remoteVersion,
)

// Shared check used by the resolvers that must keep the user's intent.
fun assertIntentPreserved(
    row: SyncItemEntity?,
    isSaved: Boolean,
    isPinned: Boolean,
    localIntentVersion: Long,
    isPendingSync: Boolean,
) {
    assertNotNull("row should exist", row)
    val intent = row!!.intent
    assertEquals("isSaved", isSaved, intent.isSaved)
    assertEquals("isPinned", isPinned, intent.isPinned)
    assertEquals("localIntentVersion", localIntentVersion, intent.localIntentVersion)
    assertEquals("isPendingSync", isPendingSync, intent.isPendingSync)
}
