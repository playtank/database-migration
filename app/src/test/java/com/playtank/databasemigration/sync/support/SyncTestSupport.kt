package com.playtank.databasemigration.sync.support

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.remote.BatchUploadResponse
import com.playtank.databasemigration.sync.remote.MutationUpload
import com.playtank.databasemigration.sync.remote.UserRemoteApi
import com.playtank.databasemigration.sync.work.SyncUploadWorker
import com.playtank.databasemigration.sync.work.SyncWorkerFactory
import kotlinx.coroutines.CompletableDeferred

val testContext: Context get() = ApplicationProvider.getApplicationContext()

fun inMemoryDb(): AppDatabaseV2 =
    Room.inMemoryDatabaseBuilder(testContext, AppDatabaseV2::class.java).build()

// Like rows after MIGRATION_3_4: PENDING, localVersion 0, with a mutation key.
suspend fun UserDaoV2.seedPending(vararg ids: Int) = ids.forEach {
    insert(UserEntityV2(id = it, name = "User $it", email = "u$it@example.com", clientMutationId = "seed-$it"))
}

suspend fun UserDaoV2.seedSynced(id: Int, lastSyncedAt: Long) = insert(
    UserEntityV2(
        id = id,
        name = "User $id",
        email = "u$id@example.com",
        syncState = SyncState.SYNCED,
        lastSyncedAt = lastSyncedAt,
    )
)

suspend fun UserDaoV2.state(id: Int): String = getById(id)!!.syncState

// Builds the real worker with injected dependencies, as WorkManager would on attempt `attempt`.
fun uploadWorker(
    db: AppDatabaseV2,
    api: UserRemoteApi,
    attempt: Int = 0,
    clock: () -> Long = { 5_000L },
): SyncUploadWorker =
    TestListenableWorkerBuilder<SyncUploadWorker>(testContext)
        .setWorkerFactory(SyncWorkerFactory(database = { db }, api = { api }, clock = clock))
        .setRunAttemptCount(attempt)
        .build()

// Holds the first upload after the server has applied it, so a test can edit locally
// while the reply is still in flight.
class HeldUploadApi(private val delegate: UserRemoteApi) : UserRemoteApi {
    val serverApplied = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    fun release() = released.complete(Unit)

    override suspend fun fetchUsers() = delegate.fetchUsers()

    override suspend fun uploadBatch(items: List<MutationUpload>): BatchUploadResponse {
        val response = delegate.uploadBatch(items)
        if (serverApplied.complete(Unit)) released.await()
        return response
    }
}
