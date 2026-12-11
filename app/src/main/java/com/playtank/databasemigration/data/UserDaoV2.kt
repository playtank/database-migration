package com.playtank.databasemigration.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

// Baseline: no sync guards yet. PLAN(...) marks where fixes go.
@Dao
interface UserDaoV2 {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(user: UserEntityV2)

    @Query("SELECT * FROM users ORDER BY id")
    suspend fun getAll(): List<UserEntityV2>

    @Query("SELECT * FROM users WHERE id = :id")
    suspend fun getById(id: Int): UserEntityV2?

    // Local edit: marks the row PENDING and bumps editVersion.
    @Query(
        "UPDATE users SET name = :name, email = :email, " +
            "syncState = 'PENDING', editVersion = editVersion + 1 WHERE id = :id"
    )
    suspend fun applyUserEdit(id: Int, name: String, email: String): Int

    @Query("SELECT * FROM users WHERE syncState = 'PENDING' ORDER BY id")
    suspend fun getPending(): List<UserEntityV2>

    // PLAN(conflict): no editVersion check, so an edit made mid-push is marked SYNCED unsent.
    @Query("UPDATE users SET syncState = 'SYNCED', lastSyncedAt = :ts WHERE id = :id")
    suspend fun markSynced(id: Int, ts: Long): Int

    // Only SYNCED rows take the server's copy; a locally edited (PENDING) row is left alone.
    // PLAN(conflict): stale fetches on SYNCED rows are still accepted.
    @Query(
        "UPDATE users SET name = :name, email = :email, lastSyncedAt = :fetchedAt " +
            "WHERE id = :id AND syncState = 'SYNCED'"
    )
    suspend fun applyRemote(id: Int, name: String, email: String, fetchedAt: Long): Int
}
