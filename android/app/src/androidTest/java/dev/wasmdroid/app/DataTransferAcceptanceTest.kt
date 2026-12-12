package dev.wasmdroid.app

import android.content.*
import android.net.Uri
import android.os.IBinder
import androidx.test.platform.app.InstrumentationRegistry
import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

/** Registry and runtime required. File URI points only to a unique test-owned
 * cache document. This case does not assert that the system picker succeeded. */
class DataTransferAcceptanceTest {
    @Test fun portableWebsiteRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = CompletableFuture<ServiceSupervisor>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                owner.complete((binder as EngineService.LocalBinder).engine)
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(context, EngineService::class.java).setAction(EngineService.ACTION_SHORTCUT_BIND)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        val document = File.createTempFile("wd-test-", ".zip", context.cacheDir)
        try {
            val engine = owner.get(30, SECONDS)
            val ids = mutableListOf<String>()
            fun inspect(id: String) = JSONObject(engine.inspect(id).get(30, SECONDS))
            fun volume(row: JSONObject) = mountedVolumes(row.getJSONObject("spec")).single()
            fun edit(name: String, request: JSONObject) = JSONObject(
                engine.editVolumeFile(name, "index.html", request.toString()).get(30, SECONDS)
            )
            val read = JSONObject().put("op", "read")
            val marker = "A page ${UUID.randomUUID()}"
            val starter = Starter.Website
            try {
                engine.pull(starter.evidence.reference).get(300, SECONDS)
                val original = runBlocking { createStarter(engine, starter, "Data test", context.contentResolver, null) }
                ids.add(original)
                val source = inspect(original)
                val from = volume(source)
                val digest = edit(from, read).getString("digest")
                val save = JSONObject().put("op", "save").put("text", marker).put("expected", digest)
                edit(from, save)
                assertTrue(runCatching { edit(from, save) }.isFailure)
                val project = PortableProject.fromService(source.getJSONObject("spec"), starter.evidence.digest, true)
                val uri = Uri.fromFile(document)
                runBlocking { project.export(context, engine, source, uri) }
                assertTrue(document.length() > 0)
                val imported = runBlocking { project.importProject(context, engine, uri) }
                ids.add(imported)
                val copy = inspect(imported)
                val to = volume(copy)
                assertNotEquals(from, to)
                assertEquals("created", copy.getString("state"))
                assertEquals(marker, edit(to, read).getString("text"))
                assertEquals(marker, edit(from, read).getString("text"))
            } finally {
                for (id in ids.asReversed()) {
                    val owned = volume(inspect(id))
                    engine.remove(id).get(30, SECONDS)
                    engine.removeVolume(owned).get(30, SECONDS)
                }
            }
        } finally {
            document.delete()
            context.unbindService(connection)
        }
    }
}
