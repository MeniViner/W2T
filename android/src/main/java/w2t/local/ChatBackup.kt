package w2t.local

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog
import com.drdisagree.teledrive.presentation.navigation.LocalOpenAccount
import kotlinx.coroutines.*
import w2t.archive.requiredObjects

internal enum class BackupRemedy { NONE, ACCOUNT, RETRY_CHAT, RECHECK_ARCHIVE }

internal fun backupRemedy(state: Int, connected: Boolean, waitingForNetwork: Boolean): BackupRemedy =
    when {
        state in setOf(R.string.backup_ready, R.string.st_synced, R.string.w_connecting, R.string.rc2_preparing,
            R.string.rc2_uploading, R.string.rc2_verifying, R.string.w_queued) -> BackupRemedy.NONE
        !connected -> BackupRemedy.ACCOUNT
        waitingForNetwork -> BackupRemedy.NONE
        state == R.string.chat_upload_failed || state == R.string.rc2_readback_limited -> BackupRemedy.RETRY_CHAT
        state == R.string.cloud_drive_recovery_partial -> BackupRemedy.RECHECK_ARCHIVE
        else -> BackupRemedy.NONE
    }

@Composable
private fun stateOfBackup(vm: ChatSession, id: String): Int {
    // SharedPreferences receipts can change without a new CloudSession instance.
    return key(vm.statusRevision) { vm.cloud.backupStatus(id) }
}

@Composable
internal fun ChatStatusAction(vm: ChatSession, record: Record, show: () -> Unit) {
    val state = stateOfBackup(vm, record.conversationId)
    val error = state in setOf(R.string.chat_upload_failed, R.string.rc2_readback_limited,
        R.string.cloud_drive_recovery_partial, R.string.cloud_drive_ambiguous, R.string.cloud_drive_denied)
    val icon = when (state) {
        R.string.backup_ready, R.string.st_synced -> Icons.Rounded.CloudDone
        R.string.google_media_saved -> Icons.Rounded.CloudQueue
        R.string.rc2_preparing -> Icons.Rounded.HourglassTop
        R.string.rc2_uploading, R.string.backup_syncing -> Icons.Rounded.CloudUpload
        R.string.rc2_verifying -> Icons.AutoMirrored.Rounded.FactCheck
        R.string.w_queued -> Icons.Rounded.Schedule
        R.string.backup_waiting -> if (vm.cloud.waitingForNetwork) Icons.Rounded.WifiOff else Icons.Rounded.CloudOff
        R.string.w_local -> Icons.Rounded.PhoneAndroid
        R.string.cloud_drive_unlock -> Icons.Rounded.Lock
        R.string.w_connecting -> Icons.Rounded.Sync
        R.string.chat_upload_failed -> Icons.Rounded.ErrorOutline
        else -> Icons.Rounded.WarningAmber
    }
    val color = when {
        error -> MaterialTheme.colorScheme.error
        state == R.string.backup_ready || state == R.string.st_synced || vm.cloud.currentUpload == record.conversationId ->
            MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(onClick = show, modifier = Modifier.size(48.dp)) {
        Icon(icon, tr(state), modifier = Modifier.size(16.dp), tint = color)
    }
}

internal data class Coverage(
    val messages: Int, val files: Int, val objects: Int, val omissions: Int,
    val unlinked: Int, val ambiguous: Int, val excluded: Int, val unsupported: Int,
    val missingCount: Int, val missingNames: List<String>
)

private val omitted = Regex(
    """(?:<Media omitted>|<המדיה לא נכללה>|מדיה לא נכללה|(?:image|video|audio|sticker|GIF|document|Contact card) omitted)""",
    RegexOption.IGNORE_CASE
)

/** Supplied slots, distinct archive objects, omissions and cloud failures have different meanings. */
internal suspend fun coverage(snapshot: Snapshot, record: Record, missingDigests: Set<String>): Coverage {
    val context = currentCoroutineContext()
    val names = linkedSetOf<String>()
    val occurrences = snapshot.archivalOccurrences.groupBy { it.attachment }
    for (i in snapshot.media.indices) {
        val slot = snapshot.positions.getOrNull(i) ?: i
        context.ensureActive()
        if (snapshot.archivalDigest(i) in missingDigests || occurrences[slot].orEmpty().any { it.archival in missingDigests })
            names.add(snapshot.exportName(i))
    }
    val omittedRows = snapshot.messages.count {
        context.ensureActive()
        omitted.matches(it.text.trim())
    }
    with(snapshot.links) {
        return Coverage(snapshot.messages.size, snapshot.media.size, requiredObjects(record.meta).size,
            omittedRows + missing.size, unlinked.size, ambiguous.size, excluded.size, unsupported.size,
            missingDigests.size, names.toList())
    }
}

@Composable
internal fun ChatBackupDialog(vm: ChatSession, record: Record, dismiss: () -> Unit) {
    val account = LocalOpenAccount.current
    val cloud = vm.cloud
    val id = record.conversationId
    val state = stateOfBackup(vm, id)
    val action = backupRemedy(state, cloud.bound != null, cloud.waitingForNetwork)
    var reload by remember(record) { mutableIntStateOf(0) }
    val detail by produceState<Result<Coverage>?>(null, record, vm.statusRevision, cloud.revision, reload) {
        value = null
        value = try {
            withContext(Dispatchers.IO) {
                val prefs = vm.app.getSharedPreferences("media-sync", 0)
                val scope = vm.library.owner(record)
                check(vm.library.isVisible(record))
                val snapshot = vm.library.open(record)
                val missing = prefs.getStringSet("missing/$scope/$id", null).orEmpty()
                Result.success(coverage(snapshot, record, missing)).also { check(vm.library.isVisible(record)) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    GlassAlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr(R.string.st_backup)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(record.title, style = MaterialTheme.typography.titleMedium)
                @Composable fun statusRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                            Text(text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                statusRow(if (state == R.string.backup_ready || state == R.string.st_synced) Icons.Rounded.CloudDone else Icons.Rounded.CloudQueue, tr(state))
                val summary = detail?.getOrNull()
                when {
                    detail == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    summary == null -> ArchiveError(tr(R.string.w_problem), tr(R.string.chat_retry)) { reload++ }
                    else -> {
                        val synced = Library.googleReceipt(vm.app.getSharedPreferences("media-sync", 0), id) != null
                        statusRow(Icons.Rounded.ChatBubbleOutline, tr(R.string.w_messages) + " · " + summary.messages)
                        if (synced && state != R.string.st_synced && state != R.string.google_media_saved)
                            statusRow(Icons.Rounded.DoneAll, tr(R.string.st_synced))
                        statusRow(Icons.Rounded.FolderOpen, tr(R.string.cp_files, summary.files))
                        if (state == R.string.backup_ready && summary.objects > 0)
                            statusRow(Icons.Rounded.Verified, tr(R.string.f_cloud_verified, summary.objects))
                        if (cloud.currentUpload == id && cloud.totalCount > 0) {
                            val fraction = cloud.verifiedCount.toFloat() / cloud.totalCount
                            Text(tr(R.string.backup_file_count, cloud.verifiedCount, cloud.totalCount))
                            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                        if (summary.omissions > 0) statusRow(Icons.Rounded.WarningAmber, tr(R.string.f_source_missing, summary.omissions))
                        if (summary.unlinked > 0) statusRow(Icons.Rounded.Info, tr(R.string.f_unlinked, summary.unlinked))
                        if (summary.ambiguous > 0) statusRow(Icons.Rounded.Info, tr(R.string.f_ambiguous, summary.ambiguous))
                        if (summary.excluded > 0) statusRow(Icons.Rounded.Info, tr(R.string.f_excluded, summary.excluded))
                        if (summary.unsupported > 0) statusRow(Icons.Rounded.Info, tr(R.string.f_unsupported, summary.unsupported))
                        if (summary.missingCount > 0) {
                            Text(tr(R.string.f_cloud_missing, summary.missingCount), color = MaterialTheme.colorScheme.error)
                            if (summary.missingNames.isNotEmpty()) Text(summary.missingNames.joinToString("\n", limit = 8) { "\u2068$it\u2069" })
                        }
                    }
                }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (action != BackupRemedy.NONE) OutlinedButton(onClick = {
                    dismiss()
                    when (action) {
                        BackupRemedy.NONE -> Unit
                        BackupRemedy.ACCOUNT -> account()
                        BackupRemedy.RETRY_CHAT -> vm.retry(record)
                        BackupRemedy.RECHECK_ARCHIVE -> cloud.retryMedia()
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(tr(if (action == BackupRemedy.ACCOUNT) R.string.f_account else R.string.chat_retry))
                }
                Button(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text(tr(R.string.w_done)) }
            }
        }
    )
}
