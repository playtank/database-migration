package com.playtank.databasemigration.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.playtank.databasemigration.sync.remote.RemoteUser
import kotlinx.coroutines.flow.Flow

data class RemoteApplySummary(
    val inserted: Int,
    val updated: Int,
    // Existing PENDING rows left untouched (unsynced local edits win).
    val preservedPending: Int,
    // SYNCED rows whose fetch started before their last sync.
    val skippedStale: Int,
)

@Dao
interface UserDaoV2 {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(user: UserEntityV2)

    @Query("SELECT * FROM users ORDER BY id")
    suspend fun getAll(): List<UserEntityV2>

    @Query("SELECT * FROM users ORDER BY id")
    fun observeAll(): Flow<List<UserEntityV2>>

    @Query("SELECT * FROM users WHERE id = :id")
    suspend fun getById(id: Int): UserEntityV2?

    // ── Local edits ────────────────────────────────────────────────────────

    // The only path for user edits: new mutation key, version bump, PENDING.
    @Query(
        "UPDATE users SET name = :name, email = :email, syncState = 'PENDING', " +
            "localVersion = localVersion + 1, clientMutationId = :clientMutationId WHERE id = :id"
    )
    suspend fun applyUserEdit(id: Int, name: String, email: String, clientMutationId: String): Int

    // ── Batch upload ───────────────────────────────────────────────────────

    @Query("SELECT * FROM users WHERE syncState = 'PENDING' ORDER BY id")
    suspend fun getPendingMutations(): List<UserEntityV2>

    // Safety net for PENDING rows that have no key yet; never replaces an existing key.
    @Query("UPDATE users SET clientMutationId = :clientMutationId WHERE id = :id AND clientMutationId IS NULL")
    suspend fun assignMutationIdIfMissing(id: Int, clientMutationId: String): Int

    // Called only after a server ACK. Returns 0 if the user edited the row while the
    // upload was in flight, so the newer edit stays PENDING.
    @Query(
        "UPDATE users SET syncState = 'SYNCED', lastSyncedAt = :syncedAt " +
            "WHERE id = :id AND syncState = 'PENDING' AND localVersion = :expectedVersion"
    )
    suspend fun markAsSyncedIfVersionMatches(id: Int, expectedVersion: Int, syncedAt: Long): Int

    // ── Remote refresh ─────────────────────────────────────────────────────

    // Returns -1 if the id already exists; the existing row is left untouched.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(user: UserEntityV2): Long

    // Updates only SYNCED rows, so PENDING edits are never overwritten. Also rejects a
    // fetch that started before the row's last sync (stale snapshot). Assumes one device
    // clock; multi-device sync should compare a server-assigned version instead.
    @Query(
        "UPDATE users SET name = :name, email = :email, lastSyncedAt = :fetchedAt, clientMutationId = NULL " +
            "WHERE id = :id AND syncState = 'SYNCED' AND lastSyncedAt <= :fetchedAt"
    )
    suspend fun updateIfSynced(id: Int, name: String, email: String, fetchedAt: Long): Int

    // fetchedAt is when the fetch started. New rows are inserted SYNCED; existing rows
    // go through updateIfSynced.
    @Transaction
    suspend fun upsertFromRemote(remoteUsers: List<RemoteUser>, fetchedAt: Long): RemoteApplySummary {
        var inserted = 0
        var updated = 0
        var preservedPending = 0
        var skippedStale = 0
        for (remote in remoteUsers) {
            val rowId = insertIfAbsent(
                UserEntityV2(
                    id = remote.id,
                    name = remote.name,
                    email = remote.email,
                    syncState = SyncState.SYNCED,
                    lastSyncedAt = fetchedAt,
                )
            )
            when {
                rowId != -1L -> inserted++
                updateIfSynced(remote.id, remote.name, remote.email, fetchedAt) > 0 -> updated++
                getById(remote.id)?.syncState == SyncState.PENDING -> preservedPending++
                else -> skippedStale++
            }
        }
        return RemoteApplySummary(inserted, updated, preservedPending, skippedStale)
    }
}
