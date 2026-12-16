package dev.wasmdroid.app

import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StarterTest {
    @Test fun matchingRequiresBothReferenceAndDistribution() {
        val sqlite = Starter.Database.evidence
        val row = RegistrySearchRow(sqlite.reference, "{}", digest = sqlite.digest)
        val local = JSONObject().put("reference", sqlite.reference).put("digest", sqlite.digest).toString()
        assertTrue(row.matchesInstalled(local))
        assertFalse(row.copy(reference = "other").matchesInstalled(local))
        assertFalse(row.copy(digest = null).matchesInstalled(local))
        assertFalse(row.copy(digest = "sha256:" + "f".repeat(64)).matchesInstalled(local))
    }

    @Test fun setupPinsTheCommandRunnerAndDoesNotInventVerification() {
        for (starter in Starter.entries) {
            val evidence = starter.evidence
            val runner = if (starter == Starter.Php) WCGI_RUNNER else WASI_RUNNER
            val labels = JSONObject()
            val image = JSONObject().put("reference", evidence.reference).put("digest", evidence.digest)
                .put("commands", JSONArray().put(starter.command)).put("labels", labels)
            fun select(value: String) {
                labels.put("dev.wasmdroid.command-runners", JSONObject().put(starter.command, value).toString())
            }
            select(runner)
            assertTrue(starter.accepts(image))
            select("other")
            assertFalse(starter.accepts(image))
            select(runner)
            assertFalse(starter.accepts(image.put("digest", "changed")))
            assertFalse(starter.accepts(image.put("digest", evidence.digest).put("commands", JSONArray())))
        }
    }

    @Test fun privateSetupUsesOneVolumeAndNoAmbientPermissions() {
        Starter.entries.forEach { starter ->
            val spec = JSONObject(starter.spec("My app", "project-1"))
            assertFalse(spec.optBoolean("internet_access"))
            assertFalse(spec.optBoolean("lan_access"))
            assertFalse(spec.getBoolean("start_on_boot"))
            assertEquals("no", spec.getString("restart_policy"))
            val mounts = spec.getJSONArray("mounts")
            assertEquals(1, mounts.length())
            assertEquals(starter.web, mounts.getJSONObject(0).getBoolean("read_only"))
            val ports = spec.getJSONArray("ports")
            assertEquals(if (starter.web) 1 else 0, ports.length())
            if (starter.web) {
                assertEquals(0, ports.getJSONObject(0).getInt("host_port"))
                assertEquals("8080", spec.getJSONObject("labels").getString("dev.wasmdroid.web.port"))
            } else assertEquals("none", spec.getString("network"))
            if (starter == Starter.Database) assertEquals("project-1", sqliteVolume(spec))
            if (starter == Starter.Python) assertTrue(isPythonConsole(spec))
            if (starter == Starter.Php) assertEquals("/public/index.php", spec.getJSONObject("env").getString("SCRIPT_FILENAME"))
        }
    }

    @Test fun folderImportPreservesHierarchyAndRefusesAmbiguousPaths() {
        assertEquals("images/icon.png", siteChild("images", "icon.png"))
        for (name in listOf("", "..", ".", "../file", "folder/file", "a\\b", "a:b", "a\u0000b", "x".repeat(513))) {
            assertThrows(IllegalArgumentException::class.java) { siteChild("", name) }
        }
        assertThrows(IllegalArgumentException::class.java) { siteChild("a/".repeat(12), "x") }
    }
}
