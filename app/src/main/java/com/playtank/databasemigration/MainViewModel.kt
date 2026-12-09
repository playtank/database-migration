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
    val nameInput: String  = "Alice",
    val emailInput: String = "alice@example.com",
    val seeded: Boolean    = false,
    val result: DemoResult = DemoResult.Idle,
    val isLoading: Boolean = false,
    val failNextSync: Boolean = false,
    val status: String     = ""
)

private const val DB_NAME = "app_database"
private const val DEMO_USER_ID = 1

class MigrationViewModel(app: Application) : AndroidViewModel(app) {

    private val _uiState = MutableStateFlow(MigrationUiState())
    val uiState: StateFlow<MigrationUiState> = _uiState.asStateFlow()

    // Kept open after the migration so edit / sync actions can use it.
    @Volatile private var db: AppDatabaseV2? = null

    fun onNameChange(value: String) = _uiState.update { it.copy(nameInput = value) }
    fun onEmailChange(value: String) = _uiState.update { it.copy(emailInput = value) }
    fun onFailNextSyncChange(value: Boolean) = _uiState.update { it.copy(failNextSync = value) }

    // Deletes any existing DB, seeds a fresh v1 database with the typed name
    fun seedV1Database() {
        val ctx  = getApplication<Application>()
        val name = _uiState.value.nameInput.ifBlank { "Alice" }
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                closeDb()
                ctx.deleteDatabase(DB_NAME)
                val v1 = Room.databaseBuilder(ctx, AppDatabaseV1::class.java, DB_NAME).build()
                v1.userDao().insert(UserEntityV1(id = DEMO_USER_ID, name = name))
                v1.close()
            }
            _uiState.update {
                it.copy(isLoading = false, seeded = ok.isSuccess, result = DemoResult.Idle, status = "")
            }
        }
    }

    // Opens the seeded v1 DB via AppDatabaseV2; Room chains MIGRATION_1_2 then MIGRATION_2_3.
    fun triggerMigration() {
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                val dao = openDb().userDao()
                dao.getAll()
            }
            _uiState.update { state ->
                state.copy(
                    isLoading = false,
                    result = outcome.fold(
                        onSuccess = { DemoResult.Success(it) },
                        onFailure = { DemoResult.Crash(it) }
                    )
                )
            }
        }
    }

    // User-initiated edit: the only path that changes name/email locally.
    fun editUser() = withDao { dao ->
        val s = _uiState.value
        dao.applyUserEdit(DEMO_USER_ID, s.nameInput.ifBlank { "Alice" }, s.emailInput)
        "Edit saved locally (PENDING)."
    }

    // Push PENDING/FAILED rows. Rows only become SYNCED if unchanged since they were claimed.
    fun syncPending() = withDao { dao ->
        val fail = _uiState.value.failNextSync
        _uiState.update { it.copy(failNextSync = false) } // the toggle applies to one sync only
        var synced = 0
        var failed = 0
        for (user in dao.claimAndGetInFlight()) {
            try {
                fakeRemotePush(user, fail)
                if (dao.markSynced(user.id, user.editVersion, System.currentTimeMillis()) > 0) synced++
            } catch (e: CancellationException) {
                throw e // row stays IN_FLIGHT; resetInFlight() recovers it on next open
            } catch (e: Exception) {
                if (dao.markFailed(user.id, user.editVersion) > 0) failed++
            }
        }
        "Sync finished: $synced synced, $failed failed."
    }

    // Simulates a stale background refresh arriving from the server.
    fun applyStaleRemote() = withDao { dao ->
        val now = System.currentTimeMillis()
        dao.refreshMetadata(DEMO_USER_ID, now)
        val overwritten = dao.applyRemote(DEMO_USER_ID, "Stale Remote Name", "stale@remote.example", now)
        if (overwritten > 0) "Remote refresh applied (row was SYNCED)."
        else "Remote refresh skipped name/email: unsynced local edit protected."
    }

    // Clears the result so the demo can be run again
    fun reset() {
        closeDb()
        _uiState.update { MigrationUiState() }
    }

    override fun onCleared() = closeDb()

    // In-ViewModel stand-in for a network call.
    private fun fakeRemotePush(@Suppress("UNUSED_PARAMETER") user: UserEntityV2, fail: Boolean) {
        if (fail) throw IOException("Simulated sync failure")
    }

    // Opens the DB once. Any row left IN_FLIGHT by an interrupted sync goes back to PENDING.
    private suspend fun openDb(): AppDatabaseV2 {
        db?.let { return it }
        val opened = Room.databaseBuilder(getApplication<Application>(), AppDatabaseV2::class.java, DB_NAME)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
        opened.userDao().resetInFlight()
        db = opened
        return opened
    }

    private fun closeDb() {
        db?.close()
        db = null
    }

    // Runs a DAO action, then refreshes the list and status message.
    private fun withDao(action: suspend (UserDaoV2) -> String) {
        val dao = db?.userDao() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val message = runCatching { action(dao) }.getOrElse { "Error: ${it.message}" }
            val users = runCatching { dao.getAll() }.getOrNull()
            _uiState.update {
                it.copy(
                    status = message,
                    result = if (users != null) DemoResult.Success(users) else it.result
                )
            }
        }
    }
}
