package dev.wasmdroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.wasmdroid.app.engine.BackupPlan
import dev.wasmdroid.app.engine.VolumeBackups
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
internal fun ScheduledVolumeBackup(volume: String, state: AppState) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val record = state.volumes.asSequence().map(::JSONObject).find { it.optString("name") == volume } ?: return
    key(volume, record.getLong("created_at_ms")) {
        var active by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf(false) }
        var plan by remember { mutableStateOf<BackupPlan?>(null) }
        LaunchedEffect(Unit) {
            plan = withContext(Dispatchers.IO) { VolumeBackups.plans(context).find { it.matches(record) } }
            active = plan?.enabled == true
            busy = false
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Daily backup", style = MaterialTheme.typography.titleMedium)
            Text("Keep the latest copy on this phone while charging. Active data sets are skipped. Save a copy or manage backups in Settings.")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = active, enabled = !busy, onCheckedChange = { enabled ->
                    scope.launch {
                        busy = true
                        error = false
                        try {
                            val next = BackupPlan(plan?.uid ?: UUID.randomUUID().toString(), volume, record.getLong("created_at_ms"), enabled)
                            withContext(Dispatchers.IO) { VolumeBackups.schedule(context, next) }
                            plan = next
                            active = enabled
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            error = true
                        } finally { busy = false }
                    }
                })
                Text(if (active) "Enabled" else "Off")
            }
            if (error) Text("Could not save this schedule.", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun BackupLibrary() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var plans by remember { mutableStateOf<List<Pair<BackupPlan, Long>>>(emptyList()) }
    var remove by remember { mutableStateOf<BackupPlan?>(null) }
    var selected by remember { mutableStateOf<BackupPlan?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        val plan = selected
        selected = null
        if (uri != null && plan != null) scope.launch {
            working = true
            message = try {
                withContext(Dispatchers.IO) {
                    plan.file(context).inputStream().use { input ->
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out -> input.copyTo(out, 65536) }
                    }
                }
                "Saved. Select Restore backup under Manage data to use this copy."
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                "Could not save this copy."
            } finally { working = false }
        } else if (uri != null) message = "Choose a backup again."
    }
    LaunchedEffect(revision) {
        plans = withContext(Dispatchers.IO) { VolumeBackups.plans(context).map { it to it.file(context).lastModified() } }
    }
    if (plans.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Scheduled backups", style = MaterialTheme.typography.titleMedium)
        Text("These private copies are removed when WasmDroid is uninstalled.")
        plans.forEach { (plan, stamp) ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(plan.name, style = MaterialTheme.typography.titleSmall)
                    Text(if (plan.enabled) "Daily while charging" else "Paused")
                    Text(if (stamp == 0L) "No completed copy" else
                        DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault())))
                    if (stamp > 0) TextButton(enabled = !working, onClick = {
                        selected = plan
                        picker.launch("WasmDroid-backup.tar.gz")
                    }) { Text("Save a copy") }
                    TextButton(enabled = !working, onClick = { remove = plan }) { Text("Remove backup") }
                }
            }
        }
        TextButton(onClick = { revision++ }) { Text("Refresh backups") }
        message?.let { Text(it) }
    }
    remove?.let { plan ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Remove backup for ${plan.name}?") },
            text = { Text("This deletes the saved copy on this phone and turns off its schedule. Your original files stay in place.") },
            confirmButton = { TextButton(onClick = {
                remove = null
                scope.launch {
                    working = true
                    try { withContext(Dispatchers.IO) { VolumeBackups.forget(context, plan) } }
                    catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        message = "Could not remove the copy."
                    } finally { working = false; revision++ }
                }
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } })
    }
}
