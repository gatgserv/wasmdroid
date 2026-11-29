package dev.wasmdroid.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.wasmdroid.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONArray

@Composable
internal fun OfflineAvailability(
    target: String,
    token: String,
    enabled: Boolean,
    operate: suspend (String, String, String?) -> String,
) {
    key(target, token) {
        OfflineAvailabilityActions(enabled) { repair -> operate(target, token, repair) }
    }
}

@Composable
internal fun StandaloneOfflineAvailability(id: String, version: Long, enabled: Boolean, model: AppModel) {
    key(id, version) {
        var reviewed by remember { mutableStateOf<JSONObject?>(null) }
        OfflineAvailabilityActions(enabled) { repair ->
            val record = if (repair != null) checkNotNull(reviewed) { "Verify the application again" } else {
                model.standaloneOfflineTarget(id).also {
                    check(it.getLong("version") == version && it.getString("state") == "stopped"
                        && it.getJSONObject("target").getString("id") == id) { "Application state changed; review it again" }
                }
            }
            val result = model.offlineAvailability(record.getJSONObject("target").toString(), record.getString("state_token"), repair)
            reviewed = record
            result
        }
    }
}

@Composable
private fun OfflineAvailabilityActions(enabled: Boolean, operate: suspend (String?) -> String) {
    val scope = rememberCoroutineScope()
    val failureMessage = stringResource(R.string.offline_verify_failed)
    var files by remember { mutableStateOf<JSONArray?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun check(repair: Boolean) {
        working = true
        error = null
        scope.launch {
            try {
                files = JSONArray(operate(if (repair) checkNotNull(files).toString() else null))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                files = null
                error = failure.message ?: failureMessage
            } finally {
                working = false
            }
        }
    }
    Column {
        TextButton(enabled = enabled && !working, onClick = { check(false) }) {
            Text(stringResource(R.string.offline_verify))
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        files?.let { result ->
            var repairable = false
            for (index in 0 until result.length()) {
                val file = result.getJSONObject(index)
                val status = file.getString("status")
                val canRepair = file.getBoolean("repairable")
                repairable = repairable || canRepair
                val label = when (status) {
                    "available" -> R.string.offline_file_available
                    "missing" -> R.string.offline_file_missing
                    else -> R.string.offline_file_corrupt
                }
                Text(stringResource(label, file.getString("reference")))
                if (status != "available") {
                    Text(file.getString("digest"), style = MaterialTheme.typography.bodySmall)
                    if (!canRepair) Text(stringResource(R.string.offline_reimport))
                }
            }
            if (repairable) OutlinedButton(enabled = enabled && !working, onClick = { check(true) }) {
                Text(stringResource(R.string.offline_repair))
            }
        }
    }
}
