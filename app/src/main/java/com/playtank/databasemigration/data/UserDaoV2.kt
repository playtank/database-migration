package com.playtank.databasemigration.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface UserDaoV2 {

    // ABORT (not REPLACE): a whole-row replace would silently discard user edits.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(user: UserEntityV2)

    // Returns the new rowId, or -1 if the id already exists (existing row is left untouched).
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(user: UserEntityV2): Long

    @Query("SELECT * FROM users")
    suspend fun getAll(): List<UserEntityV2>

    @Query("SELECT * FROM users WHERE id = :id")
    suspend fun getById(id: Int): UserEntityV2?

    // ── User intent ────────────────────────────────────────────────────────

    // The only path that changes name/email for a local edit.
    @Query(
        "UPDATE users SET name = :name, email = :email, " +
            "syncState = 'PENDING', editVersion = editVersion + 1 WHERE id = :id"
    )
    suspend fun applyUserEdit(id: Int, name: String, email: String): Int

    // ── Background / remote writes ────────────────────────────────────────

    // Policy: dirty-local-wins with stale-fetch rejection (this is NOT last-write-wins).
    //  - PENDING / IN_FLIGHT / FAILED rows are never overwritten (unsynced local intent).
    //  - A SYNCED row is overwritten only if the fetch STARTED at or after the last local
    //    sync (lastSyncedAt <= fetchedAt), so a response that was already stale when a
    //    newer local edit synced is rejected.
    // fetchedAt is the time the fetch was started, not the time the response arrived.
    // Assumption: fetchedAt and lastSyncedAt come from the same device clock. Multi-device
    // production sync should compare a server-assigned monotonic `remoteVersion` instead.
    @Query(
        "UPDATE users SET name = :name, email = :email, lastSyncedAt = :fetchedAt " +
            "WHERE id = :id AND syncState = 'SYNCED' AND lastSyncedAt <= :fetchedAt"
    )
    suspend fun applyRemote(id: Int, name: String, email: String, fetchedAt: Long): Int

    // Non-authoritative metadata may always refresh, but never move backwards:
    // a stale fetch must not lower lastSyncedAt and weaken the guard above.
    @Query("UPDATE users SET lastSyncedAt = MAX(lastSyncedAt, :ts) WHERE id = :id")
    suspend fun refreshMetadata(id: Int, ts: Long): Int

    // ── Sync / retry ──────────────────────────────────────────────────────

    @Query("UPDATE users SET syncState = 'IN_FLIGHT' WHERE syncState IN ('PENDING', 'FAILED')")
    suspend fun claimForSync(): Int

    @Query("SELECT * FROM users WHERE syncState = 'IN_FLIGHT'")
    suspend fun getInFlight(): List<UserEntityV2>

    // Claim and read atomically. Returned rows carry the editVersion that is being pushed.
    @Transaction
    suspend fun claimAndGetInFlight(): List<UserEntityV2> {
        claimForSync()
        return getInFlight()
    }

    // Assumption: the server deduplicates pushes on (id, editVersion). If the process dies
    // after a push succeeds but before markSynced, the row is reset to PENDING and the same
    // (id, editVersion) is pushed again; the server must treat that as a no-op.
    //
    // Compare-and-set: no-op if the user edited the row (state back to PENDING / new editVersion).
    @Query(
        "UPDATE users SET syncState = 'SYNCED', lastSyncedAt = :ts " +
            "WHERE id = :id AND syncState = 'IN_FLIGHT' AND editVersion = :sentVersion"
    )
    suspend fun markSynced(id: Int, sentVersion: Int, ts: Long): Int

    // Same guard as markSynced. Never deletes the row and never marks it SYNCED.
    @Query(
        "UPDATE users SET syncState = 'FAILED' " +
            "WHERE id = :id AND syncState = 'IN_FLIGHT' AND editVersion = :sentVersion"
    )
    suspend fun markFailed(id: Int, sentVersion: Int): Int

    // Recovery for pushes interrupted by process death.
    @Query("UPDATE users SET syncState = 'PENDING' WHERE syncState = 'IN_FLIGHT'")
    suspend fun resetInFlight(): Int
}
