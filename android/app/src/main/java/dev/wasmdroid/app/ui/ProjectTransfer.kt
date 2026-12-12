package dev.wasmdroid.app.ui

import android.net.Uri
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
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.zip.ZipInputStream

@Composable
private fun ProjectReview(
    project: PortableProject, exporting: Boolean, enabled: Boolean,
    close: () -> Unit, confirm: () -> Unit, choices: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (exporting) "Export project" else "Import project") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(project.reference, style = MaterialTheme.typography.titleMedium)
                Text(project.digest, style = MaterialTheme.typography.bodySmall)
                Text("Command · ${project.command}")
                Text("Data sets · ${project.slots.size}")
                val mounts = project.spec.getJSONArray("mounts")
                repeat(mounts.length()) { i ->
                    val mount = mounts.getJSONObject(i)
                    Text(mount.getString("target") + if (mount.getBoolean("read_only")) " · Read only" else " · Writable")
                }
                if (exporting) {
                    Text("The ZIP includes all mounted data, which may contain private files and credentials. It is not encrypted. Save it only to a trusted location.")
                    Text("The package, custom environment variables, browser data, network grants, schedules and startup policies are excluded. Review settings again after import.")
                } else {
                    Text("Use only trusted archives. This creates a stopped copy with new data sets. It cannot grant Internet, LAN or automatic startup. Review the files and settings before starting.")
                }
                choices()
                if (project.arguments.isNotEmpty()) {
                    Text("Command arguments")
                    project.arguments.forEach { Text(JSONObject.quote(it), style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = { Button(enabled = enabled, onClick = confirm) { Text(if (exporting) "Save" else "Import copy") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
internal fun ExportProjectButton(row: JSONObject, state: AppState, model: AppModel, editable: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val spec = row.getJSONObject("spec")
    val digest = state.images.asSequence().map(::JSONObject)
        .find { it.optString("reference") == spec.getString("artifact_ref") }?.getString("digest")
    var show by remember { mutableStateOf(false) }
    var keepArgs by remember { mutableStateOf(false) }
    var reviewed by remember { mutableStateOf<Pair<PortableProject, JSONObject>?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val requested = reviewed
        reviewed = null
        if (uri != null && requested != null) scope.launch {
            working = true
            message = try {
                requested.first.export(context, model.dataEngine(), requested.second, uri)
                "Project exported."
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                "Cannot export. Stop services using this data, check free space and retry."
            } finally { working = false }
        } else if (uri != null) message = "Review the project again before saving."
    }
    Column {
        OutlinedButton(enabled = editable && !working && digest != null, onClick = {
            message = null
            keepArgs = false
            show = true
        }) { Text("Export project") }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it) }
    }
    if (show) {
        val project = remember(row.toString(), digest, keepArgs) {
            runCatching { PortableProject.fromService(spec, checkNotNull(digest), keepArgs) }.getOrNull()
        }
        if (project == null) {
            AlertDialog(onDismissRequest = { show = false }, title = { Text("Unsupported project settings") },
                text = { Text("Only standalone services using named volumes and portable settings can be exported.") },
                confirmButton = { TextButton(onClick = { show = false }) { Text("Close") } })
        } else ProjectReview(project, true, editable, { show = false }, {
            reviewed = project to row
            show = false
            picker.launch("WasmDroid-project.zip")
        }) {
            if ((spec.optJSONArray("args")?.length() ?: 0) > 0 && !fixedProjectArguments(spec)) {
                Row {
                    Checkbox(checked = keepArgs, onCheckedChange = { keepArgs = it })
                    Text("Include command arguments. Check them for secrets first.")
                }
            }
        }
    }
}

@Composable
internal fun ImportProjectButton(state: AppState, model: AppModel) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var waiting by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<Pair<PortableProject, Uri>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            waiting = true
            message = null
            try {
                review = withContext(Dispatchers.IO) {
                    ZipInputStream(checkNotNull(context.contentResolver.openInputStream(uri)).buffered()).use {
                        PortableProject.readHeader(it) to uri
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                message = "Cannot read this WasmDroid project."
            } finally { waiting = false }
        }
    }
    Column {
        OutlinedButton(enabled = state.connected && state.runtimeAvailable && !waiting, onClick = {
            picker.launch(arrayOf("application/zip", "application/octet-stream"))
        }) { Text("Import project") }
        if (waiting) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it) }
    }
    BackupLibrary()
    review?.let { (project, uri) ->
        val installed = project.installed(state.images)
        ProjectReview(project, false, installed && state.connected, { review = null }, {
            review = null
            scope.launch {
                waiting = true
                message = try {
                    project.importProject(context, model.dataEngine(), uri)
                    model.refreshDataTools()
                    "Imported a stopped copy. Review it in My apps."
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    "Import failed. Check the package, archive and available storage."
                } finally { waiting = false }
            }
        }) {
            if (!installed) Text("Install this exact package version and digest first.", color = MaterialTheme.colorScheme.error)
        }
    }
}
