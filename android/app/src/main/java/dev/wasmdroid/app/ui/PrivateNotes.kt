package dev.wasmdroid.app.ui

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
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

internal object TaskBoard {
    fun document(context: Context): String {
        fun asset(name: String) = context.assets.open("task-board/$name").use { it.readBytes() }
        val html = Base64.encodeToString(asset("index.html"), Base64.NO_WRAP)
        val script = "import base64\nPAGE=base64.b64decode('$html').decode()\n" + asset("web.py").decodeToString()
        fun worker(code: String) = JSONObject().put("image", Starter.Python.evidence.reference)
            .put("command", JSONArray(listOf("python", "-u", "-c", code)))
        val db = worker(asset("database.py").decodeToString()).put("volumes", JSONArray().put("data:/data"))
        val web = worker(script).put("ports", JSONArray().put("8080")).put("depends_on", JSONArray().put("db"))
        return JSONObject().put("services", JSONObject().put("db", db).put("web", web))
            .put("volumes", JSONObject().put("data", JSONObject())).toString()
    }
}

internal enum class GroupStarter(val title: String, val prefix: String, val description: String) {
    Notes("Private notes", "notes", "A local web page and a private key-value database. Each copy stores its own note."),
    Tasks("Task board", "tasks", "Track up to 100 tasks on a local web page. A separate Python service stores them in SQLite.");

    suspend fun document(context: Context) = when (this) {
        Notes -> NotesProject.document
        Tasks -> withContext(Dispatchers.IO) { TaskBoard.document(context) }
    }

    /** Annotate only the checked generated plan before presenting it for review. */
    fun reviewed(preview: String): String {
        val expected = if (this == Notes) "sha256:${NotesProject.hash}" else Starter.Python.evidence.digest
        val plan = JSONObject(preview)
        val services = plan.getJSONObject("services")
        check(services.length() == 2 && listOf("web", "db").all {
            services.getJSONObject(it).getString("digest") == expected
        })
        for (role in listOf("web", "db")) {
            val spec = services.getJSONObject(role).getJSONObject("spec")
            val labels = spec.getJSONObject("labels")
            labels.put("dev.wasmdroid.catalog.artifact_digest", expected)
            if (role == "web") {
                val ports = spec.getJSONArray("ports")
                check(ports.length() == 1 && ports.getJSONObject(0).getInt("instance_port") == 8080)
                // The native application descriptor uses this marker to select the Open action.
                labels.put("dev.wasmdroid.catalog.primary", "true")
                    .put("dev.wasmdroid.ui.name", "$title · ${plan.getString("id").takeLast(6)}")
                    .put("dev.wasmdroid.web.port", "8080")
                    .put("dev.wasmdroid.web.path", "/")
            }
        }
        return plan.toString()
    }
}

@Composable
internal fun GroupSetup(
    state: AppState, model: AppModel, created: () -> Unit, starter: GroupStarter, needsPython: Boolean = false,
) {
    val context = LocalContext.current
    var review by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val available = state.runtimeAvailable && state.connected && !busy && !state.packageWorkActive() && !state.packagesUnavailable
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(starter.title, style = MaterialTheme.typography.titleMedium)
            Text(starter.description)
            if (needsPython) {
                Text(Starter.Python.evidence.reference, style = MaterialTheme.typography.bodySmall)
                FilledTonalButton(enabled = available, onClick = { model.pull(Starter.Python.evidence.reference) }) {
                    Text("Download Python")
                }
            } else FilledTonalButton(enabled = available, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = starter.prefix + "-" + UUID.randomUUID().toString().take(12)
                        val preview = model.dataEngine().previewStack(id, starter.document(context)).await()
                        review = id to starter.reviewed(preview)
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        error = "Could not prepare this group. Check the installed package and try again."
                    } finally { busy = false }
                }
            }) { Text("Review setup") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    review?.let { (id, preview) ->
        AlertDialog(onDismissRequest = { if (!busy) review = null }, title = { Text("Create ${starter.title.lowercase()}") },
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
                            error = if (saved) "Saved. Check My apps after reconnecting." else "Could not create the group. Review setup again."
                        } finally {
                            busy = false
                            review = null
                        }
                    }
                }) { Text("Create group") }
            })
    }
}
