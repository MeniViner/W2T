package w2t.cloud

import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.ConfirmDialog
import com.drdisagree.teledrive.presentation.settings.*

@Composable
internal fun FolderPanel(session: CloudSession) {
    val bound = session.bound ?: return
    val monitor = session.folders
    val configured by monitor.current.collectAsStateWithLifecycle()
    val status by monitor.status.collectAsStateWithLifecycle()
    val count by monitor.done.collectAsStateWithLifecycle()
    val pending by monitor.preview.collectAsStateWithLifecycle()
    val busy = status == ScanState.BUSY
    var options by remember(bound, configured) {
        mutableStateOf(configured ?: FolderRules("", bound.drive.account, bound.drive.chatId, enabled = true))
    }
    var exclusions by remember(bound, configured) { mutableStateOf(options.exclusions.joinToString(", ")) }
    var expanded by remember(bound) { mutableStateOf(false) }
    var remove by remember(bound) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && session.bound === bound) options = options.copy(treeUri = uri.toString())
    }
    val location = remember(options.treeUri) {
        runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(options.treeUri)).substringAfter(':') }.getOrNull()
    }
    SettingsGroup(tr(R.string.folder_heading)) {
        add {
            SettingsClickRow(tr(R.string.folder_settings), { expanded = !expanded },
                subtitle = when (status) {
                    ScanState.BUSY -> tr(R.string.folder_busy, count)
                    ScanState.COMPLETE -> tr(R.string.folder_done, count)
                    ScanState.REVIEW -> tr(R.string.folder_review)
                    ScanState.WAITING -> tr(R.string.folder_waiting)
                    ScanState.IDLE -> if (configured == null) tr(R.string.folder_off) else location
                }, icon = Icons.Filled.Folder)
        }
        add(visible = busy) {
            SettingsClickRow(tr(R.string.folder_cancel), monitor::cancel, icon = Icons.Filled.Stop)
        }
        add(visible = expanded && !busy && configured == null) {
            SettingsClickRow(tr(R.string.folder_pick), { picker.launch(null) },
                subtitle = location, icon = Icons.Filled.CreateNewFolder)
        }
        add(visible = expanded && !busy && location != null) {
            SettingsSwitchRow(tr(R.string.folder_hourly), options.intervalMinutes > 0,
                { options = options.copy(intervalMinutes = if (it) 60 else 0) },
                subtitle = tr(R.string.folder_scope), icon = Icons.Filled.Schedule)
        }
        add(visible = expanded && !busy && location != null) {
            SettingsSwitchRow(tr(R.string.folder_wifi), options.wifiOnly,
                { options = options.copy(wifiOnly = it) }, icon = Icons.Filled.Wifi)
        }
        add(visible = expanded && !busy && location != null) {
            SettingsSwitchRow(tr(R.string.folder_metered), options.allowMetered,
                { options = options.copy(allowMetered = it) }, icon = Icons.Filled.DataUsage)
        }
        add(visible = expanded && !busy && location != null) {
            SettingsSwitchRow(tr(R.string.folder_charging), options.chargingOnly,
                { options = options.copy(chargingOnly = it) }, icon = Icons.Filled.BatteryChargingFull)
        }
        add(visible = expanded && !busy && location != null) {
            SettingsSwitchRow(tr(R.string.folder_small), options.maxBytes != Long.MAX_VALUE,
                { options = options.copy(maxBytes = if (it) 100L * 1024 * 1024 else Long.MAX_VALUE) },
                icon = Icons.Filled.Storage)
        }
        add(visible = expanded && !busy && location != null) {
            OutlinedTextField(exclusions, { exclusions = it.take(240) },
                Modifier.fillMaxWidth().padding(12.dp), label = { Text(tr(R.string.folder_exclude)) },
                placeholder = { Text(tr(R.string.folder_example)) })
        }
        add(visible = expanded && !busy && location != null) {
            SettingsClickRow(tr(R.string.folder_preview), {
                monitor.inspect(options.copy(exclusions = exclusions.split(',').map { it.trim() }
                    .filter { it.isNotBlank() }.toSet()))
            }, subtitle = tr(R.string.folder_limit), icon = Icons.Filled.Backup)
        }
        add(visible = expanded && !busy && configured != null) {
            SettingsClickRow(tr(R.string.folder_remove), { remove = true }, icon = Icons.Filled.RemoveCircleOutline)
        }
    }
    pending?.let { preview ->
        val size = Formatter.formatFileSize(LocalContext.current, preview.entries.sumOf { it.size })
        val schedule = tr(if (preview.rules.intervalMinutes > 0) R.string.folder_recurring else R.string.folder_once)
        ConfirmDialog(
            title = tr(R.string.folder_preview),
            message = tr(R.string.folder_confirm, preview.entries.size, size, preview.skipped, schedule),
            confirmLabel = tr(R.string.folder_run), onConfirm = monitor::confirm,
            onDismiss = { monitor.preview.value = null }
        )
    }
    if (remove) ConfirmDialog(tr(R.string.folder_remove), tr(R.string.folder_remove_info),
        tr(R.string.folder_remove), { remove = false; monitor.forget() }, { remove = false })
}
