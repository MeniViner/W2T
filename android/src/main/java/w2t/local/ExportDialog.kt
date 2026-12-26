package w2t.local
import com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import com.drdisagree.teledrive.R
import w2t.save.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
private fun Toggle(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked, null)
        Text(tr(label), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ExportSection(label: Int) {
    HorizontalDivider(Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
    Text(tr(label), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun ExportDialog(vm: ChatSession, s: Snapshot, selected: Set<Int>, hidden: Int, close: () -> Unit) {
    val c = LocalContext.current
    var tree by remember { mutableStateOf<Uri?>(null) }
    var bySender by remember { mutableStateOf(false) }
    var byType by remember { mutableStateOf(false) }
    var stamp by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf(false) }
    var policy by remember { mutableStateOf(DuplicatePolicy.SKIP) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        tree = uri
        runCatching { c.contentResolver.takePersistableUriPermission(uri,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    var extras by remember { mutableStateOf(emptySet<Int>()) }
    var showExtras by remember { mutableStateOf(false) }
    val media by produceState<List<ExportItem>?>(null,selected) {
        value = withContext(Dispatchers.IO) {
            val preparer = ArchiveMediaPreparer(c.applicationContext)
            selected.sorted().mapNotNull { i ->
                val index = s.links.linked[i] ?: return@mapNotNull null
                val row = s.messages[i]
                val date = s.resolvedOccurrenceDate(index, i) { att ->
                    preparer.inspectCaptureMillis(s.media[att], s.exportName(att), s.zone, row.epochMillis)
                }
                ExportItem(s.media[index], date, row.sender, s.exportName(index))
            }
        }
    }
    val items = remember(media,transcript,extras) {
        media.orEmpty() + extras.map { ExportItem(s.media[it],null,null,s.exportName(it)) } +
            if (transcript) listOf(ExportItem(s.transcript,null,null)) else emptyList()
    }
    if (showExtras) {
        GlassAlertDialog(onDismissRequest = { showExtras = false }, title = { Text(tr(R.string.w_extra)) },
            text = {
                val indices = remember { s.links.unlinked.toList() }
                androidx.compose.foundation.lazy.LazyColumn {
                    item { Text(tr(R.string.w_manual)) }
                    items(indices.size) { pos ->
                        val id = indices[pos]
                        Row(Modifier.fillMaxWidth().heightIn(min = androidx.compose.ui.unit.Dp(48f)).clickable {
                            extras = if (id in extras) extras - id else extras + id
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(id in extras,null)
                            Text("\u2068${s.paths[id]}\u2069")
                        }
                    }
                }
            },confirmButton = { TextButton(onClick = { showExtras = false }) { Text(tr(R.string.w_done)) } })
        return
    }
    GlassAlertDialog(onDismissRequest = close, title = { Text(tr(R.string.w_destination) + " · ${items.size}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text("${tr(R.string.w_selected)} ${selected.size} · ${tr(R.string.w_hidden)} $hidden",
                        Modifier.padding(12.dp), style = MaterialTheme.typography.labelLarge)
                }
                if (media==null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    val skipped = selected.size - media.orEmpty().size
                    val undated = items.count { it.date == null }
                    if (skipped > 0) Text(tr(R.string.cp_blocked, skipped),style=MaterialTheme.typography.bodySmall)
                    if (undated > 0) Text(tr(R.string.cp_undated,undated),color=MaterialTheme.colorScheme.error,
                        style=MaterialTheme.typography.bodySmall)
                    if (items.isEmpty()) Text(tr(R.string.cp_tip),style=MaterialTheme.typography.bodyMedium)
                }
                ExportSection(R.string.cp_location)
                if (android.os.Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    TextButton(onClick = { notify.launch(android.Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text(tr(R.string.w_notify))
                    }
                }
                if (hidden > 0) Text(tr(R.string.w_warning),style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { tree = null }) { Text(tr(R.string.w_downloads) + if (tree == null) " ✓" else "") }
                TextButton(onClick = { picker.launch(null) }) { Text(tree?.lastPathSegment ?: tr(R.string.w_folder)) }
                ExportSection(R.string.cp_organization)
                Toggle(R.string.w_sender,bySender) { bySender = it }
                Toggle(R.string.w_type,byType) { byType = it }
                Toggle(R.string.w_stamp,stamp) { stamp = it }
                if (s.links.unlinked.isNotEmpty()) TextButton(onClick = { showExtras = true }) {
                    Text(tr(R.string.w_extra) + " · " + extras.size)
                }
                Toggle(R.string.w_transcript,transcript) { transcript = it }
                ExportSection(R.string.cp_duplicates)
                Column(Modifier.selectableGroup()) {
                    listOf(DuplicatePolicy.SKIP to R.string.w_skip, DuplicatePolicy.KEEP_BOTH to R.string.w_both,
                        DuplicatePolicy.SAFE_REPLACE to R.string.w_replace).forEach { (value, label) ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(policy == value, role = Role.RadioButton, onClick = { policy = value }),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            RadioButton(policy == value, null)
                            Text(tr(label), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },dismissButton = { TextButton(onClick = close) { Text(tr(R.string.w_cancel)) } },
        confirmButton = {
            Button(enabled = media != null && items.isNotEmpty(),onClick = {
                val folder = if (stamp) LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) else null
                val opts = SaveOptions(groupBySender = bySender, groupByType = byType,
                    timestampFolder = folder, duplicate = policy, zoneId = s.zone, folder = s.title,
                    conversationId = s.conversationId,
                    combineVisuals = c.getSharedPreferences("chat.import", 0).getBoolean("combineVisuals", true))
                runCatching { Exports.start(c, ExportBatch(items,tree,opts,s.title, source = s, conversationId = s.conversationId)) }.onFailure { vm.error = true }
                close()
            }) { Text(tr(R.string.w_go)) }
        })
}
