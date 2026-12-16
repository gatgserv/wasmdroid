package dev.wasmdroid.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wasmdroid.app.engine.EngineService
import dev.wasmdroid.app.engine.ServiceSupervisor
import dev.wasmdroid.app.ui.AppState
import dev.wasmdroid.app.ui.downloadedPackageServiceSpec
import dev.wasmdroid.engine.DataTransferControl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(AndroidJUnit4::class)
class WcgiPhpAcceptanceTest {
    @Test fun servesBundledPhpAndHandlesFormPost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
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
            val owner = ready.get(30, SECONDS)
            val ref = "wasmer.io/wasmer-examples/php-wcgi-starter@0.2.3"
            val image = JSONObject(owner.pull(ref).get(240, SECONDS)).getJSONObject("root")
            assertEquals("sha256:40f3307aaea37adf56bc6eaf1d77bb212f4b5fcf094f19c0a9ad4505fd959b25", image.getString("digest"))
            val images = JSONArray(owner.images().get(20, SECONDS))
            val installed = (0 until images.length()).map(images::getJSONObject).single { it.getString("reference") == ref }.toString()
            val state = AppState(connected = true, runtimeAvailable = true, images = listOf(installed))
            val spec = JSONObject(requireNotNull(downloadedPackageServiceSpec(state, installed)))
            assertEquals("php", spec.getString("command"))
            assertEquals(8080, spec.getJSONArray("ports").getJSONObject(0).getInt("instance_port"))
            serve(owner, spec) { base ->
                val response = request(base, null)
                assertEquals(response.body, 200, response.status)
                assertEquals("Hello 👋, from Wasmer Edge!", response.body.trim())
            }

            val volume = "wcgi-" + UUID.randomUUID()
            owner.createNewVolume(volume).get(20, SECONDS)
            try {
                val script = """<?php
                    header("Content-Type: text/plain");
                    header("X-WasmDroid: php");
                    if (${'$'}_SERVER['REQUEST_METHOD'] === 'POST') { http_response_code(201); }
                    echo ${'$'}_SERVER['REQUEST_METHOD'], '|', ${'$'}_GET['q'], '|', ${'$'}_POST['value'] ?? '';
                """.trimIndent().toByteArray()
                DataTransferControl().use { control ->
                    owner.beginImport(volume, "index.php", false, script.size.toULong(), 65536uL, control).get(20, SECONDS).use {
                        it.write(script)
                        assertEquals(script.size.toULong(), it.commit())
                    }
                }
                spec.put("mounts", JSONArray().put(JSONObject().put("target","/fixture").put("read_only",true)
                    .put("source",JSONObject().put("type","volume").put("source",volume))))
                spec.put("env", JSONObject().put("SCRIPT_FILENAME","/fixture/index.php").put("DOCUMENT_ROOT","/fixture"))
                serve(owner, spec) { base ->
                    val get = request(base + "?q=one", null)
                    assertEquals(get.body, 200, get.status)
                    assertEquals("GET|one|", get.body)
                    val post = request(base + "?q=two", "value=offline+PHP")
                    assertEquals(post.body, 201, post.status)
                    assertEquals("php", post.marker)
                    assertEquals("POST|two|offline PHP", post.body)
                }
            } finally { owner.removeVolume(volume).get(20, SECONDS) }
        } finally { context.unbindService(connection) }
    }

    private fun serve(owner: ServiceSupervisor, spec: JSONObject, check: (String) -> Unit) {
        val id = "wcgi-" + UUID.randomUUID()
        owner.create(id, spec.toString()).get(20, SECONDS)
        try {
            val started = JSONObject(owner.start(id).get(180, SECONDS))
            val port = started.getJSONArray("ports").getJSONObject(0).getInt("host_port")
            check("http://127.0.0.1:$port/")
        } finally {
            owner.stop(id, 0).get(40, SECONDS)
            owner.remove(id).get(20, SECONDS)
        }
    }
    private data class Response(val status: Int, val marker: String?, val body: String)
    private fun request(address: String, body: String?): Response {
        val connection = URL(address).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 10000
            connection.readTimeout = 60000
            connection.instanceFollowRedirects = false
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            Response(code, connection.getHeaderField("X-WasmDroid"), stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally { connection.disconnect() }
    }
}
