package w2t.local

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import kotlinx.coroutines.*
import org.json.JSONObject
import w2t.save.MediaSaver
import java.io.File
import java.text.DateFormat
import java.util.Date

private const val PAGE = 40

private data class HistoryPage(
    val title: String, val tree: String?, val total: Int, val count: Int, val corrupt: Boolean,
    val rows: List<JSONObject>, val deleted: Set<String>
)

// Stream the operation log. Keep only this page, including any subsequent deletion records.
private fun readHistory(file: File, page: Int): HistoryPage {
    var title = ""
    var tree: String? = null
    var total = 0
    var count = 0
    var corrupt = false
    val rows = mutableListOf<JSONObject>()
    val localTokens = mutableSetOf<String>()
    val deleted = mutableSetOf<String>()
    file.bufferedReader().use { reader ->
        val header = JSONObject(requireNotNull(reader.readLine()))
        title = header.getString("title")
        tree = header.optString("tree").takeIf { it.startsWith("content://") }
        total = header.getInt("total")
        reader.forEachLine { line ->
            val record = runCatching { JSONObject(line) }.getOrNull()
            when {
                record == null -> corrupt = true
                record.has("deletedReceipt") -> {
                    val token = record.optString("deletedReceipt")
                    if (token in localTokens) deleted += token
                }
                record.has("status") -> {
                    if (count / PAGE == page) {
                        rows += record
                        localTokens += record.optString("receipt")
                    }
                    count++
                }
                else -> corrupt = true
            }
        }
    }
    return HistoryPage(title, tree, total, count, corrupt, rows, deleted)
}

private fun outcome(value: String): Int = when (value) {
    "SAVED" -> R.string.history_saved
    "SKIPPED" -> R.string.history_skipped
    "REPLACED" -> R.string.history_replaced
    "REPLACE_REFUSED" -> R.string.history_protected
    "FAILED" -> R.string.history_failed
    "UNSUPPORTED" -> R.string.w_unsupported
    "VERIFIED" -> R.string.history_verified
    "UNDATED" -> R.string.history_undated
    else -> R.string.history_unknown
}

@Composable
internal fun History(back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var logs by remember { mutableStateOf<List<File>?>(null) }
    var index by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(0) }
    var reload by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<JSONObject?>(null) }
    var data by remember { mutableStateOf<HistoryPage?>(null) }
    val list = rememberLazyListState()
    BackHandler { if (!busy) back() }
    LaunchedEffect(Unit) {
        logs = withContext(Dispatchers.IO) {
            Exports.history(context).listFiles()?.filter { it.extension == "jsonl" }?.sortedByDescending { it.name }
        }
        if (logs == null) notice = R.string.w_problem
    }
    val file = logs?.getOrNull(index)
    LaunchedEffect(file, page, reload) {
        data = null
        if (file != null) {
            data = withContext(Dispatchers.IO) { runCatching { readHistory(file, page) }.getOrNull() }
            if (data == null) notice = R.string.w_problem
        }
    }
    fun change(next: Int, position: Int) {
        data = null
        notice = 0
        index = next
        page = position
        scope.launch { list.scrollToItem(0) }
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    ArchiveTopBar(
        navigationIcon = {
            ArchiveNavigationButton(onClick = back, enabled = !busy) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
            }
        },
        title = { Text(tr(R.string.w_history), Modifier.semantics { heading() }) }
    )
    if (notice != 0) {
        val ok = notice == R.string.w_deleted
        Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            shape = MaterialTheme.shapes.large,
            color = if (ok) colors.primaryContainer else colors.errorContainer) {
            Text(tr(notice), Modifier.padding(16.dp), style = type.bodyMedium)
        }
    }
    if (busy || (notice == 0 && data == null && logs?.isEmpty() != true)) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (logs?.isEmpty() == true) {
        Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer) {
                Icon(Icons.Rounded.History, null, Modifier.padding(16.dp).size(48.dp))
            }
            Text(tr(R.string.w_empty), style = type.titleLarge)
        }
    }
    if (file == null) return
    if ((logs?.size ?: 0) > 1) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(modifier = Modifier.weight(1f), onClick = { change(index + 1, 0) }, enabled = !busy && index < (logs?.lastIndex ?: 0)) {
            Text(tr(R.string.history_older), textAlign = TextAlign.Center)
        }
        Text("${index + 1} / ${logs?.size}", style = type.labelLarge, color = colors.onSurfaceVariant)
        TextButton(modifier = Modifier.weight(1f), onClick = { change(index - 1, 0) }, enabled = !busy && index > 0) {
            Text(tr(R.string.history_newer), textAlign = TextAlign.Center)
        }
    }
    val batch = data ?: return
    LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(batch.title, style = type.titleLarge)
                    file.name.substringBefore('-').toLongOrNull()?.let {
                        Text(DateFormat.getDateTimeInstance().format(Date(it)), style = type.bodyMedium)
                    }
                    Text(tr(R.string.history_counts, batch.count, batch.total), style = type.labelLarge)
                    if (batch.corrupt || batch.count != batch.total) {
                        Text(tr(R.string.w_partial), color = colors.error, style = type.titleSmall)
                    }
                    if (batch.count > 0) FilledTonalButton(onClick = {
                        runCatching {
                            val destination = batch.tree?.let {
                                val root = Uri.parse(it)
                                android.provider.DocumentsContract.buildDocumentUriUsingTree(root,
                                    android.provider.DocumentsContract.getTreeDocumentId(root))
                            } ?: android.provider.DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents", "primary:Download/W2T")
                            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(destination,
                                android.provider.DocumentsContract.Document.MIME_TYPE_DIR))
                        }.recoverCatching {
                            if (batch.tree != null) throw it
                            context.startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
                        }.onFailure { notice = R.string.history_open_error }
                    }, colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.surface)) {
                        Icon(Icons.Rounded.Folder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr(R.string.w_folder_open))
                    }
                }
            }
        }
        items(batch.rows) { row ->
            val token = row.optString("receipt")
            val deleted = token in batch.deleted
            val status = row.optString("status")
            val uri = row.optString("uri").takeIf { it.startsWith("content://") }?.let(Uri::parse)
            val failed = status in setOf("FAILED", "REPLACE_REFUSED", "UNSUPPORTED")
            val accent = when {
                failed -> colors.error
                deleted || status == "SKIPPED" -> colors.onSurfaceVariant
                else -> colors.primary
            }
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("\u2068${row.optString("name")}\u2069", style = type.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(when {
                            deleted -> Icons.Rounded.Delete
                            failed || status == "SKIPPED" -> Icons.Rounded.Info
                            else -> Icons.Rounded.CheckCircle
                        }, null, Modifier.size(16.dp), tint = accent)
                        Text(tr(if (deleted) R.string.w_deleted else outcome(status)), style = type.labelLarge, color = accent)
                    }
                    if (row.optString("error") == "PREVIOUS_KEPT") Text(tr(R.string.history_retained), style = type.bodyMedium)
                    if (!deleted && uri != null) {
                        HorizontalDivider(color = colors.outlineVariant)
                        HistoryCheck(R.string.w_bytes, if (row.optBoolean("bytes")) "VERIFIED" else "UNVERIFIED")
                        HistoryCheck(R.string.w_embedded, row.optString("embedded"))
                        HistoryCheck(R.string.w_indexed, row.optString("indexed"))
                        HistoryCheck(R.string.w_gallery, row.optString("gallery"))
                        HorizontalDivider(color = colors.outlineVariant)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            FilledTonalButton(modifier = Modifier.weight(1f), onClick = {
                                runCatching {
                                    val mime = context.contentResolver.getType(uri) ?: "*/*"
                                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                }.onFailure { notice = R.string.history_open_error }
                            }, enabled = !busy) { Text(tr(R.string.w_open), textAlign = TextAlign.Center) }
                            if (token.isNotEmpty() && status in setOf("SAVED", "REPLACED")) {
                                TextButton(modifier = Modifier.weight(1f), onClick = { confirm = row },
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                    enabled = !busy && !batch.corrupt) {
                                    Text(tr(R.string.w_delete), textAlign = TextAlign.Center)
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Row {
                if (page > 0) TextButton(onClick = { change(index, page - 1) }, enabled = !busy) { Text(tr(R.string.history_prev)) }
                if ((page + 1) * PAGE < batch.count) TextButton(onClick = { change(index, page + 1) }, enabled = !busy) { Text(tr(R.string.history_next)) }
            }
        }
    }
    confirm?.let { row ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { Icon(Icons.Rounded.Delete, null, tint = colors.error) },
            title = { Text(tr(R.string.w_delete)) },
            text = { Text(tr(R.string.history_confirm, "\u2068${row.optString("name")}\u2069")) },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr(R.string.w_cancel)) } },
            confirmButton = {
                TextButton(colors = ButtonDefaults.textButtonColors(contentColor = colors.error), onClick = {
                    if (busy) return@TextButton
                    busy = true
                    confirm = null
                    scope.launch {
                        try {
                            notice = withContext(NonCancellable + Dispatchers.IO) {
                                val token = row.getString("receipt")
                                val uri = Uri.parse(row.getString("uri"))
                                if (!MediaSaver.deleteOwned(context, uri, token)) R.string.w_refused
                                else runCatching {
                                    val receipt = JSONObject().put("deletedReceipt", token).put("at", System.currentTimeMillis())
                                    file.appendText(receipt.toString() + "\n")
                                    R.string.w_deleted
                                }.getOrDefault(R.string.history_ledger_error)
                            }
                        } finally {
                            busy = false
                            reload++
                        }
                    }
                }) { Text(tr(R.string.w_delete)) }
            }
        )
    }
}

@Composable
private fun HistoryCheck(label: Int, status: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant)
        Text(tr(outcome(status)), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.End, color = when (status) {
                "VERIFIED" -> colors.primary
                "FAILED" -> colors.error
                else -> colors.onSurfaceVariant
            })
    }
}
