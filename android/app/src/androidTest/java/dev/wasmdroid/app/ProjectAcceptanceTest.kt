package dev.wasmdroid.app

import android.content.*
import android.os.IBinder
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

/** Run on a dedicated test install. Registry packages are retained for offline reuse. */
class ProjectAcceptanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun withOwner(run: (ServiceSupervisor) -> Unit) {
        val ready = CompletableFuture<ServiceSupervisor>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                ready.complete((binder as EngineService.LocalBinder).engine)
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(context, EngineService::class.java).setAction(EngineService.ACTION_SHORTCUT_BIND)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try { run(ready.get(30, SECONDS)) } finally { context.unbindService(connection) }
    }

    private fun http(port: Int, path: String, put: String? = null): Pair<Int,String> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 5000
            c.readTimeout = 45000
            c.instanceFollowRedirects = false
            if (put != null) {
                c.doOutput = true
                c.requestMethod = "PUT"
                c.setRequestProperty(if (path == "/tasks") "X-WasmDroid-Task" else "X-WasmDroid-Note", "1")
                c.setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
                val bytes = put.toByteArray()
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            return code to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally { c.disconnect() }
    }

    private fun startReviewedGroup(engine: ServiceSupervisor, group: String, timeout: Long) {
        try {
            engine.startStack(group).get(timeout, SECONDS)
        } catch (failure: Exception) {
            val members = JSONArray(engine.stackMembers(group).get(10, SECONDS))
            val errors = (0 until members.length()).map(members::getJSONObject).map { member ->
                val state = JSONObject(engine.inspect(member.getString("instance_id")).get(10, SECONDS))
                val reason = state.optString("last_error").take(260)
                "${member.getString("service")} ${state.getString("state")} ${state.optString("exit_code")} $reason"
            }
            throw AssertionError("Group startup: $errors", failure)
        }
    }

    private fun verifyOpen(engine: ServiceSupervisor, id: String, port: Int, title: String) {
        val app = JSONObject(engine.applicationTarget("group", id).get(15, SECONDS))
        assertTrue(app.getString("name").startsWith(title))
        assertTrue(app.getBoolean("can_open"))
        val target = engine.shortcutOpen(app.getJSONObject("target").toString(), app.getString("state_token")) { true }
        val link = JSONObject(target.get(15, SECONDS))
        assertEquals(port, link.getInt("host_port"))
        assertEquals("/", link.getString("path"))
    }

    @Test fun site() = exercise(Starter.Website)
    @Test fun php() = exercise(Starter.Php)
    @Test fun database() = exercise(Starter.Database)
    @Test fun python() = exercise(Starter.Python)

    private fun exercise(starter: Starter) = withOwner { engine ->
        engine.pull(starter.evidence.reference).get(300, SECONDS)
        val id = runBlocking { createStarter(engine, starter, "Acceptance", context.contentResolver, null) }
        val record = JSONObject(engine.inspect(id).get(15, SECONDS))
        val volume = record.getJSONObject("spec").getJSONArray("mounts").getJSONObject(0)
            .getJSONObject("source").getString("source")
        try {
            assertEquals("created", record.getString("state"))
            val instance = JSONObject(engine.start(id).get(200, SECONDS))
            if (starter.web) {
                val port = instance.getJSONArray("ports").getJSONObject(0).getInt("host_port")
                val (code, body) = http(port, "/")
                assertEquals(200, code)
                assertTrue(body.contains(if (starter == Starter.Php) "Hello from PHP" else "Your website is running"))
                assertFalse(body.contains("<?= PHP_VERSION"))
            } else {
                val generation = JSONObject(engine.terminalSession(id).get(15, SECONDS)).getString("generation")
                val lines = if (starter == Starter.Database) listOf("select 345*7;", ".quit")
                    else listOf("print(345*7)", "exit()")
                lines.forEach { engine.writeStdin(id, generation, (it + "\r").toByteArray()).get(20, SECONDS) }
                val result = JSONObject(engine.waitForExit(id).get(90, SECONDS)).getJSONObject("guest_result")
                assertEquals(0, result.getInt("exit_code"))
                assertTrue(result.getString("stdout").contains("2415"))
            }
        } finally {
            engine.stop(id, 0).get(40, SECONDS)
            engine.remove(id).get(20, SECONDS)
            engine.removeVolume(volume).get(20, SECONDS)
        }
    }

    /** The runner stages the independently built digest-pinned test module in the test APK only. */
    @Test fun privateNotesDatabase() = withOwner { owner ->
        val reference = NotesProject.reference
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val input = object : LocalPackageInput {
            val stream = assets.open("notes-db-test.wasm")
            override fun open() = LocalPackageMetadata("notes-db-test.wasm", 166220L)
            override fun read(buffer: ByteArray) = stream.read(buffer)
            override fun close() = stream.close()
            override fun cancel() = close()
        }
        val op = JSONObject(owner.importPackageInput(input).get(20, SECONDS))
        val key = op.getString("key")
        val generation = op.getString("generation")
        fun frame(expected: String): JSONObject {
            val deadline = SystemClock.elapsedRealtime() + 60000
            while (true) {
                val result = JSONObject(owner.localPackage(key, generation).get(10, SECONDS))
                val status = result.getString("status")
                if (status == expected) return result
                check(status !in setOf("failed", "cancelled") && SystemClock.elapsedRealtime() < deadline) { status }
                Thread.sleep(100)
            }
        }
        val review = frame("awaiting_review").getJSONObject("preview")
        assertEquals(reference, review.getJSONObject("artifact").getString("reference"))
        owner.commitLocalPackage(key, generation, review.getString("token")).get(30, SECONDS)
        frame("installed")
        val images = JSONArray(owner.images().get(15, SECONDS))
        assertTrue((0 until images.length()).map(images::getJSONObject).any(NotesProject::accepts))
        val spec = InstrumentationRegistry.getInstrumentation().context.assets.open("compose.imported.json")
            .bufferedReader().use { it.readText() }
        val groups = mutableMapOf<String,String>()
        fun start(group: String): Pair<Int,String> {
            startReviewedGroup(owner, group, 180)
            val members = JSONArray(owner.stackMembers(group).get(10, SECONDS))
            fun id(role: String) = (0 until members.length()).map(members::getJSONObject)
                .single { it.getString("service") == role }.getString("instance_id")
            assertEquals(0, JSONArray(owner.ports(id("db")).get(10, SECONDS)).length())
            val web = JSONArray(owner.ports(id("web")).get(10, SECONDS)).getJSONObject(0).getInt("host_port")
            assertEquals(200, http(web, "/").first)
            return web to id("db")
        }
        val path = "/v1/notes/main"
        fun await(port: Int, code: Int): Pair<Int,String> {
            val until = SystemClock.elapsedRealtime() + 20000
            while (true) {
                val response = http(port, path)
                if (response.first == code || SystemClock.elapsedRealtime() > until) return response
                Thread.sleep(150)
            }
        }
        try {
            val apps = listOf("first", "second").map { label ->
                val group = "notes-" + UUID.randomUUID()
                val stack = if (label == "first") {
                    val preview = owner.previewStack(group, NotesProject.document).get(20, SECONDS)
                    JSONObject(owner.createReviewedStack(group, GroupStarter.Notes.reviewed(preview)).get(20, SECONDS))
                } else JSONObject(owner.createStack(group, spec).get(20, SECONDS))
                val volume = stack.getJSONObject("plan").getJSONObject("volumes").getJSONObject("data")
                check(!volume.getBoolean("external") && volume.getString("name").startsWith("s-$group-v-"))
                groups[group] = volume.getString("name")
                val pair = start(group)
                if (label == "first") verifyOpen(owner, group, pair.first, "Private notes")
                assertEquals(404, await(pair.first, 404).first)
                assertEquals(200, http(pair.first, path, "$label ✓").first)
                assertEquals(200 to "$label ✓", http(pair.first, path))
                pair
            }
            val (port, db) = apps.first()
            owner.stop(db, 0).get(30, SECONDS)
            assertEquals(503, http(port, path).first)
            owner.start(db).get(100, SECONDS)
            assertEquals(200 to "first ✓", await(port, 200))
            assertEquals(200 to "second ✓", http(apps.last().first, path))
        } finally {
            for ((group, volume) in groups) {
                owner.stopStack(group).get(60, SECONDS)
                val version = JSONObject(owner.inspectStack(group).get(10, SECONDS)).getLong("version")
                owner.removeStack(group, version.toULong()).get(20, SECONDS)
                owner.removeVolume(volume).get(20, SECONDS)
            }
        }
    }

    @Test fun sqliteChangesAndDailyBackup() = withOwner { engine ->
        val starter = Starter.Database
        engine.pull(starter.evidence.reference).get(200, SECONDS)
        val id = runBlocking { createStarter(engine, starter, "Database test", context.contentResolver, null) }
        val record = JSONObject(engine.inspect(id).get(15, SECONDS))
        val volume = checkNotNull(sqliteVolume(record.getJSONObject("spec")))
        val volumes = JSONArray(engine.volumes().get(15, SECONDS))
        val metadata = (0 until volumes.length()).map(volumes::getJSONObject).single { it.getString("name") == volume }
        val plan = BackupPlan(UUID.randomUUID().toString(), volume, metadata.getLong("created_at_ms"), true)
        fun query(sql: String): String {
            engine.start(id).get(180, SECONDS)
            val generation = JSONObject(engine.terminalSession(id).get(15, SECONDS)).getString("generation")
            listOf(sql, ".quit").forEach {
                engine.writeStdin(id, generation, (it + "\r").toByteArray()).get(15, SECONDS)
            }
            val guest = JSONObject(engine.waitForExit(id).get(60, SECONDS)).getJSONObject("guest_result")
            assertEquals(0, guest.getInt("exit_code"))
            return guest.getString("stdout")
        }
        try {
            query("CREATE TABLE entry(note TEXT); INSERT INTO entry VALUES('first');")
            val browse = JSONObject().put("op", "browse").put("table", "entry")
            fun edit(request: JSONObject) = JSONObject(engine.editVolumeFile(volume, "app.db", request.toString()).get(30, SECONDS))
            val old = edit(browse)
            val update = JSONObject().put("op", "update").put("table", "entry").put("offset", 0)
                .put("expected", old.getString("digest")).put("row", 1).put("column", "note").put("value", "second")
            edit(update)
            check(runCatching { edit(update) }.isFailure)
            assertTrue(query("SELECT note FROM entry;").contains("second"))
            VolumeBackups.schedule(context, plan)
            // A charging job may start while another run for this plan is still draining.
            runBlocking {
                List(2) { async { VolumeBackups.snapshot(context, engine, plan) } }.awaitAll()
            }
            assertTrue(plan.file(context).length() > 0)
            val copy = "backup-" + UUID.randomUUID()
            plan.file(context).inputStream().use { input ->
                runBlocking { restoreStream(context, engine, input, copy, 64L * 1024 * 1024) }
            }
            try {
                val restored = JSONObject(engine.editVolumeFile(copy, "app.db", browse.toString()).get(30, SECONDS))
                assertEquals("second", restored.getJSONArray("rows").getJSONObject(0)
                    .getJSONArray("cells").getJSONObject(0).getString("value"))
            } finally { engine.removeVolume(copy).get(30, SECONDS) }
        } finally {
            VolumeBackups.forget(context, plan)
            engine.stop(id, 0).get(40, SECONDS)
            engine.remove(id).get(20, SECONDS)
            engine.removeVolume(volume).get(20, SECONDS)
        }
    }

    @Test fun switchAndRestorePackage() = withOwner { engine ->
        val reference = "wasmer.io/wasmer/static-web-server@1.1.0"
        fun download(ref: String) = JSONObject(engine.pull(ref).get(200, SECONDS)).getJSONObject("root")
        val old = download(reference)
        val newer = download(Starter.Website.evidence.reference)
        val initial = ServiceRelease.parse(old)
        val target = ServiceRelease.parse(newer)
        val candidate = ServiceRelease.optional(engine.latestServiceRelease(reference).get(60, SECONDS))
        assertNotNull(candidate)
        val command = installedCommands(old).first { it in installedCommands(newer) }
        val volume = "update-" + UUID.randomUUID()
        engine.createNewVolume(volume).get(15, SECONDS)
        val id = "release-" + UUID.randomUUID()
        var created = false
        try {
            val spec = JSONObject(Starter.Website.spec("Switch test", volume))
                .put("artifact_ref", reference).put("command", command)
            engine.create(id, spec.toString()).get(15, SECONDS)
            created = true
            val seed = JSONObject().put("op", "save").put("text", "payload")
            engine.editVolumeFile(volume, "index.html", seed.toString()).get(15, SECONDS)
            val review = engine.serviceTools(id).get(15, SECONDS)
            engine.switchServiceRelease(review, initial, target, false).get(90, SECONDS)
            val updated = engine.serviceTools(id).get(15, SECONDS)
            assertNotEquals(review.identity, updated.identity)
            assertEquals(initial, ServiceRelease.optional(updated.previous))
            engine.switchServiceRelease(updated, target, initial, true).get(90, SECONDS)
            val after = JSONObject(engine.inspect(id).get(15, SECONDS))
            assertEquals(reference, after.getJSONObject("spec").getString("artifact_ref"))
            assertEquals("created", after.getString("state"))
            val marker = engine.editVolumeFile(volume, "index.html", """{"op":"read"}""").get(15, SECONDS)
            assertEquals("payload", JSONObject(marker).getString("text"))
        } finally {
            if (created) engine.remove(id).get(20, SECONDS)
            engine.removeVolume(volume).get(20, SECONDS)
        }
    }

    @Test fun pythonSqliteCapability() = withOwner { engine ->
        val reference = Starter.Python.evidence.reference
        engine.pull(reference).get(200, SECONDS)
        val id = "sqlite-probe-" + UUID.randomUUID()
        val script = """
            import sqlite3
            db = sqlite3.connect(':memory:')
            print(db.execute('select 99').fetchone()[0], flush=True)
        """.trimIndent()
        val spec = JSONObject().put("artifact_ref", reference).put("command", "python")
            .put("args", JSONArray(listOf("-c", script))).put("network", "none")
        engine.create(id, spec.toString()).get(20, SECONDS)
        try {
            engine.start(id).get(180, SECONDS)
            val guest = JSONObject(engine.waitForExit(id).get(60, SECONDS)).getJSONObject("guest_result")
            assertEquals(guest.optString("stderr").takeLast(400), 0, guest.getInt("exit_code"))
            assertEquals("99", guest.getString("stdout").trim())
        } finally {
            engine.stop(id, 0).get(30, SECONDS)
            engine.remove(id).get(20, SECONDS)
        }
    }

    @Test fun privateSqliteTasks() = tasks(false)
    @Test fun privateSqliteWebView() = tasks(true)

    private fun tasks(checkWebView: Boolean) = withOwner { engine ->
        engine.pull(Starter.Python.evidence.reference).get(200, SECONDS)
        val id = "board-" + UUID.randomUUID()
        val document = runBlocking { GroupStarter.Tasks.document(context) }
        val preview = engine.previewStack(id, document).get(30, SECONDS)
        val group = JSONObject(engine.createReviewedStack(id, GroupStarter.Tasks.reviewed(preview)).get(30, SECONDS))
        val volume = group.getJSONObject("plan").getJSONObject("volumes").getJSONObject("data").getString("name")
        val members = JSONArray(engine.stackMembers(id).get(15, SECONDS))
        fun member(role: String) = (0 until members.length()).map(members::getJSONObject)
            .single { it.getString("service") == role }.getString("instance_id")
        val db = member("db")
        val web = member("web")
        fun output(worker: String): String {
            val raw = engine.logs(worker, "{}").get(10, SECONDS) ?: return ""
            val rows = JSONObject(raw).getJSONArray("records")
            return (0 until rows.length()).joinToString("") {
                android.util.Base64.decode(rows.getJSONObject(it).getString("data_base64"), 0).decodeToString()
            }.takeLast(500)
        }
        try {
            startReviewedGroup(engine, id, 260)
            assertEquals(0, JSONArray(engine.ports(db).get(15, SECONDS)).length())
            val port = JSONArray(engine.ports(web).get(15, SECONDS)).getJSONObject(0).getInt("host_port")
            verifyOpen(engine, id, port, "Task board")
            fun list(): JSONArray {
                val deadline = SystemClock.elapsedRealtime() + 30000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val result = runCatching { http(port, "/tasks") }.getOrNull()
                    if (result?.first == 200) return JSONArray(result.second)
                    Thread.sleep(250)
                }
                error("Private SQL service not ready")
            }
            assertEquals(0, list().length())
            // An idle speculative WebView connection must not block a real request.
            java.net.Socket("127.0.0.1", port).use {
                val started = SystemClock.elapsedRealtime()
                assertTrue(http(port, "/").second.contains("<title>Task board</title>"))
                assertTrue("An idle peer stalled HTTP", SystemClock.elapsedRealtime() - started < 4500)
            }
            fun change(op: String, key: Long = 1, title: String = "") = http(port, "/tasks",
                JSONObject().put("op", op).put("id", key).put("title", title).toString())
            assertEquals(422, change("add", title = " ").first)
            val title = "George's list ✓"
            assertEquals(200, change("add", title = title).first)
            val row = list().getJSONArray(0)
            assertEquals(title, row.getString(1))
            val key = row.getLong(0)
            if (checkWebView) {
                try {
                    StoreNavigationTest().board("Task board · ${id.takeLast(6)}", title)
                } catch (failure: Throwable) {
                    throw AssertionError("Database completion flag: ${list().getJSONArray(0).getInt(2)}", failure)
                }
                assertEquals(1, list().getJSONArray(0).getInt(2))
            } else assertEquals(200, change("check", key).first)
            engine.stop(db, 0).get(40, SECONDS)
            assertEquals(503, http(port, "/tasks").first)
            engine.start(db).get(160, SECONDS)
            val restored = list().getJSONArray(0)
            assertEquals(title, restored.getString(1))
            assertEquals(1, restored.getInt(2))
            assertEquals(200, change("uncheck", key).first)
            assertEquals(0, list().getJSONArray(0).getInt(2))
            assertEquals(200, change("delete", key).first)
            assertEquals(0, list().length())
        } catch (failure: Throwable) {
            throw AssertionError("Task workers: ${output(db)} / ${output(web)}", failure)
        } finally {
            engine.stopStack(id).get(60, SECONDS)
            val version = JSONObject(engine.inspectStack(id).get(15, SECONDS)).getLong("version")
            engine.removeStack(id, version.toULong()).get(20, SECONDS)
            engine.removeVolume(volume).get(20, SECONDS)
        }
    }
}
