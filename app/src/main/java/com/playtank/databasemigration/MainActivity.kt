package com.playtank.databasemigration

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import com.playtank.databasemigration.data.SyncState
import com.playtank.databasemigration.data.UserEntityV2
import com.playtank.databasemigration.sync.remote.ChaosMode
import com.playtank.databasemigration.sync.work.SyncScheduler
import com.playtank.databasemigration.sync.work.SyncUploadWorker
import com.playtank.databasemigration.ui.theme.DatabaseMigrationTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DatabaseMigrationTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MigrationDemoScreen(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

@Composable
fun MigrationDemoScreen(
    modifier: Modifier = Modifier,
    vm: MigrationViewModel = viewModel()
) {
    val state by vm.uiState.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top
    ) {
        Text(
            text = "Room Migration Demo",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "v1 → v4 · WorkManager batch sync",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary
        )

        Spacer(Modifier.height(24.dp))

        // Name + Insert
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = state.nameInput,
                onValueChange = vm::onNameChange,
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = vm::seedV1Database,
                enabled = !state.isLoading && !state.seeded,
                modifier = Modifier.align(Alignment.CenterVertically)
            ) {
                Text("Insert")
            }
        }

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        // Trigger Migration
        Button(
            onClick = vm::triggerMigration,
            enabled = !state.isLoading && state.seeded,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (state.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = Color.White,
                    strokeWidth = 2.dp
                )
            } else {
                Text("Trigger Migration", fontWeight = FontWeight.SemiBold)
            }
        }

        Spacer(Modifier.height(10.dp))

        // Reset
        OutlinedButton(
            onClick = vm::reset,
            enabled = !state.isLoading && (state.seeded || state.result != DemoResult.Idle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Reset")
        }

        Spacer(Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        when (val result = state.result) {
            is DemoResult.Idle    -> Unit
            is DemoResult.Crash   -> CrashCard(result.error)
            is DemoResult.Success -> {
                SuccessCard(result.users)
                Spacer(Modifier.height(16.dp))
                SyncChaosControls(state, vm)
            }
        }
    }
}

private val ChaosMode.label: String
    get() = when (this) {
        ChaosMode.NORMAL -> "Normal"
        ChaosMode.PARTIAL_BATCH_FAILURE -> "Partial Batch Fail (1st ACK, rest fail)"
        ChaosMode.NETWORK_CHAOS -> "Network Drop / 503 (Retry)"
        ChaosMode.PERMANENT_4XX -> "Permanent 400 (Fail)"
    }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SyncChaosControls(state: MigrationUiState, vm: MigrationViewModel) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Sync & Chaos Controls",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(12.dp))

            // Local edit
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = state.emailInput,
                    onValueChange = vm::onEmailChange,
                    label = { Text("Email") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = vm::editUser) { Text("Edit row 1") }
            }
            Spacer(Modifier.height(12.dp))

            // Chaos mode
            Text("Network chaos mode", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChaosMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.chaosMode == mode,
                        onClick = { vm.onChaosModeChange(mode) },
                        label = { Text(mode.label) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))

            // Server and sync actions
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::refreshRemote, modifier = Modifier.weight(1f)) {
                    Text("Refresh Remote")
                }
                Button(onClick = vm::triggerBatchSync, modifier = Modifier.weight(1f)) {
                    Text("Trigger Batch Sync")
                }
            }
            OutlinedButton(onClick = vm::addRemoteUser, modifier = Modifier.fillMaxWidth()) {
                Text("Add New Remote User on Server")
            }
            Spacer(Modifier.height(8.dp))

            WorkStatusPanel(state)

            if (state.status.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(state.status, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Policy: PENDING edits are never overwritten by a refresh; rows become SYNCED only " +
                    "after a server ACK for the same localVersion. Retries: up to " +
                    "${SyncUploadWorker.MAX_RETRIES}, backoff ${SyncScheduler.BACKOFF_SECONDS}s doubling.",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
private fun WorkStatusPanel(state: MigrationUiState) {
    val work = state.work
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(color = Color(0xFF1E1E1E), shape = MaterialTheme.shapes.small)
            .padding(12.dp)
    ) {
        Text(
            text = if (work == null) "WorkInfo: no batch sync yet"
                   else "WorkInfo: ${work.state} · runAttemptCount ${work.runAttemptCount}",
            color = when (work?.state) {
                WorkInfo.State.SUCCEEDED -> Color(0xFF81C784)
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> Color(0xFFFF8A80)
                WorkInfo.State.RUNNING -> Color(0xFF90CAF9)
                else -> Color(0xFFFFE082)
            },
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
        val lines = listOfNotNull(
            work?.detail?.takeIf { work.state != WorkInfo.State.SUCCEEDED || state.lastAttempt.isEmpty() },
            state.lastAttempt.takeIf { it.isNotEmpty() }?.let { "Last: $it" }
        ).distinct()
        lines.forEach {
            Text(it, color = Color(0xFFE0E0E0), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}

@Composable
private fun CrashCard(error: Throwable) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Migration Failed",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "${error.javaClass.simpleName}:\n${error.message ?: "no message"}",
                modifier = Modifier
                    .fillMaxWidth()
                    .background(color = Color(0xFF1E1E1E), shape = MaterialTheme.shapes.small)
                    .padding(12.dp),
                color = Color(0xFFFF6B6B),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
    }
}

@Composable
private fun SuccessCard(users: List<UserEntityV2>) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Migration Successful",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1B5E20)
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${users.size} row(s) found",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF2E7D32)
            )
            Spacer(Modifier.height(16.dp))
            LazyColumn(
                modifier = Modifier.height((users.size * 104).coerceAtMost(420).dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(users) { UserRow(it) }
            }
        }
    }
}

@Composable
private fun UserRow(user: UserEntityV2) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "id: ${user.id}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "name: ${user.name}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f)
                )
                SyncBadge(user.syncState)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "email: \"${user.email}\"" +
                        if (user.email.isEmpty()) "  ← DEFAULT '' backfilled" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (user.email.isEmpty()) Color(0xFF795548)
                        else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "localVersion: ${user.localVersion} · mutation: ${user.clientMutationId?.take(8) ?: "—"}" +
                        " · lastSynced: ${formatTime(user.lastSyncedAt)}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun SyncBadge(syncState: String) {
    val synced = syncState == SyncState.SYNCED
    Text(
        text = syncState,
        modifier = Modifier
            .background(
                color = if (synced) Color(0xFFC8E6C9) else Color(0xFFFFE0B2),
                shape = MaterialTheme.shapes.small
            )
            .padding(horizontal = 8.dp, vertical = 2.dp),
        color = if (synced) Color(0xFF1B5E20) else Color(0xFFE65100),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold
    )
}

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

private fun formatTime(millis: Long): String =
    if (millis <= 0) "never" else timeFormat.format(Instant.ofEpochMilli(millis))
