package dev.wasmdroid.app.engine

import org.json.JSONObject

internal const val WASI_RUNNER = "https://webc.org/runner/wasi"
internal const val WCGI_RUNNER = "https://webc.org/runner/wcgi"

private const val INVALID_METADATA = "invalid runner metadata"

internal fun commandRunnerMap(value: JSONObject?): Map<String, String?> =
    value?.keys()?.asSequence()?.associateWith { value.opt(it) as? String }.orEmpty()

internal fun installedRunners(image: JSONObject): Map<String, String?> {
    val raw = image.optJSONObject("labels")?.opt("dev.wasmdroid.command-runners") ?: return emptyMap()
    val parsed = (raw as? String)?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (parsed != null && parsed.keys().asSequence().all { parsed.isNull(it) || parsed.opt(it) is String }) {
        return commandRunnerMap(parsed)
    }
    val names = image.optJSONArray("commands") ?: return emptyMap()
    return (0 until names.length()).associate { names.optString(it) to INVALID_METADATA }
}

internal fun isWasiRunner(runner: String?) = runner == WASI_RUNNER || runner?.startsWith("$WASI_RUNNER/") == true

internal fun selectableRunner(runner: String?) = runner == null || isWasiRunner(runner) || runner == WCGI_RUNNER

internal fun installedCommands(image: JSONObject): List<String> {
    val runners = installedRunners(image)
    val names = image.getJSONArray("commands")
    return (0 until names.length()).map(names::getString).filter { selectableRunner(runners[it]) }
}

internal fun runnerDescription(runner: String?) = when {
    runner == null -> "Runner unknown"
    isWasiRunner(runner) -> "WASI"
    runner == WCGI_RUNNER -> "WCGI"
    runner == INVALID_METADATA -> "Invalid installed runner metadata"
    else -> "Unsupported runner"
}
