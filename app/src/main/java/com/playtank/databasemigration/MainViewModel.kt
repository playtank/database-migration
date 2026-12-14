package com.playtank.databasemigration

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.playtank.databasemigration.data.AppDatabaseV1
import com.playtank.databasemigration.data.AppDatabaseV2
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserDaoV2
import com.playtank.databasemigration.data.UserEntityV1
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.remote.ChaosMode
import com.playtank.databasemigration.sync.work.SyncScheduler
import com.playtank.databasemigration.sync.work.SyncUploadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

sealed interface DemoResult {
    data object Idle : DemoResult
    data class Crash(val error: Throwable) : DemoResult
    data class Success(val users: List<UserEntityV2>) : DemoResult
}

// Live WorkInfo of the batch_sync_upload chain.
data class SyncWorkStatus(val state: WorkInfo.State, val runAttemptCount: Int, val detail: String?)

data class MigrationUiState(
    val nameInput: String       = "Alice",
    val emailInput: String      = "alice@example.com",
    val seeded: Boolean         = false,
    val result: DemoResult      = DemoResult.Idle,
    val isLoading: Boolean      = false,
    val chaosMode: ChaosMode    = ChaosMode.NORMAL,
    val status: String          = "",
    val work: SyncWorkStatus?   = null,
    // Latest worker attempt summary
    val lastAttempt: String     = "",
)

private const val EDITED_USER_ID = 1
private val EXTRA_SEED_NAMES = listOf("Bob", "Carol") // ids 2 and 3

class MigrationViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as DatabaseMigrationApp).syncContainer
    private val api = container.remoteApi
    private val workManager = WorkManager.getInstance(app)

    private val _uiState = MutableStateFlow(MigrationUiState(chaosMode = api.mode))
    val uiState: StateFlow<MigrationUiState> = _uiState.asStateFlow()

    // Streams rows from Room, including writes made by SyncUploadWorker
    private var usersJob: Job? = null

    init {
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(SyncScheduler.UNIQUE_WORK_NAME).collect { infos ->
                _uiState.update { it.copy(work = infos.toStatus()) }
            }
        }
        viewModelScope.launch {
            container.lastReport.collect { report -> _uiState.update { it.copy(lastAttempt = report) } }
        }
    }

    fun onNameChange(value: String) = _uiState.update { it.copy(nameInput = value) }
    fun onEmailChange(value: String) = _uiState.update { it.copy(emailInput = value) }

    fun onChaosModeChange(mode: ChaosMode) {
        api.mode = mode
        _uiState.update { it.copy(chaosMode = mode) }
    }

    // Recreates the v1 database with three rows and resets the fake server
    fun seedV1Database() {
        val ctx  = getApplication<Application>()
        val name = _uiState.value.nameInput.ifBlank { "Alice" }
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                stopSyncWork()
                closeDb()
                ctx.deleteDatabase(AppDatabaseV2.NAME)
                resetServer()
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
    // Works during an upload too.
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

    fun triggerBatchSync() {
        if (_uiState.value.result !is DemoResult.Success) return
        SyncScheduler.enqueueBatchUpload(getApplication())
        _uiState.update { it.copy(status = "Batch sync enqueued (unique work \"${SyncScheduler.UNIQUE_WORK_NAME}\").") }
    }

    fun addRemoteUser() {
        val user = api.addNewRemoteUser()
        _uiState.update {
            it.copy(status = "Server now has user ${user.id} (\"${user.name}\"). Tap Refresh Remote to pull it.")
        }
    }

    // Cancels sync work, closes the DB, resets the server, and clears the screen
    fun reset() {
        viewModelScope.launch(Dispatchers.IO) {
            stopSyncWork()
            closeDb()
            resetServer()
            _uiState.update { MigrationUiState(chaosMode = api.mode, work = it.work) }
        }
    }

    // Cancels the upload chain and waits until no worker is running, so the DB can close.
    // Rows the worker already marked SYNCED stay SYNCED; the rest stay PENDING.
    private suspend fun stopSyncWork() {
        SyncScheduler.cancel(getApplication()).await()
        withTimeoutOrNull(5_000) {
            workManager.getWorkInfosForUniqueWorkFlow(SyncScheduler.UNIQUE_WORK_NAME)
                .first { infos -> infos.none { it.state == WorkInfo.State.RUNNING } }
        }
        workManager.pruneWork().await()
    }

    private fun resetServer() {
        api.reset()
        container.report("")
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

// The unfinished request if there is one (e.g. RUNNING, or ENQUEUED for backoff),
// otherwise the latest finished one.
private fun List<WorkInfo>.toStatus(): SyncWorkStatus? {
    val info = firstOrNull { !it.state.isFinished } ?: lastOrNull() ?: return null
    val detail = when {
        info.state == WorkInfo.State.RUNNING -> info.progress.getString(SyncUploadWorker.KEY_MESSAGE)
        info.state == WorkInfo.State.ENQUEUED && info.runAttemptCount > 0 -> {
            val seconds = (info.nextScheduleTimeMillis - System.currentTimeMillis()) / 1_000
            if (info.nextScheduleTimeMillis != Long.MAX_VALUE && seconds > 0)
                "Waiting for exponential backoff: next attempt in ~${seconds}s"
            else "Waiting for exponential backoff"
        }
        info.state.isFinished -> info.outputData.getString(SyncUploadWorker.KEY_MESSAGE)
        else -> null
    }
    return SyncWorkStatus(info.state, info.runAttemptCount, detail)
}
