package w2t.cloud

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.TransferState
import com.drdisagree.teledrive.presentation.settings.*
import w2t.drive.Discovery

@Composable
internal fun DrivePanel(session: CloudSession) {
    var prompt by remember { mutableIntStateOf(0) }
    val found = session.found
    var optIn by remember { mutableStateOf(false) }
    var confirmPlain by remember { mutableStateOf(false) }
    var disable by remember { mutableStateOf(false) }
    val status = when {
        session.status != 0 -> tr(session.status) + if (session.errorCode == 0) "" else " · " + tr(R.string.chat_code,session.errorCode)
        found == Discovery.Inaccessible -> tr(R.string.cloud_drive_denied)
        found == Discovery.Ambiguous -> tr(R.string.cloud_drive_ambiguous)
        else -> null
    }
    SettingsGroup(tr(R.string.chat_connected)) {
        if (session.bound != null) {
            add {
                SettingsClickRow(
                    title = tr(if (session.syncingMedia) R.string.backup_syncing else R.string.w_auto),
                    onClick = null,
                    subtitle = if (session.syncingMedia) tr(R.string.backup_file_count,session.verifiedCount,session.totalCount) else status,
                    icon = when {
                        session.syncingMedia -> Icons.Rounded.CloudUpload
                        session.failedMedia -> Icons.Rounded.CloudOff
                        else -> Icons.Rounded.CloudDone
                    }
                )
            }
            add {
                SettingsSwitchRow(tr(R.string.f_protect),session.encryptMedia, { checked ->
                    when {
                        !checked -> disable = true
                        session.bound?.canEncrypt == true -> session.setEncryption(true)
                        else -> prompt = R.string.f_protect
                    }
                }, icon = Icons.Rounded.EnhancedEncryption, enabled = !session.syncingMedia && !session.busy)
            }
            if (session.failedMedia) add {
                SettingsClickRow(tr(R.string.chat_retry),session::retryMedia,tr(R.string.chat_upload_failed))
            }
            add { SettingsClickRow(tr(R.string.cloud_drive_lock),session::lock,icon = Icons.Rounded.Lock,enabled = !session.busy && !session.syncingMedia) }
        } else if (session.busy) {
            add { LinearProgressIndicator(Modifier.fillMaxWidth().padding(20.dp)) }
        } else if (found is Discovery.Found || found == Discovery.Missing) {
            val label = if (found == Discovery.Missing) R.string.cloud_drive_create else R.string.cloud_drive_unlock
            if (found == Discovery.Missing) add {
                SettingsSwitchRow(tr(R.string.f_protect),optIn,{optIn = it})
            }
            val needsKey = if (found is Discovery.Found)
                !found.drive.marker.startsWith("#w2t-v3:") || session.passwordRequired else optIn
            add { SettingsClickRow(tr(label),{
                if (needsKey) prompt = label else confirmPlain = true
            },status) }
            if (status != null) add { SettingsClickRow(tr(R.string.chat_retry),session::discover) }
        } else add { SettingsClickRow(tr(R.string.chat_retry),session::discover,status) }
    }
    if (confirmPlain || disable) com.drdisagree.teledrive.presentation.ActionPage(
        onDismissRequest = { confirmPlain = false; disable = false },
        title = { Text(tr(if (disable) R.string.f_disable else R.string.cloud_drive_create)) },
        text = { Text(tr(if (disable) R.string.f_new_only else R.string.f_plain_notice)) },
        confirmButton = { TextButton(onClick = {
            if (disable) session.setEncryption(false) else session.open(charArrayOf(),found == Discovery.Missing)
            confirmPlain = false
            disable = false
        }) { Text(tr(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = { confirmPlain = false; disable = false }) { Text(tr(android.R.string.cancel)) } }
    )
    if (prompt != 0) SecretPrompt(prompt, { prompt = 0 }) { pass ->
        if (prompt == R.string.f_protect) session.enableEncryption(pass)
        else session.open(pass, prompt == R.string.cloud_drive_create)
        prompt = 0
    }
}

@Composable
private fun LegacyDrivePanel(session: CloudSession, refreshChats: () -> Unit) {
    var prompt by remember { mutableIntStateOf(0) }
    var selecting by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var playing by remember { mutableStateOf<CloudFile?>(null) }
    var choose by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(12) }
    val ready = !session.busy
    val unlocked = session.bound != null
    val discovery = session.found
    val tasks by session.queue.tasks.collectAsStateWithLifecycle(emptyList())
    val snapshot by session.index.files.collectAsStateWithLifecycle()
    val remote = snapshot.orEmpty()
    val running = tasks.firstOrNull { it.state == TransferState.RUNNING }
    if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
    if (running != null) LinearProgressIndicator(
        progress = { running.progress }, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)
    )
    if (session.status != 0) {
        Text(tr(session.status), Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall)
    }
    val title = tr(R.string.cloud_drive_title) + session.driveName.let { if (it.isEmpty()) "" else " · $it" }
    SettingsGroup(title) {
        if (!unlocked) {
            add { SettingsClickRow(tr(R.string.cloud_switch), { selecting = !selecting }, enabled = ready) }
            if (selecting) add {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it.take(32) }, singleLine = true,
                        label = { Text(tr(R.string.cloud_name)) },
                        supportingText = { Text(tr(R.string.cloud_scope)) })
                    TextButton(enabled = ready && (name.isEmpty() || w2t.drive.TdCloudWire.validName(name)),
                        onClick = { session.select(name); selecting = false; name = "" }) {
                        Text(tr(R.string.cloud_drive_find))
                    }
                }
            }
            when (discovery) {
                Discovery.Missing -> add {
                    SettingsClickRow(tr(R.string.cloud_drive_create), { prompt = R.string.cloud_drive_create },
                        enabled = ready)
                }
                is Discovery.Found -> add {
                    SettingsClickRow(tr(R.string.cloud_drive_unlock), { prompt = R.string.cloud_drive_unlock },
                        enabled = ready)
                }
                else -> Unit
            }
            add {
                val reason = when (discovery) {
                    Discovery.Ambiguous -> tr(R.string.cloud_drive_ambiguous)
                    Discovery.Inaccessible -> tr(R.string.cloud_drive_denied)
                    else -> null
                }
                SettingsClickRow(tr(R.string.cloud_drive_find), session::discover, reason, enabled = ready)
            }
        } else {
            add { SettingsClickRow(tr(R.string.cloud_drive_upload), { choose = !choose }, enabled = ready) }
            add { SettingsClickRow(tr(R.string.cloud_drive_refresh), session::refresh, enabled = ready) }
            add { SettingsClickRow(tr(R.string.cloud_drive_lock), session::lock, enabled = ready) }
        }
    }
    if (unlocked) {
        if (choose) {
            val recent by remember { session.files.observeRecent(20) }.collectAsStateWithLifecycle(emptyList())
            SettingsGroup(tr(R.string.cloud_drive_recent)) {
                add(visible = recent.isEmpty()) { SettingsClickRow(tr(R.string.cloud_drive_empty), null) }
                recent.forEach { file ->
                    add { SettingsClickRow(file.name, {
                        choose = false
                        session.transfer(file.id, false)
                    }, enabled = ready) }
                }
            }
        }
        SettingsGroup(tr(R.string.cloud_drive_chats)) {
            add { SettingsClickRow(tr(R.string.cloud_drive_backup), { prompt = R.string.cloud_drive_backup }, enabled = ready) }
            add { SettingsClickRow(tr(R.string.cloud_drive_restore), { prompt = R.string.cloud_drive_restore }, enabled = ready) }
        }
        SettingsGroup(tr(R.string.cloud_drive_files)) {
            add(visible = remote.isEmpty()) { SettingsClickRow(tr(R.string.cloud_drive_no_remote), null) }
            remote.take(limit).forEach { file ->
                add { SettingsClickRow(file.name, { session.transfer(file.label, true) },
                    tr(R.string.cloud_drive_download), enabled = ready, trailing = {
                        if (file.name.substringAfterLast('.').lowercase() in
                            setOf("mp4","mov","mkv","mp3","m4a","ogg","webm","wav","flac","aac","opus")) {
                            TextButton(onClick = { playing = file }) { Text(tr(R.string.cloud_play)) }
                        }
                    }) }
            }
            add(visible = remote.size > limit) { SettingsClickRow(tr(R.string.cloud_drive_more), { limit += 12 }) }
        }
        FolderPanel(session)
        playing?.let { item -> session.bound?.let { drive -> StreamPlayer(drive, item) { playing = null } } }
    }
    if (prompt != 0) {
        SecretPrompt(prompt, { prompt = 0 }) { pass ->
            val action = prompt
            prompt = 0
            when (action) {
                R.string.cloud_drive_create, R.string.cloud_drive_unlock -> session.open(pass, action == R.string.cloud_drive_create)
                else -> session.sync(pass, action == R.string.cloud_drive_restore, refreshChats)
            }
        }
    }
}

@Composable
private fun SecretPrompt(action: Int, dismiss: () -> Unit, accept: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val message = when (action) {
        R.string.cloud_drive_create, R.string.cloud_drive_unlock -> R.string.cloud_drive_confirm_create
        R.string.f_protect -> R.string.f_password_notice
        R.string.cloud_drive_backup -> R.string.cloud_drive_confirm_backup
        R.string.cloud_drive_restore -> R.string.cloud_drive_confirm_restore
        else -> null
    }
    val confirm = action == R.string.f_protect || action == R.string.cloud_drive_create || action == R.string.cloud_drive_backup
    com.drdisagree.teledrive.presentation.ActionPage(
        onDismissRequest = dismiss,
        secure = true,
        title = { Text(tr(action), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                message?.let { Text(tr(it), style = MaterialTheme.typography.bodySmall) }
                for (second in if (confirm) listOf(false, true) else listOf(false)) {
                    OutlinedTextField(
                        value = if (second) repeat else password,
                        onValueChange = { if (second) repeat = it else password = it },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        label = { Text(tr(if (second) R.string.cloud_drive_repeat else R.string.cloud_drive_password)) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { accept(password.toCharArray()); password = ""; repeat = "" },
                enabled = password.length >= 12 && password.isNotBlank() && (!confirm || password == repeat)
            ) { Text(tr(action)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr(android.R.string.cancel)) } }
    )
}
