package dev.wasmdroid.app

import android.content.*
import android.os.IBinder
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import kotlinx.coroutines.runBlocking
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
                c.setRequestProperty("X-WasmDroid-Note", "1")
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
        val reference = "local.wasmdroid/sha256/7afb85df182a15bae892c375ae23f642e425e5b818d677513964a27a05a7bb5a"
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
        val spec = InstrumentationRegistry.getInstrumentation().context.assets.open("compose.imported.json")
            .bufferedReader().use { it.readText() }
        val groups = mutableMapOf<String,String>()
        fun start(group: String): Pair<Int,String> {
            owner.startStack(group).get(180, SECONDS)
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
                val stack = JSONObject(owner.createStack(group, spec).get(20, SECONDS))
                val volume = stack.getJSONObject("plan").getJSONObject("volumes").getJSONObject("data")
                check(!volume.getBoolean("external") && volume.getString("name").startsWith("s-$group-v-"))
                groups[group] = volume.getString("name")
                val pair = start(group)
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
}
