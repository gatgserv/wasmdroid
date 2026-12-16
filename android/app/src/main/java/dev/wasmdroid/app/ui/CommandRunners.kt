package dev.wasmdroid.app.ui

import dev.wasmdroid.app.engine.WCGI_RUNNER
import org.json.JSONArray
import org.json.JSONObject

internal fun commandSpec(reference: String, command: String, runner: String?): JSONObject {
    val spec = JSONObject().put("artifact_ref", reference).put("command", command)
        .put("args", JSONArray()).put("env", JSONObject()).put("mounts", JSONArray())
        .put("ports", JSONArray()).put("network", "loopback")
    if (runner == WCGI_RUNNER) {
        spec.getJSONArray("ports").put(JSONObject().put("instance_port", 8080).put("host_port", 0).put("protocol", "tcp"))
        spec.put("labels", JSONObject().put("dev.wasmdroid.web.port", "8080").put("dev.wasmdroid.web.path", "/"))
    }
    return spec
}
