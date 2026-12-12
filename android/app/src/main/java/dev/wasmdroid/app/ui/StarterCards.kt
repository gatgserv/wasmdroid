package dev.wasmdroid.app.ui

import android.net.Uri
import androidx.compose.ui.res.stringResource
import dev.wasmdroid.app.R
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun StarterCards(state: AppState, model: AppModel, installed: Map<String, String>, created: () -> Unit) {
    var selected by rememberSaveable { mutableStateOf<Starter?>(null) }
    var waiting by rememberSaveable { mutableStateOf<Starter?>(null) }
    LaunchedEffect(installed, waiting) {
        waiting?.let { starter ->
            if (starter.evidence.reference in installed) {
                selected = starter
                waiting = null
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Get started", style = MaterialTheme.typography.titleLarge)
        Text("Pick a project. Downloads use Wasmer Registry.", style = MaterialTheme.typography.bodyMedium)
        installed[NotesProject.reference]?.let(::JSONObject)?.takeIf(NotesProject::accepts)?.let {
            GroupSetup(state, model, created, GroupStarter.Notes)
        }
        Starter.entries.forEach { starter ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(starter.title, style = MaterialTheme.typography.titleMedium)
                        Text(starter.hint, style = MaterialTheme.typography.bodySmall)
                    }
                    FilledTonalButton(onClick = { waiting = null; selected = starter }) { Text("Set up") }
                }
            }
        }
        val python = installed[Starter.Python.evidence.reference]?.let(::JSONObject)
        if (python == null || Starter.Python.accepts(python)) {
            GroupSetup(state, model, created, GroupStarter.Tasks, needsPython = python == null)
        }
        HorizontalDivider()
        Text(stringResource(R.string.store_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.store_subtitle))
        Text(stringResource(R.string.search_public_connection), style = MaterialTheme.typography.bodySmall)
    }
    selected?.let { starter ->
        val reference = starter.evidence.reference
        val image = installed[reference]?.let(::JSONObject)
        val accepted = image != null && starter.accepts(image)
        var name by rememberSaveable(starter) { mutableStateOf(when (starter) {
            Starter.Website -> "My website"
            Starter.Database -> "My database"
            Starter.Python -> "Python console"
            Starter.Php -> "My PHP site"
        }) }
        var tree by remember(starter) { mutableStateOf<Uri?>(null) }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) tree = it }
        var working by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val resolver = LocalContext.current.contentResolver
        val ready = state.connected && state.runtimeAvailable && !state.packageWorkActive() &&
            !state.packagesUnavailable && "image:$reference" !in state.busy
        AlertDialog(
            onDismissRequest = { if (!working) selected = null },
            title = { Text(starter.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(reference, style = MaterialTheme.typography.labelLarge)
                    Text("This creates a stopped app with its own storage. Internet and LAN access stay off.")
                    if (starter.web) Text("The page opens on this phone. Stop the app to edit ${starter.index} in Manage data.")
                    if (image == null) {
                        Text("Download this release to continue. Compatibility depends on your device.")
                        if (state.packageWorkActive()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if (!accepted) {
                        Text("The installed file or command does not match this setup. Review Downloaded packages.",
                            color = MaterialTheme.colorScheme.error)
                    } else {
                        OutlinedTextField(value = name, onValueChange = { name = it.take(64) }, enabled = !working,
                            label = { Text("App name") }, singleLine = true)
                        if (starter == Starter.Website) {
                            Text(if (tree == null) "Start with a sample page or copy a folder containing index.html." else
                                "The selected folder and its subfolders will be copied once. All copied files can be served. Choose only public website files.")
                            Text("Up to 512 entries and 64 MiB. The original files stay untouched.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(enabled = !working, onClick = {
                                if (tree == null) pick.launch(null) else tree = null
                            }) { Text(if (tree == null) "Choose folder" else "Use sample page") }
                        }
                    }
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                if (image == null) Button(enabled = ready, onClick = {
                    waiting = starter
                    model.pull(reference)
                    selected = null
                }) { Text("Download") }
                else if (accepted) Button(enabled = ready && !working && name.isNotBlank(), onClick = {
                    working = true
                    error = null
                    scope.launch {
                        var saved = false
                        try {
                            createStarter(model.dataEngine(), starter, name, resolver, tree)
                            saved = true
                            model.refreshDataTools()
                            selected = null
                            created()
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            error = if (saved) "Saved. Check My apps after reconnecting."
                                else "Could not create the project. Check the package, available space and selected files."
                            if (saved) selected = null
                        } finally { working = false }
                    }
                }) { Text("Create app") }
            },
            dismissButton = { TextButton(enabled = !working, onClick = { selected = null }) { Text("Close") } },
        )
    }
}
