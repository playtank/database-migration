package com.playtank.databasemigration

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.playtank.databasemigration.data.AppDatabaseV1
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV1
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.migration.MIGRATION_1_2
import com.playtank.databasemigration.migration.MIGRATION_2_3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

sealed interface DemoResult {
    data object Idle : DemoResult
    data class Crash(val error: Throwable) : DemoResult
    data class Success(val users: List<UserEntityV2>) : DemoResult
}

data class MigrationUiState(
    val nameInput: String     = "Alice",
    val emailInput: String    = "alice@example.com",
    val seeded: Boolean       = false,
    val result: DemoResult    = DemoResult.Idle,
    val isLoading: Boolean    = false,
    val failMidBatch: Boolean = false,
    val status: String        = "",
    // Fetch time used by the stale refresh
    val fetchStartedAt: Long  = 0L
)

private const val DB_NAME = "app_database"
private const val EDITED_USER_ID = 1
private val EXTRA_SEED_NAMES = listOf("Bob", "Carol") // ids 2 and 3

// Leaves time to tap Edit mid-sync
private const val SIMULATED_PUSH_MS = 800L

class MigrationViewModel(app: Application) : AndroidViewModel(app) {

    private val _uiState = MutableStateFlow(MigrationUiState())
    val uiState: StateFlow<MigrationUiState> = _uiState.asStateFlow()

    // Opened by the migration, then reused
    @Volatile private var db: AppDatabaseV2? = null

    fun onNameChange(value: String) = _uiState.update { it.copy(nameInput = value) }
    fun onEmailChange(value: String) = _uiState.update { it.copy(emailInput = value) }
    fun onFailMidBatchChange(value: Boolean) = _uiState.update { it.copy(failMidBatch = value) }

    // Recreates the v1 database with three rows
    fun seedV1Database() {
        val ctx  = getApplication<Application>()
        val name = _uiState.value.nameInput.ifBlank { "Alice" }
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                closeDb()
                ctx.deleteDatabase(DB_NAME)
                val v1 = Room.databaseBuilder(ctx, AppDatabaseV1::class.java, DB_NAME).build()
                v1.userDao().insert(UserEntityV1(id = EDITED_USER_ID, name = name))
                EXTRA_SEED_NAMES.forEachIndexed { i, n -> v1.userDao().insert(UserEntityV1(id = i + 2, name = n)) }
                v1.close()
            }
            _uiState.update {
                it.copy(isLoading = false, seeded = ok.isSuccess, result = DemoResult.Idle, status = "")
            }
        }
    }

    // Opens the v1 file as v3 (runs MIGRATION_1_2, then MIGRATION_2_3)
    fun triggerMigration() {
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val fetchStartedAt = System.currentTimeMillis()
            val outcome = runCatching { openDb().userDao().getAll() }
            _uiState.update { state ->
                state.copy(
                    isLoading = false,
                    fetchStartedAt = fetchStartedAt,
                    result = outcome.fold(
                        onSuccess = { DemoResult.Success(it) },
                        onFailure = { DemoResult.Crash(it) }
                    )
                )
            }
        }
    }

    // Local edit of row 1
    fun editUser() = withDao { dao ->
        val s = _uiState.value
        dao.applyUserEdit(EDITED_USER_ID, s.nameInput.ifBlank { "Alice" }, s.emailInput)
        "Row $EDITED_USER_ID edited locally (PENDING)."
    }

    // Pushes each PENDING row, then marks it SYNCED.
    // PLAN(batch): one failure stops the loop; the failed row isn't recorded.
    // PLAN(retry): no idempotency key, so an interrupted row can be applied twice.
    // PLAN(concurrency): two Sync taps push the same rows twice.
    fun syncPending() = withDao { dao ->
        val failMidBatch = _uiState.value.failMidBatch
        _uiState.update { it.copy(failMidBatch = false) } // one sync only

        val batch = dao.getPending()
        if (batch.isEmpty()) return@withDao "Nothing to sync."
        var synced = 0
        try {
            for ((index, user) in batch.withIndex()) {
                publish(dao, "Syncing row ${user.id} (${index + 1} of ${batch.size})…")
                fakeRemotePush(user, fail = failMidBatch && index == 1)
                dao.markSynced(user.id, System.currentTimeMillis())
                synced++
            }
            "Sync finished: $synced of ${batch.size} synced."
        } catch (e: IOException) {
            "Sync stopped: $synced of ${batch.size} synced, then \"${e.message}\". Remaining rows untouched."
        }
    }

    // Refresh from a fetch that started before any sync
    fun applyStaleRemote() = deliverRemote(
        fetchedAt = _uiState.value.fetchStartedAt,
        name = "Stale Remote Name",
        email = "stale@remote.example"
    )

    // Refresh from a fetch that started now
    fun applyFreshRemote() = deliverRemote(
        fetchedAt = System.currentTimeMillis(),
        name = "Fresh Remote Name",
        email = "fresh@remote.example"
    )

    // Replaces row 1 with the server's copy; fetchedAt isn't checked
    private fun deliverRemote(fetchedAt: Long, name: String, email: String) = withDao { dao ->
        val before = dao.getById(EDITED_USER_ID)
        dao.upsertFromRemote(
            UserEntityV2(
                id = EDITED_USER_ID,
                name = name,
                email = email,
                syncState = "SYNCED",
                lastSyncedAt = fetchedAt
            )
        )
        if (before?.syncState == "PENDING")
            "Remote refresh applied over an unsynced local edit (it is now lost)."
        else
            "Remote refresh applied (whole-row overwrite)."
    }

    // Stops running work and clears everything
    fun reset() {
        viewModelScope.coroutineContext.cancelChildren()
        closeDb()
        _uiState.update { MigrationUiState() }
    }

    override fun onCleared() = closeDb()

    // Fake network call
    private suspend fun fakeRemotePush(user: UserEntityV2, fail: Boolean) {
        delay(SIMULATED_PUSH_MS)
        if (fail) throw IOException("Simulated network failure on row ${user.id}")
    }

    private fun openDb(): AppDatabaseV2 {
        db?.let { return it }
        return Room.databaseBuilder(getApplication<Application>(), AppDatabaseV2::class.java, DB_NAME)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
            .also { db = it }
    }

    private fun closeDb() {
        db?.close()
        db = null
    }

    // Shows progress mid-action
    private suspend fun publish(dao: UserDaoV2, message: String) {
        val users = dao.getAll()
        _uiState.update { it.copy(status = message, result = DemoResult.Success(users)) }
    }

    // Runs a DB action, then shows its result
    private fun withDao(action: suspend (UserDaoV2) -> String) {
        val dao = db?.userDao() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                action(dao)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            val users = try {
                dao.getAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            _uiState.update {
                it.copy(status = message, result = if (users != null) DemoResult.Success(users) else it.result)
            }
        }
    }
}
