package com.playtank.databasemigration.sync.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {

    @Query("SELECT * FROM sync_items ORDER BY sort_order, id")
    fun observeAll(): Flow<List<SyncItemEntity>>

    @Query("SELECT * FROM sync_items WHERE id = :id")
    suspend fun getById(id: String): SyncItemEntity?

    @Query("SELECT * FROM sync_items WHERE is_pending_sync = 1 ORDER BY id")
    suspend fun getPending(): List<SyncItemEntity>

    @Query("SELECT COUNT(*) FROM sync_items WHERE is_pending_sync = 1")
    suspend fun countPending(): Int

    // Whole-row write. Used for brand-new rows, and by NaiveLastWriteWinsResolver.
    @Upsert
    suspend fun upsert(item: SyncItemEntity)

    // ── Server columns only ─────────────────────────────────────────────────

    // Intent columns are not in this statement, so a refresh cannot clobber them.
    // Snapshots that are not newer than the stored remote_version are ignored.
    @Query(
        """
        UPDATE sync_items
        SET title = :title, price_cents = :priceCents, availability = :availability,
            sort_order = :sortOrder, remote_version = :remoteVersion
        WHERE id = :id AND remote_version < :remoteVersion
        """
    )
    suspend fun updateServerMetadata(
        id: String,
        title: String,
        priceCents: Long,
        availability: Availability,
        sortOrder: Int,
        remoteVersion: Long,
    ): Int

    // Marks a row for review without touching the user's own intent values.
    @Query(
        """
        UPDATE sync_items
        SET needs_review = 1,
            conflict_remote_is_saved = :remoteIsSaved,
            conflict_remote_is_pinned = :remoteIsPinned,
            conflict_remote_intent_version = :remoteIntentVersion
        WHERE id = :id
        """
    )
    suspend fun flagConflict(id: String, remoteIsSaved: Boolean, remoteIsPinned: Boolean, remoteIntentVersion: Long): Int

    // ── Intent columns only (local user actions) ────────────────────────────

    // The version bump happens in SQL, so two quick edits can't both read the same old version.
    @Query(
        """
        UPDATE sync_items
        SET is_saved = :saved, local_intent_version = local_intent_version + 1, is_pending_sync = 1
        WHERE id = :id
        """
    )
    suspend fun setSaved(id: String, saved: Boolean): Int

    @Query(
        """
        UPDATE sync_items
        SET is_pinned = :pinned, local_intent_version = local_intent_version + 1, is_pending_sync = 1
        WHERE id = :id
        """
    )
    suspend fun setPinned(id: String, pinned: Boolean): Int

    // Clears pending only if the user hasn't edited the row since the batch snapshot.
    // Returns 0 when a newer local edit exists; that row stays pending for the next push.
    @Query(
        """
        UPDATE sync_items SET is_pending_sync = 0
        WHERE id = :id AND local_intent_version = :batchItemVersion
        """
    )
    suspend fun markSynced(id: String, batchItemVersion: Long): Int
}

suspend fun SyncItemDao.updateServerMetadata(id: String, server: ServerMetadata): Int =
    updateServerMetadata(
        id = id,
        title = server.title,
        priceCents = server.priceCents,
        availability = server.availability,
        sortOrder = server.sortOrder,
        remoteVersion = server.remoteVersion,
    )
