package com.playtank.databasemigration.sync

import com.playtank.databasemigration.sync.data.SyncItemDao
import com.playtank.databasemigration.sync.data.SyncItemEntity
import kotlinx.coroutines.flow.Flow

// Entry point for UI-driven intent changes. Each edit bumps the row's localIntentVersion,
// marks it pending, then asks for a sync (e.g. SyncScheduler.requestSync).
class SyncRepository(
    private val dao: SyncItemDao,
    private val onLocalChange: () -> Unit = {},
) {
    val items: Flow<List<SyncItemEntity>> = dao.observeAll()

    suspend fun setSaved(id: String, saved: Boolean) {
        if (dao.setSaved(id, saved) > 0) onLocalChange()
    }

    suspend fun setPinned(id: String, pinned: Boolean) {
        if (dao.setPinned(id, pinned) > 0) onLocalChange()
    }
}
