package dev.wasmdroid.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.wasmdroid.app.engine.installedCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** An imported, first-party module. Only the exact reproducible build gets this setup. */
internal object NotesProject {
    const val hash = "7afb85df182a15bae892c375ae23f642e425e5b818d677513964a27a05a7bb5a"
    const val reference = "local.wasmdroid/sha256/$hash"

    fun accepts(image: JSONObject) =
        image.optString("reference") == reference && image.optString("digest") == "sha256:$hash" &&
            "main" in installedCommands(image)

    val document = """
        {
          "services": {
            "db": {"image":"$reference","command":["main","db","/data"],"volumes":["data:/data"]},
            "web": {"image":"$reference","command":["main","web"],"ports":["8080"],"depends_on":["db"]}
          },
          "volumes": {"data":{}}
        }
    """.trimIndent()
}

@Composable
internal fun PrivateNotesSetup(state: AppState, model: AppModel, created: () -> Unit) {
    var review by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val available = state.runtimeAvailable && state.connected && !busy
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Private notes", style = MaterialTheme.typography.titleMedium)
            Text("A local web page and a private key-value database. Each copy stores its own note.")
            FilledTonalButton(enabled = available, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = "notes-" + UUID.randomUUID().toString().take(12)
                        val preview = model.dataEngine().previewStack(id, NotesProject.document).await()
                        review = id to preview
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        error = "Could not prepare Notes. Check the imported module and try again."
                    } finally { busy = false }
                }
            }) { Text("Review setup") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    review?.let { (id, preview) ->
        AlertDialog(onDismissRequest = { if (!busy) review = null }, title = { Text("Create private notes") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Group · $id")
                    Text("Only the web page opens on your phone. The database has no published port. Both services start stopped.")
                    StackPreview(JSONObject(preview))
                }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { review = null }) { Text("Cancel") } },
            confirmButton = {
                Button(enabled = available, onClick = {
                    busy = true
                    scope.launch {
                        var saved = false
                        try {
                            model.dataEngine().createReviewedStack(id, preview).await()
                            saved = true
                            model.refreshDataTools()
                            created()
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            error = if (saved) "Saved. Check My apps after reconnecting." else "Could not create Notes. Review setup again."
                        } finally {
                            busy = false
                            review = null
                        }
                    }
                }) { Text("Create group") }
            })
    }
}
