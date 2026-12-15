package com.playtank.databasemigration

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.playtank.databasemigration.data.AppDatabaseV1
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV1
import com.playtank.databasemigration.data.UserEntityV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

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
    val status: String     = "",
)

private const val EDITED_USER_ID = 1
private val EXTRA_SEED_NAMES = listOf("Bob", "Carol") // ids 2 and 3

class MigrationViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as DatabaseMigrationApp).syncContainer
    private val api = container.remoteApi

    private val _uiState = MutableStateFlow(MigrationUiState())
    val uiState: StateFlow<MigrationUiState> = _uiState.asStateFlow()

    // Streams rows from Room
    private var usersJob: Job? = null

    fun onNameChange(value: String) = _uiState.update { it.copy(nameInput = value) }
    fun onEmailChange(value: String) = _uiState.update { it.copy(emailInput = value) }

    // Recreates the v1 database with three rows and resets the fake server
    fun seedV1Database() {
        val ctx  = getApplication<Application>()
        val name = _uiState.value.nameInput.ifBlank { "Alice" }
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                closeDb()
                ctx.deleteDatabase(AppDatabaseV2.NAME)
                api.reset()
                val v1 = Room.databaseBuilder(ctx, AppDatabaseV1::class.java, AppDatabaseV2.NAME).build()
                v1.userDao().insert(UserEntityV1(id = EDITED_USER_ID, name = name))
                EXTRA_SEED_NAMES.forEachIndexed { i, n -> v1.userDao().insert(UserEntityV1(id = i + 2, name = n)) }
                v1.close()
            }
            _uiState.update {
                it.copy(isLoading = false, seeded = ok.isSuccess, result = DemoResult.Idle, status = "")
            }
        }
    }

    // Opens the v1 file as v4 (runs MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
    fun triggerMigration() {
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching { container.database().userDao().getAll() }
            outcome.onFailure { container.closeDatabase() }
            _uiState.update { state ->
                state.copy(
                    isLoading = false,
                    result = outcome.fold(
                        onSuccess = { DemoResult.Success(it) },
                        onFailure = { DemoResult.Crash(it) }
                    )
                )
            }
            if (outcome.isSuccess) observeUsers()
        }
    }

    // Local edit of row 1: new clientMutationId, localVersion + 1, PENDING.
    fun editUser() = withDao { dao ->
        val s = _uiState.value
        val mutationId = UUID.randomUUID().toString()
        dao.applyUserEdit(EDITED_USER_ID, s.nameInput.ifBlank { "Alice" }, s.emailInput, mutationId)
        val row = dao.getById(EDITED_USER_ID)
        "Row $EDITED_USER_ID edited locally: PENDING, localVersion ${row?.localVersion}, mutation ${mutationId.take(8)}."
    }

    // Pulls the server list and writes each user through dao.upsertFromRemote.
    fun refreshRemote() = withDao { dao ->
        val fetchedAt = System.currentTimeMillis() // when the fetch started
        val remoteUsers = try {
            api.fetchUsers()
        } catch (e: IOException) {
            return@withDao "Refresh Remote failed: ${e.message}."
        }
        remoteUsers.forEach { remote ->
            dao.upsertFromRemote(
                UserEntityV2(
                    id = remote.id,
                    name = remote.name,
                    email = remote.email,
                    syncState = SyncState.SYNCED,
                    lastSyncedAt = fetchedAt,
                )
            )
        }
        "Refresh Remote: applied ${remoteUsers.size} server row(s)."
    }

    fun addRemoteUser() {
        val user = api.addNewRemoteUser()
        _uiState.update {
            it.copy(status = "Server now has user ${user.id} (\"${user.name}\"). Tap Refresh Remote to pull it.")
        }
    }

    // Closes the DB, resets the server, and clears the screen
    fun reset() {
        viewModelScope.launch(Dispatchers.IO) {
            closeDb()
            api.reset()
            _uiState.update { MigrationUiState() }
        }
    }

    private fun observeUsers() {
        usersJob?.cancel()
        usersJob = viewModelScope.launch {
            container.database().userDao().observeAll()
                .catch { /* DB closed by Reset */ }
                .collect { users -> _uiState.update { it.copy(result = DemoResult.Success(users)) } }
        }
    }

    private fun closeDb() {
        usersJob?.cancel()
        usersJob = null
        container.closeDatabase()
    }

    // Runs a DB action and shows its message; the row list updates through observeUsers()
    private fun withDao(action: suspend (UserDaoV2) -> String) {
        if (_uiState.value.result !is DemoResult.Success) return
        val dao = container.database().userDao()
        viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                action(dao)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            _uiState.update { it.copy(status = message) }
        }
    }
}

