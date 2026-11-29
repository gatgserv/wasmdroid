package dev.wasmdroid.app.engine

import dev.wasmdroid.engine.EngineStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val SQLITE_RELEASE = "wasmer.io/sqlite/sqlite@0.2.2"
internal const val SQLITE_DIGEST = "sha256:435044351ae60f7fd07ff97c1cac083f1e46d43bd9bc811b249bb376ee328725"
private const val DATABASE = "/data/app.db"
private const val VOLUME_LABEL = "dev.wasmdroid.sqlite.volume"
internal val sqliteVolumeName = Regex("[A-Za-z0-9_-]{1,128}")

internal fun isSqliteImage(image: JSONObject): Boolean =
    image.optString("reference") == SQLITE_RELEASE && image.optString("digest") == SQLITE_DIGEST &&
        installedRunners(image)["sqlite3"].let { it == null || isWasiRunner(it) } &&
        image.optJSONArray("commands")?.let { commands -> (0 until commands.length()).any { commands.optString(it) == "sqlite3" } } == true

internal fun sqliteVolume(spec: JSONObject): String? {
    val volume = spec.optJSONObject("labels")?.optString(VOLUME_LABEL) ?: return null
    if (!sqliteVolumeName.matches(volume) || spec.optString("artifact_ref") != SQLITE_RELEASE ||
        spec.optString("command") != "sqlite3" || spec.optString("network") != "none" ||
        !spec.optBoolean("tty") || !spec.optBoolean("stdin_open") ||
        spec.optBoolean("internet_access") || spec.optBoolean("lan_access") ||
        (spec.optJSONObject("env")?.length() ?: 0) != 0 || (spec.optJSONArray("ports")?.length() ?: 0) != 0) return null
    val args = spec.optJSONArray("args") ?: return null
    val mounts = spec.optJSONArray("mounts") ?: return null
    val mount = mounts.optJSONObject(0) ?: return null
    val source = mount.optJSONObject("source") ?: return null
    return volume.takeIf { args.length() == 1 && args.optString(0) == DATABASE &&
        mounts.length() == 1 && mount.optString("target") == "/data" && !mount.optBoolean("read_only") &&
        source.optString("type") == "volume" && source.optString("source") == volume }
}

internal fun prepareSqliteDatabase(db: EngineStorage, volume: String, newVolume: Boolean): JSONObject {
    require(sqliteVolumeName.matches(volume)) { "Invalid volume name" }
    val images = JSONArray(db.listImages())
    check((0 until images.length()).any { isSqliteImage(images.getJSONObject(it)) }) { "Install the tested SQLite release first" }
    if (newVolume) db.createNewVolume(volume)
    else {
        val records = JSONArray(db.listInstances("local"))
        for (index in 0 until records.length()) {
            val record = records.getJSONObject(index)
            if (record.optString("state") != "dead" && sqliteVolume(record.getJSONObject("spec")) == volume &&
                db.instanceStack(record.getString("id")) == null) return record
        }
    }
    val mount = JSONObject().put("source", JSONObject().put("type", "volume").put("source", volume))
        .put("target", "/data").put("read_only", false)
    val spec = JSONObject().put("artifact_ref", SQLITE_RELEASE).put("command", "sqlite3")
        .put("args", JSONArray().put(DATABASE)).put("mounts", JSONArray().put(mount))
        .put("network", "none").put("tty", true).put("stdin_open", true)
        .put("labels", JSONObject().put(VOLUME_LABEL, volume).put("dev.wasmdroid.ui.name", "SQLite · $volume"))
    return JSONObject(db.createInstance("sqlite-${UUID.randomUUID()}", spec.toString()))
}
