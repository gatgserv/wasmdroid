package dev.wasmdroid.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import org.json.JSONObject

internal fun validLeaf(name: String) = name.isNotBlank() && name !in listOf(".", "..") &&
    name.none { it in "/\\:" || it.isISOControl() } && name.toByteArray().size <= 255

internal fun mountedVolumes(spec: JSONObject): List<String> {
    val mounts = spec.optJSONArray("mounts") ?: return emptyList()
    return (0 until mounts.length()).mapNotNull { i ->
        val source = mounts.getJSONObject(i).getJSONObject("source")
        source.optString("source").takeIf { source.optString("type") == "volume" }
    }.distinct()
}

internal enum class FileAction { New, Edit, Rename, SQLite }
internal class EditTarget(
    row: JSONObject, val volume: String, val path: String, val action: FileAction,
    val metadata: JSONObject? = null,
) {
    val id = row.getString("id")
    val version = row.getLong("version")
    var name by mutableStateOf(metadata?.getString("name").orEmpty())
    var source by mutableStateOf<JSONObject?>(null)
    var draft by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var selected by mutableStateOf<Cell?>(null)
    var offsets by mutableStateOf(listOf<Int>())
    class Cell(val row: String, val column: String, val original: String)

    val dirty get() = when (action) {
        FileAction.New -> name.isNotEmpty() || draft.isNotEmpty()
        FileAction.Rename -> name != metadata?.getString("name")
        FileAction.Edit -> draft != source?.getString("text").orEmpty()
        FileAction.SQLite -> selected != null && draft != selected?.original
    }

    suspend fun request(model: AppModel, payload: JSONObject, after: (JSONObject) -> Unit) {
        if (busy) return
        busy = true
        error = null
        val op = payload.getString("op")
        try {
            val engine = model.dataEngine()
            val target = when (action) {
                FileAction.New -> if (path.isEmpty()) name else "$path/$name"
                else -> path
            }
            val result = engine.beginDataOperation(id).await().use { lease ->
                val row = JSONObject(lease.record)
                check(row.getLong("version") == version && volume in mountedVolumes(row.getJSONObject("spec")))
                withContext(NonCancellable + Dispatchers.IO) {
                    JSONObject(engine.editVolumeFile(volume, target, payload.toString()).await())
                }
            }
            after(result)
            if (op !in listOf("read", "browse")) model.refreshDataTools()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error = when (op) {
                "read" -> "Cannot open this file. Select UTF-8 text up to 128 KiB and stop apps using this data."
                "browse" -> "Cannot open this database or table. Select a standalone SQLite file up to 16 MiB, without WAL or journal files."
                "rename" -> "Could not rename. Check for changes or another item with this name."
                else -> "Could not save. Check the value, free space and whether the file has changed."
            }
        } finally { busy = false }
    }
}

// File contents live in the ViewModel only. Never save them in an Activity bundle.
internal class VolumeEditorState {
    var target by mutableStateOf<EditTarget?>(null)
}

@Composable
internal fun VolumeEditor(id: String, model: AppModel) {
    val state = model.volumeEditor
    val target = state.target?.takeIf { it.id == id } ?: return
    key(target) {
        val scope = rememberCoroutineScope()
        var confirmDiscard by remember { mutableStateOf(false) }
        fun dismiss() {
            if (target.busy) return
            if (target.dirty) confirmDiscard = true else state.target = null
        }
        fun save() {
            val payload = when (target.action) {
                FileAction.Rename -> JSONObject().put("op", "rename").put("name", target.name)
                    .put("expected_size", target.metadata!!.getLong("size_bytes"))
                    .put("modified_ns", target.metadata.getLong("modified_ns"))
                FileAction.New, FileAction.Edit -> JSONObject().put("op", "save").put("text", target.draft)
                    .put("expected", target.source?.getString("digest"))
                FileAction.SQLite -> return
            }
            scope.launch { target.request(model, payload) { state.target = null } }
        }
        LaunchedEffect(target) {
            if (target.source == null && !target.busy) {
                when (target.action) {
                    FileAction.Edit -> target.request(model, JSONObject().put("op", "read")) {
                        target.source = it
                        target.draft = it.getString("text")
                    }
                    FileAction.SQLite -> target.request(model, JSONObject().put("op", "browse")) { target.source = it }
                    else -> Unit
                }
            }
        }
        Dialog(onDismissRequest = ::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = ::dismiss, enabled = !target.busy) { Text("Close") }
                        if (target.action != FileAction.SQLite) {
                            val valid = when (target.action) {
                                FileAction.New -> validLeaf(target.name)
                                FileAction.Rename -> validLeaf(target.name) && target.dirty
                                else -> target.source != null && target.dirty
                            }
                            Button(enabled = valid && !target.busy && target.draft.toByteArray().size <= 131072, onClick = ::save) {
                                Text(if (target.action == FileAction.Rename) "Rename" else "Save")
                            }
                        }
                    }
                    Text(target.path.ifEmpty { "New file" }, maxLines = 2, style = MaterialTheme.typography.titleMedium)
                    if (target.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    target.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (target.action in listOf(FileAction.New, FileAction.Rename)) {
                        OutlinedTextField(value = target.name, onValueChange = { target.name = it.take(255) }, label = { Text("File name") },
                            singleLine = true, enabled = !target.busy, isError = target.name.isNotEmpty() && !validLeaf(target.name))
                    }
                    if (target.action == FileAction.New || target.action == FileAction.Edit && target.source != null) {
                        val count = target.draft.toByteArray().size
                        OutlinedTextField(value = target.draft, onValueChange = { target.draft = it },
                            modifier = Modifier.fillMaxWidth().weight(1f), enabled = !target.busy,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            label = { Text("Text editor") }, isError = count > 131072,
                            supportingText = { Text("UTF-8 · $count / 131072 bytes") })
                    }
                    if (target.action == FileAction.SQLite) target.source?.let { DatabasePage(target, model, it) }
                }
            }
        }
        if (confirmDiscard) AlertDialog(onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard unsaved changes?") },
            confirmButton = { TextButton(onClick = { state.target = null }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } })
    }
}

@Composable
private fun DatabasePage(target: EditTarget, model: AppModel, page: JSONObject) {
    val scope = rememberCoroutineScope()
    val tables = page.getJSONArray("tables")
    val table = page.optString("table")
    val offset = page.optInt("offset")
    fun load(name: String?, next: Int, offsets: List<Int>) {
        val request = JSONObject().put("op", "browse").put("table", name).put("offset", next)
        scope.launch { target.request(model, request) { target.source = it; target.offsets = offsets } }
    }
    if (table.isEmpty()) {
        Text("SQLite tables", style = MaterialTheme.typography.titleLarge)
        if (tables.length() == 0) Text("No supported tables with row IDs.")
        LazyColumn {
            items(tables.length()) { index ->
                val name = tables.getString(index)
                OutlinedButton(enabled = !target.busy, onClick = { load(name, 0, emptyList()) }) { Text(name) }
            }
        }
        return
    }
    val rows = page.getJSONArray("rows")
    val columns = page.getJSONArray("columns")
    val editable = page.getBoolean("editable")
    TextButton(enabled = !target.busy, onClick = { load(null, 0, emptyList()) }) { Text("All tables") }
    Text(table, style = MaterialTheme.typography.titleLarge)
    if (!editable) Text("Read only. This database uses triggers.")
    if (rows.length() == 0) Text("This table is empty.")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(enabled = !target.busy && target.offsets.isNotEmpty(), onClick = {
            load(table, target.offsets.last(), target.offsets.dropLast(1))
        }) { Text("Previous") }
        OutlinedButton(enabled = !target.busy && page.getBoolean("more"), onClick = {
            load(table, offset + rows.length(), target.offsets + offset)
        }) { Text("Next") }
    }
    key(page) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val id = row.getString("id")
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Row $id", style = MaterialTheme.typography.labelLarge)
                        repeat(columns.length()) { c ->
                            val cell = row.getJSONArray("cells").getJSONObject(c)
                            val name = columns.getString(c)
                            val value = cell.getString("value")
                            if (editable && !cell.optBoolean("locked")) {
                                TextButton(enabled = !target.busy, onClick = {
                                    target.selected = EditTarget.Cell(id, name, value)
                                    target.draft = value
                                    target.error = null
                                }) { Text("$name · $value", maxLines = 3) }
                            } else Text("$name · $value", maxLines = 3)
                        }
                    }
                }
            }
        }
    }
    target.selected?.let { cell ->
        fun cancel() { if (!target.busy) { target.selected = null; target.draft = ""; target.error = null } }
        AlertDialog(onDismissRequest = ::cancel, title = { Text("Edit ${cell.column}") },
            text = { Column {
                Text("Row ${cell.row} · Save as text using SQLite column affinity.")
                OutlinedTextField(value = target.draft, onValueChange = { target.draft = it }, enabled = !target.busy)
                target.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = {
                Button(enabled = !target.busy && target.dirty && target.draft.toByteArray().size <= 4096,
                    onClick = {
                        val request = JSONObject().put("op", "update").put("row", cell.row.toLong()).put("column", cell.column)
                            .put("value", target.draft).put("expected", page.getString("digest")).put("offset", offset).put("table", table)
                        scope.launch { target.request(model, request) { target.source = it; target.selected = null; target.draft = "" } }
                    }) { Text("Save cell") }
            }, dismissButton = { TextButton(enabled = !target.busy, onClick = ::cancel) { Text("Cancel") } })
    }
}
