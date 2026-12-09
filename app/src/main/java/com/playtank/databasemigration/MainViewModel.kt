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
    val status: String     = "",
    // Start time of the initial pull (set when the migration/open finishes). Used as the
    // fetchedAt of the "stale" remote refresh, which therefore predates any later local sync.
    val fetchStartedAt: Long = 0L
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
            val fetchStartedAt = System.currentTimeMillis()
            val outcome = runCatching {
                val dao = openDb().userDao()
                dao.getAll()
            }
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

    // User-initiated edit: the only path that changes name/email locally.
    fun editUser() = withDao { dao ->
        val s = _uiState.value
        dao.applyUserEdit(DEMO_USER_ID, s.nameInput.ifBlank { "Alice" }, s.emailInput)
        "Edit saved locally (PENDING)."
    }

    // Push PENDING/FAILED rows. Rows only become SYNCED if unchanged since they were claimed.
    //
    // Cancellation: CancellationException is rethrown. Rows already marked SYNCED stay SYNCED
    // (nothing is rolled back); rows not finished stay IN_FLIGHT and become PENDING again via
    // resetInFlight() the next time the database is opened.
    //
    // Assumption: the server deduplicates on (id, editVersion), so re-pushing a row whose
    // push succeeded but whose markSynced never ran is a harmless no-op.
    fun syncPending() = withDao { dao ->
        val fail = _uiState.value.failNextSync
        _uiState.update { it.copy(failNextSync = false) } // the toggle applies to one sync only
        var synced = 0
        var failed = 0
        for (user in dao.claimAndGetInFlight()) {
            val pushed = try {
                fakeRemotePush(user, fail)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            // Local bookkeeping runs outside the push try/catch: a database error here must not
            // mark an already-pushed row FAILED. The row stays IN_FLIGHT and is recovered later.
            if (pushed) {
                if (dao.markSynced(user.id, user.editVersion, System.currentTimeMillis()) > 0) synced++
            } else {
                if (dao.markFailed(user.id, user.editVersion) > 0) failed++
            }
        }
        "Sync finished: $synced synced, $failed failed."
    }

    // Remote refresh whose fetch started at the initial pull, i.e. before any later local sync.
    fun applyStaleRemote() = deliverRemote(
        fetchedAt = _uiState.value.fetchStartedAt,
        name = "Stale Remote Name",
        email = "stale@remote.example"
    )

    // Remote refresh whose fetch started just now.
    fun applyFreshRemote() = deliverRemote(
        fetchedAt = System.currentTimeMillis(),
        name = "Fresh Remote Name",
        email = "fresh@remote.example"
    )

    // Policy: dirty-local-wins with stale-fetch rejection (not last-write-wins).
    // fetchedAt vs lastSyncedAt assumes one device clock; multi-device sync would use a
    // server-assigned monotonic remoteVersion.
    private fun deliverRemote(fetchedAt: Long, name: String, email: String) = withDao { dao ->
        val applied = dao.applyRemote(DEMO_USER_ID, name, email, fetchedAt)
        dao.refreshMetadata(DEMO_USER_ID, fetchedAt) // metadata refresh is always allowed
        if (applied > 0) {
            "Remote refresh applied: row was SYNCED and the fetch started after the last sync."
        } else {
            when (val row = dao.getById(DEMO_USER_ID)) {
                null -> "Remote refresh ignored: no local row."
                else -> if (row.syncState != "SYNCED")
                    "Remote refresh rejected: unsynced local edit (${row.syncState}) is protected."
                else
                    "Remote refresh rejected: stale fetch, it started before the last sync (lastSyncedAt)."
            }
        }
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
                it.copy(
                    status = message,
                    result = if (users != null) DemoResult.Success(users) else it.result
                )
            }
        }
    }
}
