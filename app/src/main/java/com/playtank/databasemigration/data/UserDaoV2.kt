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

    // Only overwrites authoritative fields when there is no unsynced local edit.
    @Query(
        "UPDATE users SET name = :name, email = :email, lastSyncedAt = :ts " +
            "WHERE id = :id AND syncState = 'SYNCED'"
    )
    suspend fun applyRemote(id: Int, name: String, email: String, ts: Long): Int

    // Non-authoritative metadata may always refresh.
    @Query("UPDATE users SET lastSyncedAt = :ts WHERE id = :id")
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
