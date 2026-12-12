package dev.wasmdroid.app.ui

import android.app.TimePickerDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.wasmdroid.app.engine.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Copy portable controls only. Arguments, environment values, working paths,
 * labels with arbitrary data, persistent datasets and grants require fresh input. */
internal fun duplicateServiceDraft(spec: JSONObject): String {
    val result = JSONObject()
    for (field in listOf("artifact_ref", "endpoint_id", "command", "network", "tty", "stdin_open", "resources")) {
        if (spec.has(field)) result.put(field, spec.get(field))
    }
    val ports = JSONArray(spec.optJSONArray("ports")?.toString() ?: "[]")
    for (index in 0 until ports.length()) ports.getJSONObject(index).put("host_port", 0)
    val source = spec.optJSONObject("labels")
    val labels = JSONObject()
    for (key in listOf("dev.wasmdroid.web.port", "dev.wasmdroid.startup.port")) {
        source?.optString(key)?.toIntOrNull()?.takeIf { it in 1..65535 }?.let { labels.put(key, it.toString()) }
    }
    labels.put("dev.wasmdroid.ui.name", "Copy of " + spec.getString("command").take(32))
    return result.put("labels", labels).put("ports", ports)
        .put("args", JSONArray()).put("env", JSONObject()).put("mounts", JSONArray())
        .put("internet_access", false).put("lan_access", false)
        .put("start_on_boot", false).put("restart_policy", "no").toString()
}

internal fun nextServiceTime(now: ZonedDateTime, hour: Int, minute: Int): Long {
    val time = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
    return (if (time.isAfter(now)) time else time.plusDays(1)).toInstant().toEpochMilli()
}

private fun formattedTime(at: Long): String =
    DateTimeFormatter.ofPattern("EEE, MMM d · HH:mm z", Locale.ENGLISH)
        .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

private enum class ServicePanel { Health, Schedule, Updates, Duplicate }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServiceTools(row: JSONObject, state: AppState, model: AppModel) {
    val id = row.getString("id")
    if (id in state.memberships) return
    val spec = row.getJSONObject("spec")
    val version = row.getLong("version")
    val status = row.getString("state")
    val reference = spec.getString("artifact_ref")
    val running = status == "running"
    var panel by remember(id) { mutableStateOf<ServicePanel?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ServicePanel.entries.forEach { option ->
            if (option != ServicePanel.Updates || reference.startsWith("wasmer.io/")) {
                FilterChip(selected = panel == option, enabled = state.connected,
                    onClick = { panel = option.takeUnless { it == panel } },
                    label = { Text(option.name) })
            }
        }
    }
    if (!state.connected) return
    val selectedPanel = panel ?: return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (selectedPanel) {
            ServicePanel.Health -> if (running) ServiceHealth(id, webTarget(row.toString(), state), model)
                else Text("Start this app to check worker health and see resource history.")
            ServicePanel.Duplicate -> {
                Text("Copy the package, command, terminal, timeout and app ports. Add arguments, settings and volumes again. The copy starts with automatic phone ports, network access off and no automation.")
                OutlinedButton(enabled = state.runtimeAvailable, onClick = {
                    model.configuration.create(duplicateServiceDraft(spec))
                }) { Text("Review copy") }
            }
            ServicePanel.Schedule, ServicePanel.Updates -> key(id, version, panel) {
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                var review by remember { mutableStateOf<ServiceToolsReview?>(null) }
                var loading by remember { mutableStateOf(true) }
                var refresh by remember { mutableIntStateOf(0) }
                LaunchedEffect(lifecycle, refresh, state.controllers[id]) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        do {
                            review = try {
                                model.dataEngine().serviceTools(id).await().takeIf { it.version == version }
                            } catch (failure: Exception) {
                                if (failure is CancellationException) throw failure
                                null
                            }
                            loading = false
                            if (review?.alarm == null) break
                            delay(5_000)
                        } while (isActive)
                    }
                }
                val current = review
                if (current == null) {
                    if (loading) Text("Checking service…")
                    else TextButton(onClick = { refresh++ }) { Text("Refresh service details") }
                } else if (panel == ServicePanel.Schedule) {
                    ServiceSchedule(current, status, model) { refresh++ }
                } else {
                    ReleaseChoices(current, reference, status, state, model)
                }
            }
        }
    }
}

@Composable
private fun ServiceSchedule(review: ServiceToolsReview, status: String, model: AppModel, refresh: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember(review) { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(ServiceAlarms.available(context)) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = ServiceAlarms.available(context)
        refresh()
    }
    val running = status == "running"
    val alarm = review.alarm
    fun perform(block: suspend (ServiceSupervisor) -> Unit) {
        if (busy) return
        busy = true
        error = false
        scope.launch {
            try {
                block(model.dataEngine())
                selected = null
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = true
            } finally {
                busy = false
                refresh()
            }
        }
    }
    if (alarm != null) {
        if (!review.active) Text("This schedule is no longer valid. Clear it to choose another time.")
        Text("${if (alarm.action == "start") "Start" else "Stop"} · ${formattedTime(alarm.at)}")
        OutlinedButton(enabled = !busy, onClick = {
            perform { it.cancelServiceAlarm(review.id, alarm.nonce).await() }
        }) { Text("Cancel schedule") }
    } else if (status !in setOf("created", "exited", "running")) {
        Text("Retry this app before scheduling.")
    } else {
        Text("One action at the chosen time. Restarting the device, changing the app or using Stop all invalidates it. Android may delay or prevent delivery.")
        if (Build.VERSION.SDK_INT >= 31 && !allowed) {
            Text("Allow Alarms & reminders for precise timing, then return to choose a time.")
            OutlinedButton(onClick = {
                try {
                    settings.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        "package:${context.packageName}".toUri()))
                } catch (_: RuntimeException) { error = true }
            }) { Text("Open alarm settings") }
        } else {
            OutlinedButton(enabled = !busy, onClick = {
                val time = ZonedDateTime.now().plusMinutes(15)
                TimePickerDialog(context, { _, h, m -> selected = nextServiceTime(ZonedDateTime.now(), h, m) },
                    time.hour, time.minute, true).show()
            }) { Text(if (running) "Choose stop time" else "Choose start time") }
            selected?.let { at ->
                Text(formattedTime(at))
                Button(enabled = !busy, onClick = {
                    perform { it.scheduleService(review, if (running) "stop" else "start", at).await() }
                }) { Text(if (running) "Schedule stop" else "Schedule start") }
            }
        }
    }
    if (error) Text("Schedule could not be changed. Check alarm access and the current service state.",
        color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ReleaseChoices(
    review: ServiceToolsReview, reference: String, status: String, state: AppState, model: AppModel,
) {
    val images = remember(state.images) { state.images.map(::JSONObject).associateBy { it.getString("reference") } }
    val current = images[reference]?.let { ServiceRelease.parse(it) } ?: return
    val previous = ServiceRelease.optional(review.previous)
    val scope = rememberCoroutineScope()
    var candidate by remember { mutableStateOf<ServiceRelease?>(null) }
    var confirmation by remember(review) { mutableStateOf<Pair<ServiceRelease, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val stopped = status in setOf("created", "exited", "dead") && state.controllers[review.id] == null
    Text("Check the default stable release on Wasmer Registry. Downloading leaves this app unchanged.")
    OutlinedButton(enabled = !busy, onClick = {
        busy = true
        message = "Checking…"
        candidate = null
        scope.launch {
            try {
                candidate = ServiceRelease.optional(model.dataEngine().latestServiceRelease(reference).await())
                message = if (candidate == null) "No newer stable default release found." else "Update available"
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                message = "Could not check the registry. Try again later."
            } finally { busy = false }
        }
    }) { Text("Check for updates") }
    if (message.isNotBlank()) Text(message)
    if (!stopped) Text("Stop the app before switching versions.")
    if (review.alarm != null) Text("Cancel the scheduled action before switching versions.")
    for ((pin, rollback) in listOfNotNull(candidate?.let { it to false }, previous?.let { it to true })) {
        if (rollback && pin == candidate) continue
        Text(pin.reference, style = MaterialTheme.typography.titleSmall)
        val local = images[pin.reference]?.let { ServiceRelease.parse(it) }
        when {
            local == null -> OutlinedButton(enabled = !busy && !state.packageWorkActive() &&
                !state.packagesUnavailable && "pull:${pin.reference}" !in state.busy,
                onClick = { model.pull(pin.reference) }) { Text("Download release") }
            local != pin -> Text("The downloaded file differs from this release. Switching is unavailable.")
            else -> OutlinedButton(enabled = !busy && stopped && review.alarm == null && state.runtimeAvailable,
                onClick = { confirmation = pin to rollback }) {
                Text(if (rollback) "Review rollback" else "Review update")
            }
        }
    }
    confirmation?.let { (pin, rollback) ->
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(if (rollback) "Roll back package?" else "Update package?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("From $reference\nTo ${pin.reference}")
                Text(pin.digest, style = MaterialTheme.typography.bodySmall)
                Text("This release will have access to your current arguments, environment and mounted files. Back up your data first. Rolling back a package will not restore earlier data.")
                Text("Network grants and automatic starts turn off. Phone ports become automatic. The app gets a fresh browser profile. Old website data and shortcuts will no longer be accessible.")
                Text("One previous package is retained. The app stays stopped.")
            } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } },
            confirmButton = { Button(enabled = !busy && stopped && localMatch(images[pin.reference], pin), onClick = {
                confirmation = null
                busy = true
                message = "Verifying installed files…"
                scope.launch {
                    try {
                        model.dataEngine().switchServiceRelease(review, current, pin, rollback).await()
                        message = "Version changed. Review settings before starting."
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        message = "Could not switch. Check service state, installed files and command compatibility."
                    } finally { busy = false }
                }
            }) { Text(if (rollback) "Roll back" else "Update") } })
    }
}

internal fun localMatch(image: JSONObject?, pin: ServiceRelease) =
    image != null && image.optString("reference") == pin.reference && image.optString("digest") == pin.digest
