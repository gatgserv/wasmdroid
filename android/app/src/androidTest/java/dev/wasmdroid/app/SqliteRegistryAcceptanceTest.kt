package dev.wasmdroid.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wasmdroid.app.engine.EngineService
import dev.wasmdroid.app.engine.ServiceSupervisor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(AndroidJUnit4::class)
class SqliteRegistryAcceptanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun installFromRegistry() {
        assumeTrue(selectedPhase() == "install")
        checkAcceptancePackage(PackageManager.PERMISSION_GRANTED)
        withSupervisor { engine ->
            val graph = JSONObject(engine.pull(REFERENCE).get(180, SECONDS))
            checkArtifact(graph.getJSONObject("root"))
        }
    }

    @Test fun executeWithoutInternetPermission() {
        assumeTrue(selectedPhase() == "offline")
        checkAcceptancePackage(PackageManager.PERMISSION_DENIED)
        withSupervisor { engine ->
            val images = JSONArray(engine.images().get(20, SECONDS))
            checkArtifact((0 until images.length()).map(images::getJSONObject)
                .single { it.getString("reference") == REFERENCE })
            runSqlite(engine, ":memory:", "SELECT 1;", "1")

            // Two independent workers must see the same committed database.
            val volume = "sqlite-" + UUID.randomUUID()
            engine.createVolume(volume).get(20, SECONDS)
            try {
                runSqlite(engine, "/data/probe.db", "CREATE TABLE probe(n); INSERT INTO probe VALUES(42);", "", volume)
                runSqlite(engine, "/data/probe.db", "SELECT n FROM probe;", "42", volume)
            } finally {
                engine.removeVolume(volume).get(20, SECONDS)
            }
        }
    }

    private fun checkAcceptancePackage(expectedPermission: Int) {
        assertEquals("ro.atgserv.wasmdroid.sqliteacceptance", context.packageName)
        assertEquals(expectedPermission, context.checkSelfPermission(Manifest.permission.INTERNET))
    }

    private fun selectedPhase() = InstrumentationRegistry.getArguments().getString("wasmdroidSqlitePhase")

    private fun checkArtifact(artifact: JSONObject) {
        assertEquals(REFERENCE, artifact.getString("reference"))
        assertEquals("sha256:$DIGEST", artifact.getString("digest"))
        assertEquals(3_575_511L, artifact.getLong("size_bytes"))
        val blob = File(context.filesDir, "engine/store/blobs/sha256/$DIGEST")
        val header = ByteArray(8)
        DataInputStream(blob.inputStream()).use { it.readFully(header) }
        assertArrayEquals(byteArrayOf(0) + "webc002".toByteArray(Charsets.US_ASCII), header)
    }

    private fun runSqlite(engine: ServiceSupervisor, database: String, sql: String, expected: String, volume: String? = null) {
        val id = "sqlite-" + UUID.randomUUID()
        val spec = JSONObject().put("artifact_ref", REFERENCE).put("command", "sqlite3")
            .put("args", JSONArray().put(database).put(sql)).put("network", "none")
        if (volume != null) {
            val source = JSONObject().put("type", "volume").put("source", volume)
            spec.put("mounts", JSONArray().put(JSONObject().put("source", source)
                .put("target", "/data").put("read_only", false)))
        }
        engine.create(id, spec.toString()).get(30, SECONDS)
        try {
            engine.start(id).get(120, SECONDS)
            val result = JSONObject(engine.waitForExit(id).get(60, SECONDS)).getJSONObject("guest_result")
            assertEquals(result.toString(), 0, result.getInt("exit_code"))
            assertEquals(result.toString(), expected, result.getString("stdout").trimEnd('\r', '\n'))
        } finally {
            engine.stop(id, 0).get(30, SECONDS)
            engine.remove(id).get(30, SECONDS)
        }
    }

    private fun withSupervisor(block: (ServiceSupervisor) -> Unit) {
        val ready = CompletableFuture<ServiceSupervisor>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                ready.complete((binder as EngineService.LocalBinder).engine)
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(context, EngineService::class.java).setAction(EngineService.ACTION_SHORTCUT_BIND)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            block(ready.get(30, SECONDS))
        } finally {
            context.unbindService(connection)
        }
    }

    private companion object {
        const val REFERENCE = "wasmer.io/sqlite/sqlite@0.2.2"
        const val DIGEST = "435044351ae60f7fd07ff97c1cac083f1e46d43bd9bc811b249bb376ee328725"
    }
}
