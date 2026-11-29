package dev.wasmdroid.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.wasmdroid.app.R
import dev.wasmdroid.app.engine.isSqliteImage
import dev.wasmdroid.app.engine.sqliteVolumeName
import org.json.JSONObject

@Composable
internal fun SqliteDatabaseButton(imageJson: String, state: AppState, model: AppModel) {
    if (!remember(imageJson) { isSqliteImage(JSONObject(imageJson)) }) return
    var show by rememberSaveable { mutableStateOf(false) }
    val enabled = state.connected && state.runtimeAvailable && "open-sqlite" !in state.busy &&
        imageJson in state.images
    OutlinedButton(enabled = enabled, onClick = { show = true }) {
        Text(stringResource(R.string.sqlite_open_database))
    }
    if (!show) return
    val volumes = remember(state.volumes) { state.volumes.map { JSONObject(it).getString("name") }.sorted() }
    var create by rememberSaveable { mutableStateOf(volumes.isEmpty()) }
    var existing by rememberSaveable { mutableStateOf(volumes.firstOrNull().orEmpty()) }
    var newName by rememberSaveable { mutableStateOf(if ("sqlite-data" in volumes) "" else "sqlite-data") }
    var expanded by remember { mutableStateOf(false) }
    val name = if (create) newName else existing
    val valid = if (create) sqliteVolumeName.matches(name) && name !in volumes else name in volumes
    val context = LocalContext.current
    val open = {
        if (enabled && valid) model.openSqliteDatabase(name, create)
        show = false
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { open() }
    AlertDialog(onDismissRequest = { show = false }, title = { Text(stringResource(R.string.sqlite_open_database)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sqlite_volume_hint))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = create, onClick = { create = true }, label = { Text(stringResource(R.string.sqlite_new_volume)) })
                    FilterChip(selected = !create, enabled = volumes.isNotEmpty(), onClick = { create = false },
                        label = { Text(stringResource(R.string.sqlite_existing_volume)) })
                }
                if (create) OutlinedTextField(value = newName, onValueChange = { newName = it.take(128) },
                    label = { Text(stringResource(R.string.sqlite_volume_name)) }, singleLine = true,
                    supportingText = { Text(stringResource(R.string.sqlite_name_hint)) },
                    isError = newName.isNotEmpty() && !valid)
                else Box {
                    OutlinedButton(onClick = { expanded = true }) { Text(existing) }
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        volumes.forEach { volume -> DropdownMenuItem(text = { Text(volume) },
                            onClick = { existing = volume; expanded = false }) }
                    }
                }
            }
        }, confirmButton = {
            Button(enabled = enabled && valid, onClick = {
                if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else open()
            }) { Text(stringResource(R.string.open)) }
        }, dismissButton = { TextButton(onClick = { show = false }) { Text(stringResource(R.string.cancel)) } })
}
