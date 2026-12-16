package dev.wasmdroid.app.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dev.wasmdroid.app.engine.ServiceSupervisor
import dev.wasmdroid.app.engine.WCGI_RUNNER
import dev.wasmdroid.app.engine.installedCommands
import dev.wasmdroid.app.engine.installedRunners
import dev.wasmdroid.app.engine.isWasiRunner
import dev.wasmdroid.engine.DataTransferControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

internal enum class Starter(val title: String, val hint: String, val command: String) {
    Website("Host a website", "Preview a local site or copy a folder from your phone.", "static-web-server"),
    Python("Run Python", "Use an interactive Python console with private storage.", "python"),
    Database("SQLite database", "Create a persistent database for offline queries.", "sqlite3"),
    Php("PHP development", "Edit a persistent PHP page and preview it locally.", "php");

    val evidence get() = androidRunEvidence.single { it.command == command }
    val web get() = this == Website || this == Php
    val index get() = if (this == Php) "index.php" else "index.html"
    fun accepts(image: JSONObject): Boolean {
        val runner = installedRunners(image)[command]
        return image.optString("reference") == evidence.reference &&
            image.optString("digest") == evidence.digest && command in installedCommands(image) &&
            (if (this == Php) runner == WCGI_RUNNER else runner == null || isWasiRunner(runner))
    }

    fun spec(name: String, volume: String): String {
        require(name.isNotBlank() && name.length <= 64 && name.none(Char::isISOControl))
        val value = commandSpec(evidence.reference, command, if (this == Php) WCGI_RUNNER else null)
        val labels = JSONObject().put("dev.wasmdroid.ui.name", name.trim())
        value.put("labels", labels)
        val target = if (web) "/public" else "/data"
        value.put("mounts", JSONArray().put(JSONObject()
            .put("source", JSONObject().put("type", "volume").put("source", volume))
            .put("target", target).put("read_only", web)))
        if (web) {
            labels.put("dev.wasmdroid.web.port", "8080").put("dev.wasmdroid.web.path", "/")
            value.put("ports", JSONArray().put(JSONObject().put("instance_port", 8080)
                .put("host_port", 0).put("protocol", "tcp")))
        } else {
            value.put("network", "none").put("stdin_open", true).put("tty", true)
        }
        when (this) {
            Website -> value.put("args", JSONArray(listOf("--host", "127.0.0.1", "--port", "8080", "--root", "/public")))
            Php -> value.put("env", JSONObject().put("SCRIPT_FILENAME", "/public/index.php").put("DOCUMENT_ROOT", "/public"))
            Database -> {
                labels.put("dev.wasmdroid.sqlite.volume", volume)
                value.put("args", JSONArray().put("/data/app.db"))
            }
            Python -> value.put("args", JSONArray().put("-i")).put("working_dir", "/data")
        }
        return ServiceConfigurationDraft.fromSpecification(value.toString()).specification()
    }
}

internal fun isPythonConsole(spec: JSONObject): Boolean = spec.optBoolean("tty") &&
    spec.optString("artifact_ref") == Starter.Python.evidence.reference && spec.optString("command") == "python"

private const val SITE_LIMIT = 64L * 1024 * 1024
private const val MAX_ENTRIES = 512

internal fun siteChild(parent: String, name: String): String {
    require(name.isNotBlank() && name != "." && name != ".." && name.none {
        it.isISOControl() || it == '/' || it == '\\' || it == ':'
    })
    return (if (parent.isEmpty()) name else "$parent/$name").also {
        require(it.toByteArray().size <= 512 && it.count { c -> c == '/' } < 12)
    }
}

private class SiteCopy(val engine: ServiceSupervisor, val volume: String) {
    private var remaining = SITE_LIMIT
    private var entries = 0
    private val visited = mutableSetOf<String>()
    private val paths = mutableSetOf<String>()

    suspend fun write(path: String, stream: InputStream) {
        require(remaining > 0)
        DataTransferControl().use { control ->
            engine.beginImport(volume, path, false, null, remaining.toULong(), control).await().use { out ->
                val buffer = ByteArray(32 * 1024)
                var written = 0L
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    require(n > 0 && n <= remaining)
                    written += n
                    check(out.write(if (n == buffer.size) buffer else buffer.copyOf(n)) == written.toULong())
                    remaining -= n
                }
                check(out.commit() == written.toULong())
            }
        }
    }

    suspend fun copy(resolver: ContentResolver, tree: Uri, id: String, parent: String = "") {
        require(visited.add(id))
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        checkNotNull(resolver.query(children, projection, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                require(++entries <= MAX_ENTRIES)
                val child = checkNotNull(cursor.getString(0))
                val path = siteChild(parent, checkNotNull(cursor.getString(1)))
                require(paths.add(path))
                if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                    engine.createDirectory(volume, path).await()
                    copy(resolver, tree, child, path)
                } else {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child)
                    checkNotNull(resolver.openInputStream(uri)).use { write(path, it) }
                }
            }
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                !cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR))
        }
    }
}

private val home = """<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>My website</title>
<style>body{background:#102940;color:#f4faff;margin:12vh 9%;font:1.15rem/1.6 system-ui}
strong{color:#71e4c9} h1{font-size:clamp(2rem,7vw,4rem);line-height:1.08;max-width:12em}</style>
<strong>WasmDroid / Local site</strong><h1>Your website is running.</h1>
<p>Stop this app and edit index.html in Manage data to make this page yours.</p></html>"""

/** Only copy into a new private volume. Publication rechecks the digest in SQLite. */
internal suspend fun createStarter(
    owner: ServiceSupervisor, starter: Starter, name: String, resolver: ContentResolver, tree: Uri?,
): String = withContext(Dispatchers.IO + NonCancellable) {
    require(tree == null || starter == Starter.Website)
    val volume = "project-" + UUID.randomUUID()
    val id = "app-" + UUID.randomUUID()
    val spec = starter.spec(name, volume)
    val images = JSONArray(owner.images().await())
    require((0 until images.length()).any { starter.accepts(images.getJSONObject(it)) })
    owner.createNewVolume(volume).await()
    try {
        val files = SiteCopy(owner, volume)
        if (tree != null) {
            files.copy(resolver, tree, DocumentsContract.getTreeDocumentId(tree))
        } else if (starter.web) {
            val text = if (starter == Starter.Php) home.replace("index.html", "index.php")
                .replace("Your website is running.", "Hello from PHP <?= PHP_VERSION ?>") else home
            files.write(starter.index, ByteArrayInputStream(text.toByteArray()))
        }
        owner.createProject(id, spec, starter.evidence.digest).await()
        id
    } catch (failure: Exception) {
        // The native volume owner also refuses removal after publication.
        runCatching { owner.removeVolume(volume).await() }
        throw failure
    }
}
