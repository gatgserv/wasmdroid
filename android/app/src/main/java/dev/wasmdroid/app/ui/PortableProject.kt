package dev.wasmdroid.app.ui

import android.content.Context
import android.net.Uri
import dev.wasmdroid.app.engine.ServiceSupervisor
import dev.wasmdroid.app.engine.availableTransferBytes
import dev.wasmdroid.app.engine.sqliteVolume
import dev.wasmdroid.engine.DataTransferControl
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val PROJECT_HEADER = "wasmdroid-project.json"
private const val MAX_HEADER = 128 * 1024
private const val MAX_PROJECT = 1024L * 1024 * 1024
internal fun fixedProjectArguments(spec: JSONObject): Boolean {
    if (sqliteVolume(spec) != null) return true
    val starter = listOf(Starter.Website, Starter.Python).find {
        it.evidence.reference == spec.optString("artifact_ref") && it.command == spec.optString("command")
    } ?: return false
    val fixed = JSONObject(starter.spec("Starter", "project-reference")).getJSONArray("args")
    return spec.optJSONArray("args")?.toString() == fixed.toString()
}

private const val SQLITE_LABEL = "dev.wasmdroid.sqlite.volume"

// This manifest contains slot names instead of local mount authority.
// Rebuild the spec from an allowlist even for a hand-crafted import.
internal class PortableProject private constructor(
    val header: String, val reference: String, val digest: String,
    val spec: JSONObject, val slots: List<String>,
) {
    val command = spec.getString("command")
    val arguments: List<String> get() = spec.getJSONArray("args").let { a -> List(a.length()) { a.getString(it) } }
    fun installed(images: List<String>) = images.any {
        val image = JSONObject(it)
        image.optString("reference") == reference && image.optString("digest") == digest
    }

    fun restored(names: Map<String, String>): String {
        require(names.keys == slots.toSet() && names.values.distinct().size == slots.size)
        val mapped = remap(spec, names)
        return ServiceConfigurationDraft.fromSpecification(mapped.toString()).specification()
    }

    companion object {
        private fun remap(spec: JSONObject, names: Map<String, String>): JSONObject {
            val result = JSONObject(spec.toString())
            val mounts = result.getJSONArray("mounts")
            repeat(mounts.length()) { i ->
                val source = mounts.getJSONObject(i).getJSONObject("source")
                check(source.getString("type") == "volume")
                source.put("source", names.getValue(source.getString("source")))
            }
            sqliteVolume(spec)?.let { result.getJSONObject("labels").put(SQLITE_LABEL, names.getValue(it)) }
            return result
        }

        private fun portable(spec: JSONObject, keepArgs: Boolean): JSONObject {
            val draft = ServiceConfigurationDraft.fromSpecification(spec.toString())
            val reference = spec.get("artifact_ref") as String
            val base = JSONObject().put("artifact_ref", reference)
            val sql = sqliteVolume(spec)
            // Construct a clean base instead of forwarding arbitrary root fields and labels.
            val safe = ServiceConfigurationDraft.fromSpecification(base.put("command", draft.command).toString())
                .copy(name = draft.name, arguments = if (keepArgs || fixedProjectArguments(spec)) draft.arguments else emptyList(),
                    workingDirectory = draft.workingDirectory, mounts = draft.mounts,
                    ports = draft.ports.map { it.copy(phone = "0", startup = false) },
                    network = draft.network, tty = draft.tty, stdinOpen = draft.stdinOpen,
                    timeoutSeconds = draft.timeoutSeconds)
            val result = JSONObject(safe.specification())
            val env = spec.optJSONObject("env")
            if (draft.command == "php" && env != null && env.optString("SCRIPT_FILENAME") == "/public/index.php" &&
                env.optString("DOCUMENT_ROOT") == "/public") {
                result.put("env", JSONObject().put("SCRIPT_FILENAME", "/public/index.php").put("DOCUMENT_ROOT", "/public"))
            }
            if (sql != null) result.getJSONObject("labels").put(SQLITE_LABEL, sql)
            if (draft.ports.any { it.web }) result.getJSONObject("labels").put("dev.wasmdroid.web.path", "/")
            return result
        }

        fun fromService(spec: JSONObject, digest: String, keepArgs: Boolean): PortableProject {
            val slots = mountedVolumes(spec).mapIndexed { i, name -> name to "slot-$i" }.toMap()
            val scrubbed = remap(portable(spec, keepArgs), slots)
            val header = JSONObject().put("format", "wasmdroid.project").put("version", 1)
                .put("digest", digest).put("spec", scrubbed).toString()
            return parse(header)
        }

        fun parse(header: String): PortableProject {
            val manifest = ServiceConfigurationDraft.document(header)
            require(manifest.get("format") == "wasmdroid.project" && manifest.get("version") == 1)
            val digest = manifest.get("digest") as String
            require(Regex("sha256:[a-f0-9]{64}").matches(digest))
            val spec = portable(manifest.getJSONObject("spec"), true)
            val slots = mountedVolumes(spec)
            require(slots == List(slots.size) { "slot-$it" })
            return PortableProject(header, spec.getString("artifact_ref"), digest, spec, slots)
        }

        fun readHeader(stream: ZipInputStream): PortableProject {
            require(stream.nextEntry?.name == PROJECT_HEADER)
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                require(bytes.size() + n <= MAX_HEADER)
                bytes.write(buffer, 0, n)
            }
            return parse(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true))
        }
    }

    suspend fun export(context: Context, engine: ServiceSupervisor, row: JSONObject, uri: Uri) = withContext(Dispatchers.IO) {
        engine.beginDataOperation(row.getString("id")).await().use { lease ->
            val current = JSONObject(lease.record)
            val currentSpec = current.getJSONObject("spec")
            check(current.getLong("version") == row.getLong("version") && currentSpec.toString() == row.getJSONObject("spec").toString())
            val volumes = mountedVolumes(currentSpec)
            check(volumes.size == slots.size)
            val output = checkNotNull(context.contentResolver.openOutputStream(uri, "wt"))
            ZipOutputStream(output.buffered()).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry(PROJECT_HEADER))
                zip.write(header.toByteArray())
                zip.closeEntry()
                var remaining = MAX_PROJECT
                DataTransferControl().use { control ->
                    volumes.forEachIndexed { index, name ->
                        zip.putNextEntry(ZipEntry("${slots[index]}.tar.gz"))
                        engine.beginBackup(name, control).await().use { reader ->
                            while (true) {
                                ensureActive()
                                val chunk = reader.read(65536u)
                                if (chunk.isEmpty()) break
                                remaining -= chunk.size
                                require(remaining >= 0)
                                zip.write(chunk)
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
        }
    }

    suspend fun importProject(context: Context, engine: ServiceSupervisor, uri: Uri) = withContext(Dispatchers.IO) {
        val restored = mutableMapOf<String, String>()
        check(installed(AppModel.array(JSONArray(engine.images().await()))))
        val id = "app-${UUID.randomUUID()}"
        var created = false
        try {
            ZipInputStream(checkNotNull(context.contentResolver.openInputStream(uri)).buffered()).use { zip ->
                check(readHeader(zip).header == header)
                var remaining = MAX_PROJECT
                for (slot in slots) {
                    check(zip.nextEntry?.name == "$slot.tar.gz")
                    val name = "project-${UUID.randomUUID()}"
                    remaining -= restoreStream(context, engine, zip, name, remaining)
                    restored[slot] = name
                    zip.closeEntry()
                }
                check(zip.nextEntry == null)
            }
            ensureActive()
            withContext(NonCancellable) {
                engine.createProject(id, this@PortableProject.restored(restored), digest).await()
                created = true
                id
            }
        } finally {
            if (!created) withContext(NonCancellable) {
                restored.values.forEach { name -> runCatching { engine.removeVolume(name).await() } }
            }
        }
    }
}

internal suspend fun restoreStream(
    context: Context, engine: ServiceSupervisor, input: InputStream, newName: String, limit: Long,
): Long {
    fun budget() = context.filesDir.availableTransferBytes().coerceAtMost(limit).also { require(it > 0) }.toULong()
    val initial = budget()
    var total = 0L
    DataTransferControl().use { control ->
        engine.beginRestore(newName, initial, initial, control).await().use { restore ->
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit)
                restore.write(buffer.copyOf(count))
            }
            currentCoroutineContext().ensureActive()
            check(JSONObject(restore.commit(budget())).getString("volume") == newName)
        }
    }
    return total
}
