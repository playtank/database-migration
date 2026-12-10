package com.playtank.databasemigration.sync.data

import androidx.room.ColumnInfo

// User-explicit intent. Only local user actions may change these columns;
// remote snapshots and background refreshes must never overwrite them silently.
data class UserIntent(
    @ColumnInfo(name = "is_saved") val isSaved: Boolean = false,
    @ColumnInfo(name = "is_pinned") val isPinned: Boolean = false,

    // Bumped on every local edit. A push ack clears isPendingSync only if this
    // still equals the version captured in the batch (see SyncItemDao.markSynced).
    @ColumnInfo(name = "local_intent_version") val localIntentVersion: Long = 0,
    @ColumnInfo(name = "is_pending_sync") val isPendingSync: Boolean = false,

    // Set by ConflictFlaggingResolver when the server reports a newer, different intent.
    // The local intent is kept; the remote values are stored here for review.
    @ColumnInfo(name = "needs_review") val needsReview: Boolean = false,
    @ColumnInfo(name = "conflict_remote_is_saved") val conflictRemoteIsSaved: Boolean? = null,
    @ColumnInfo(name = "conflict_remote_is_pinned") val conflictRemoteIsPinned: Boolean? = null,
    @ColumnInfo(name = "conflict_remote_intent_version") val conflictRemoteIntentVersion: Long? = null,
)
