package dev.wasmdroid.app.engine

import org.json.JSONObject

internal data class ServiceRelease(val reference: String, val digest: String) {
    fun json(): JSONObject = JSONObject().put("reference", reference).put("digest", digest)

    companion object {
        fun parse(image: JSONObject) = ServiceRelease(image.getString("reference"), image.getString("digest"))
        fun optional(raw: String) = if (raw == "null") null else parse(JSONObject(raw))
    }
}

internal data class ServiceToolsReview(
    val id: String,
    val identity: String,
    val version: Long,
    val token: String,
    val previous: String,
    val alarm: ServiceAlarm?,
    val active: Boolean,
) {
    fun switchRequest(current: ServiceRelease, target: ServiceRelease, rollback: Boolean): String =
        JSONObject().put("identity", identity).put("version", version)
            .put("current", current.json()).put("target", target.json())
            .put("rollback", rollback).toString()

    override fun toString() = "ServiceToolsReview(private)"
}
