package dev.wasmdroid.app

import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class DataToolsTest {
    @Test fun leafNamesCannotSelectAnAncestorOrAnotherDirectory() {
        assertTrue(validLeaf("page 1.php"))
        listOf("", " ", ".", "..", "a/b", "a\\b", "abc:def", "a\n", "x".repeat(256)).forEach {
            assertFalse(validLeaf(it))
        }
    }

    @Test fun backupIdentityRejectsReplacedOrRenamedVolume() {
        val plan = BackupPlan(UUID.randomUUID().toString(), "data", 42, true)
        val record = JSONObject().put("name", "data").put("created_at_ms", 42)
        assertTrue(plan.matches(record))
        assertFalse(plan.matches(record.put("created_at_ms", 43)))
        assertFalse(plan.matches(record.put("created_at_ms", 42).put("name", "copy")))
    }

    @Test fun portableProjectsMapVolumesAndDropPrivateAndAutomaticSettings() {
        val input = JSONObject(Starter.Website.spec("Site", "home"))
        input.put("start_on_boot", true).put("restart_policy", "always").put("internet_access", true).put("lan_access", true)
            .put("env", JSONObject().put("SITE_PRIVATE", "omitted-value"))
            .put("args", JSONArray().put("omitted-argument"))
        input.getJSONObject("labels").put("private", "omitted-label")
        input.getJSONArray("ports").getJSONObject(0).put("host_port", 8123)
        val project = PortableProject.fromService(input, Starter.Website.evidence.digest, false)
        assertFalse(project.header.contains("omitted-"))
        assertFalse(project.header.contains("home"))
        assertEquals(listOf("slot-0"), project.slots)
        val restored = JSONObject(project.restored(mapOf("slot-0" to "project-copy")))
        assertEquals(listOf("project-copy"), mountedVolumes(restored))
        assertEquals(0, restored.getJSONArray("ports").getJSONObject(0).getInt("host_port"))
        assertFalse(restored.optBoolean("internet_access"))
        assertFalse(restored.optBoolean("lan_access"))
        assertFalse(restored.getBoolean("start_on_boot"))
        assertEquals("no", restored.getString("restart_policy"))
        assertTrue(project.arguments.isEmpty())
        assertEquals(listOf("omitted-argument"), PortableProject.fromService(input, project.digest, true).arguments)
    }

    @Test fun databaseAndPhpPreserveOnlyTheirFixedSettings() {
        for (starter in listOf(Starter.Website, Starter.Python)) {
            val spec = JSONObject(starter.spec("Starter", "project-test"))
            assertTrue(fixedProjectArguments(spec))
            val defaults = PortableProject.fromService(spec, starter.evidence.digest, false)
            assertEquals(spec.getJSONArray("args").toString(), defaults.spec.getJSONArray("args").toString())
        }
        val db = JSONObject(Starter.Database.spec("Database", "first"))
        val portable = PortableProject.fromService(db, Starter.Database.evidence.digest, false)
        assertEquals("project-new", sqliteVolume(JSONObject(portable.restored(mapOf("slot-0" to "project-new")))))
        val php = JSONObject(Starter.Php.spec("PHP", "source"))
        php.getJSONObject("env").put("EXTRA", "not copied")
        val env = PortableProject.fromService(php, Starter.Php.evidence.digest, false).spec.getJSONObject("env")
        assertEquals(2, env.length())
        assertEquals("/public/index.php", env.getString("SCRIPT_FILENAME"))
        assertFalse(env.has("EXTRA"))
    }

    @Test fun importRequiresAnExactPackageAndValidSlotOrder() {
        val starter = Starter.Python
        val project = PortableProject.fromService(JSONObject(starter.spec("Python", "new")), starter.evidence.digest, true)
        val image = JSONObject().put("reference", starter.evidence.reference).put("digest", starter.evidence.digest)
        assertTrue(project.installed(listOf(image.toString())))
        assertFalse(project.installed(listOf(image.put("digest", "changed").toString())))
        assertTrue(runCatching { PortableProject.parse(project.header.replace("slot-0", "client-data")) }.isFailure)
        assertTrue(runCatching { project.restored(emptyMap()) }.isFailure)
    }

    @Test fun zipReviewValidatesFirstEntryAndHeaderBudget() {
        val starter = Starter.Python
        val project = PortableProject.fromService(JSONObject(starter.spec("Python", "vol")), starter.evidence.digest, true)
        fun review(name: String, text: String): PortableProject {
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            return ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { PortableProject.readHeader(it) }
        }
        assertEquals(project.header, review("wasmdroid-project.json", project.header).header)
        assertTrue(runCatching { review("other", project.header) }.isFailure)
        assertTrue(runCatching { review("wasmdroid-project.json", project.header + " ".repeat(131072)) }.isFailure)
    }
}
