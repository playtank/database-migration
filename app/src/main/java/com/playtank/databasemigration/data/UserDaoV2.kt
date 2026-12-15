package com.playtank.databasemigration.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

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

    // Called after a server ACK. Returns 0 if the row was edited after it was sent.
    @Query(
        "UPDATE users SET syncState = 'SYNCED', lastSyncedAt = :syncedAt " +
            "WHERE id = :id AND syncState = 'PENDING' AND localVersion = :expectedVersion"
    )
    suspend fun markAsSynced(id: Int, expectedVersion: Int, syncedAt: Long): Int

    // ── Remote refresh ─────────────────────────────────────────────────────

    // Returns -1 if the id already exists.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(user: UserEntityV2): Long

    // Only a SYNCED row takes the server's copy, and only if this fetch isn't older than its last sync.
    @Query(
        "UPDATE users SET name = :name, email = :email, lastSyncedAt = :fetchedAt " +
            "WHERE id = :id AND syncState = 'SYNCED' AND lastSyncedAt <= :fetchedAt"
    )
    suspend fun updateIfSynced(id: Int, name: String, email: String, fetchedAt: Long): Int

    // New rows are inserted; existing rows go through updateIfSynced.
    // user.lastSyncedAt is the time the fetch started.
    @Transaction
    suspend fun upsertFromRemote(user: UserEntityV2) {
        if (insertIfAbsent(user) == -1L) {
            updateIfSynced(user.id, user.name, user.email, user.lastSyncedAt)
        }
    }
}
