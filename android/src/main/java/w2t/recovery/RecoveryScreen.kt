package w2t.recovery

import android.app.Activity
import android.content.Intent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
fun RecoveryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val work = remember { RecoveryWork(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val counter = remember { MutableStateFlow(0L) }
    val progress by counter.collectAsState()
    var job by remember { mutableStateOf<Job?>(null) }
    var ready by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf<Preview?>(null) }
    var merged by remember { mutableStateOf(false) }
    var notice by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    var committing by remember { mutableStateOf(false) }
    val busy = job != null || picking
    BackHandler { if (!busy) onBack() }

    LaunchedEffect(work) {
        try {
            withContext(Dispatchers.IO) { work.start() }
            ready = true
        } catch (_: Exception) {
            notice = R.string.recovery_error
        }
    }

    DisposableEffect(work) {
        val window = (context as? Activity)?.window
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = window?.attributes?.flags?.and(flag) == flag
        window?.addFlags(flag)
        onDispose {
            if (!alreadySecure) window?.clearFlags(flag)
            password = ""
            repeat = ""
            val active = job
            if (!committing) active?.cancel()
            CoroutineScope(Dispatchers.IO).launch {
                active?.join()
                work.close()
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        picking = false
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && ready && job == null && password.length >= 12) {
            val secret = password.toCharArray()
            password = ""
            repeat = ""
            counter.value = 0
            notice = 0
            job = scope.launch {
                try {
                    val preview = runInterruptible(Dispatchers.IO) {
                        val update: (Long) -> Unit = { counter.value = it }
                        if (restore) work.preview(uri, secret, update)
                        else {
                            work.backup(uri, secret, update)
                            null
                        }
                    }
                    plan = preview
                    if (!restore) notice = R.string.recovery_verified
                } catch (cancelled: CancellationException) {
                    notice = R.string.recovery_stopped
                    throw cancelled
                } catch (_: Exception) {
                    notice = if (restore) R.string.recovery_error else R.string.recovery_write_error
                } finally {
                    secret.fill('\u0000')
                    job = null
                }
            }
        }
    }

    val preview = plan
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val scroll = rememberLazyListState()
    LaunchedEffect(notice, preview, busy) {
        if (notice != 0 || preview != null || job != null) scroll.scrollToItem(0)
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = !busy, onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
            }
            Text(tr(R.string.recovery_title), Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
                style = type.headlineSmall)
        }
        LazyColumn(state = scroll, modifier = Modifier.widthIn(max = 640.dp).fillMaxSize().imePadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp)) {
            val message = notice
            if (message != 0) item {
                val success = message in setOf(R.string.recovery_verified, R.string.recovery_added, R.string.recovery_undone)
                Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    shape = MaterialTheme.shapes.large,
                    color = if (success) colors.primaryContainer else colors.errorContainer) {
                    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(if (success) Icons.Rounded.CheckCircle else Icons.Rounded.Info, null)
                        Text(tr(message), style = type.bodyLarge)
                    }
                }
            }
            if (job != null) {
                item {
                    Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(if (committing) tr(if (merged) R.string.recovery_undo else R.string.recovery_merge)
                            else tr(R.string.recovery_progress, progress / 1024), style = type.titleMedium)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (!committing) OutlinedButton(onClick = { job?.cancel() }) { Text(tr(R.string.w_cancel)) }
                    }
                }
            } else if (preview != null) {
                item {
                    Text(tr(if (merged) R.string.recovery_merged_counts else R.string.recovery_counts,
                        preview.additions.size, preview.skipped, preview.conflicts),
                        style = type.titleMedium, color = colors.primary)
                    if (!merged && preview.additions.isNotEmpty()) Text(tr(R.string.recovery_merge_note),
                        Modifier.padding(vertical = 12.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                    if (preview.additions.isNotEmpty()) {
                        Button(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(tr(if (merged) R.string.recovery_undo else R.string.recovery_merge))
                        }
                    }
                    if (!merged) TextButton(onClick = onBack) { Text(tr(R.string.w_discard)) }
                }
                items(preview.additions) { entry ->
                    ListItem(headlineContent = { Text(entry.title, style = type.titleMedium) },
                        leadingContent = { Icon(Icons.Rounded.Chat, null, tint = colors.primary) },
                        supportingContent = if (entry.source != entry.destination) {
                            { Text(tr(R.string.recovery_conflict)) }
                        } else null)
                }
            } else {
                item {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        for (mode in listOf(false, true)) {
                            SegmentedButton(
                                selected = restore == mode,
                                enabled = !busy,
                                shape = SegmentedButtonDefaults.itemShape(if (mode) 1 else 0, 2),
                                onClick = {
                                    if (restore != mode) {
                                        password = ""
                                        repeat = ""
                                        notice = 0
                                        restore = mode
                                    }
                                }
                            ) { Text(tr(if (mode) R.string.recovery_import else R.string.recovery_export)) }
                        }
                    }
                }
                item {
                    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
                        color = colors.surfaceContainer) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(Icons.Rounded.Lock, null, tint = colors.primary)
                                Text(tr(R.string.w_local), style = type.titleMedium, color = colors.primary)
                            }
                            Text(tr(if (restore) R.string.recovery_import_note else R.string.recovery_export_note),
                                style = type.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    }
                }
                item {
                    SecretField(R.string.recovery_password, password, !busy, next = !restore) { password = it }
                }
                if (!restore) item {
                    SecretField(R.string.recovery_confirm, repeat, !busy,
                        mismatch = repeat.isNotEmpty() && password != repeat) { repeat = it }
                }
                item {
                    Text(tr(R.string.recovery_warning), Modifier.padding(horizontal = 4.dp),
                        style = type.bodyMedium, color = colors.onSurfaceVariant)
                }
                item {
                    Button(
                        enabled = ready && !busy && password.length >= 12 && password.isNotBlank() && (restore || password == repeat),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                        onClick = {
                            val intent = Intent(if (restore) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType(if (restore) "*/*" else "application/octet-stream")
                                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                            if (!restore) intent.putExtra(Intent.EXTRA_TITLE, "W2T-${System.currentTimeMillis()}.w2t")
                            picking = true
                            try { picker.launch(intent) } catch (_: Exception) {
                                picking = false
                                notice = R.string.recovery_error
                            }
                        }
                    ) { Text(tr(if (restore) R.string.recovery_choose else R.string.recovery_create)) }
                }
            }
        }
    }
    if (confirm && preview != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(tr(if (merged) R.string.recovery_undo else R.string.recovery_merge)) },
            text = { Text(tr(if (merged) R.string.recovery_undo_note else R.string.recovery_merge_note)) },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.w_cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    if (busy) return@TextButton
                    confirm = false
                    committing = true
                    notice = 0
                    counter.value = 0
                    job = scope.launch {
                        try {
                            withContext(Dispatchers.IO + NonCancellable) {
                                if (merged) work.undo(preview) else work.merge(preview)
                            }
                            if (merged) {
                                plan = null
                                notice = R.string.recovery_undone
                            } else notice = R.string.recovery_added
                            merged = !merged
                        } catch (_: Exception) {
                            notice = R.string.recovery_merge_error
                        } finally {
                            committing = false
                            job = null
                        }
                    }
                }) { Text(tr(if (merged) R.string.recovery_undo else R.string.recovery_merge)) }
            }
        )
    }
}

@Composable
private fun SecretField(
    label: Int, value: String, enabled: Boolean, next: Boolean = false, mismatch: Boolean = false,
    change: (String) -> Unit
) {
    val valid = value.length >= 12 && value.isNotBlank() && !mismatch
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled,
        shape = MaterialTheme.shapes.large, isError = mismatch,
        label = { Text(tr(label)) }, singleLine = true,
        supportingText = if (mismatch) { { Text(tr(R.string.recovery_mismatch)) } } else null,
        trailingIcon = if (valid) { { Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary) } } else null,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
            imeAction = if (next) ImeAction.Next else ImeAction.Done))
}
