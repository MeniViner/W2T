package w2t.local

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.text.style.TextOverflow
import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.drdisagree.teledrive.presentation.components.ConfirmDialog
import com.drdisagree.teledrive.presentation.components.glass.GlassToolbarTitle
import com.drdisagree.teledrive.presentation.components.glass.GlassScaffold
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import java.text.DateFormat
import java.util.Date


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Chats(vm: ChatSession, cloud: w2t.cloud.CloudSession) {
    var setup by remember { mutableStateOf(false) }
    val account = com.drdisagree.teledrive.presentation.settings.LocalAccountSection.current
    LaunchedEffect(cloud.bound) { if (cloud.bound != null) setup = false }
    if (setup && account != null) {
        com.drdisagree.teledrive.presentation.ActionPage(
            onDismissRequest = { setup = false }, confirmButton = {},
            title = { Text(tr(R.string.chat_connected)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { account() } }
        )
    }
    var history by rememberSaveable { mutableStateOf(false) }
    val batch by Exports.active.collectAsState()
    val failed by Exports.failed.collectAsState()
    val completed by Exports.completed.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) vm.receive(it)
    }
    var query by rememberSaveable { mutableStateOf("") }

    val shown = remember(vm.records,query) {
        val needle = query.trim()
        vm.records.filter { record ->
            record.title.contains(needle, true) ||
                record.meta.optString("snippet").contains(needle, true) ||
                record.participants().any { it.contains(needle, true) }
        }.sortedByDescending { it.meta.optLong("last",it.created) }
    }
    LaunchedEffect(cloud.revision) { vm.refresh() }
    val snap = vm.current
    LaunchedEffect(vm.sources) { if (vm.sources.isNotEmpty()) { history = false } }
    BackHandler(vm.busy || batch?.automatic == false) {}
    val library = !history && snap == null && vm.sources.isEmpty() && batch?.automatic != false && !vm.busy
    GlassScaffold(topBar = {
        if (library) TopAppBar(
            title = { GlassToolbarTitle { Text(tr(R.string.w_chats)) } },
            actions = {
                if (vm.records.isNotEmpty()) IconButton(onClick={picker.launch(arrayOf("*/*"))}) {
                    Icon(Icons.Rounded.Add, tr(R.string.w_choose))
                }
            }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .padding(horizontal = 16.dp).padding(bottom = LocalBottomBarInset.current)) {
            if (Build.VERSION.SDK_INT < 30) { Text(tr(R.string.w_api)); return@Column }
            if (failed) {
                Text(tr(R.string.w_partial), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { Exports.failed.value = false }) { Text(tr(R.string.w_done)) }
            }
            if (vm.error) {
                Text(tr(vm.problem), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { vm.error = false }) { Text(tr(R.string.w_done)) }
            }
            when {
                batch != null && batch?.automatic != true -> {
                    Text(tr(R.string.w_saving), style = MaterialTheme.typography.headlineSmall)
                    Text("$completed / ${batch?.items?.size}")
                    LinearProgressIndicator(progress = { completed.toFloat() / (batch?.items?.size ?: 1).coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth())
                    Button(onClick = { Exports.job?.cancel() }) { Text(tr(R.string.w_cancel)) }
                    LaunchedEffect(Unit) { history = true }
                }
                vm.busy && snap == null -> Box(Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center) {
                    CircularProgressIndicator()
                }
                history -> History { history = false }
                snap != null -> key(snap.dir) {
                    if (cloud.failedMedia) TextButton(onClick={cloud.retryMedia()}) {
                        Text(tr(R.string.chat_upload_failed) + " · " + tr(R.string.chat_retry))
                    }
                    com.drdisagree.teledrive.presentation.SlidePage({ vm.close(false) }, slide = false) {
                        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = 14.dp)) {
                            Reader(vm,snap)
                        }
                    }
                }
                vm.choices.isNotEmpty() -> {
                    BackHandler { vm.cancelChoice() }
                    Column(Modifier.verticalScroll(rememberScrollState()).imePadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = { vm.cancelChoice() }) { Text(tr(R.string.w_cancel)) }
                        if (vm.choices.isNotEmpty()) {
                            Text(tr(R.string.w_select))
                            vm.choices.forEachIndexed { i,path ->
                                TextButton(onClick = { vm.importChat(i) }) { Text(path) }
                            }
                        }
                    }
                }
                vm.records.isEmpty() -> com.drdisagree.teledrive.presentation.components.EmptyState(
                    icon = Icons.Rounded.Forum, title = tr(R.string.empty_chats),
                    actionLabel = tr(R.string.w_choose), onAction = { picker.launch(arrayOf("*/*")) }
                )
                else -> LazyColumn {
                    item {
                        if (vm.records.isNotEmpty()) com.drdisagree.teledrive.presentation.search.DriveSearchField(
                            query,{query=it},tr(R.string.cp_library_search),Modifier.padding(vertical=12.dp))
                        if (vm.records.isEmpty()) Button(onClick = { picker.launch(arrayOf("*/*")) },modifier = Modifier.fillMaxWidth().heightIn(min=52.dp)) {
                            Icon(Icons.Rounded.FileOpen,null)
                            Spacer(Modifier.width(8.dp))
                            Text(tr(R.string.w_choose))
                        }
                    }
                    if (shown.isEmpty() && vm.records.isNotEmpty()) item { Text(tr(R.string.w_nothing)) }
                    items(shown,key={it.conversationId}) { r ->
                        ListItem(
                            modifier = Modifier.clickable { vm.load { vm.library.openForReading(r) } },
                            headlineContent = { Text(r.title, maxLines=1, overflow=TextOverflow.Ellipsis,
                                style=MaterialTheme.typography.titleMedium) },
                            leadingContent = {
                                Surface(shape=androidx.compose.foundation.shape.CircleShape, color=MaterialTheme.colorScheme.secondaryContainer) {
                                    Box(Modifier.size(48.dp), contentAlignment=androidx.compose.ui.Alignment.Center) {
                                        Text(r.title.take(if (r.title.firstOrNull()?.isHighSurrogate() == true) 2 else 1),style=MaterialTheme.typography.titleLarge)
                                    }
                                }
                            },
                            supportingContent = {
                                val base = r.meta.optString("snippet").let { snippet ->
                                    if (w2t.chat.mediaKind(snippet) == w2t.chat.MediaKind.VOICE) tr(R.string.w_voice) else snippet
                                }.ifBlank {
                                    tr(R.string.cp_files,r.meta.optJSONArray("media")?.length() ?: 0)
                                }
                                val uploading = cloud.currentUpload == r.conversationId
                                Column {
                                    Text(if (uploading) base + " · " +
                                        tr(R.string.backup_file_count,cloud.verifiedCount,cloud.totalCount) else base,
                                        maxLines=1,overflow=TextOverflow.Ellipsis)
                                    if (uploading) LinearProgressIndicator(
                                        progress = { cloud.verifiedCount.toFloat()/cloud.totalCount.coerceAtLeast(1) },
                                        modifier = Modifier.fillMaxWidth().padding(top=6.dp))
                                }
                            },
                            trailingContent = {
                                Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                                    Text(DateFormat.getDateInstance(DateFormat.SHORT).format(Date(r.meta.optLong("last",r.created))),
                                        style=MaterialTheme.typography.labelSmall)
                                    val mediaCount = r.meta.optJSONArray("media")?.length() ?: 0
                                    if (mediaCount == 0) {
                                        Icon(Icons.Rounded.Smartphone, tr(R.string.w_local),
                                            Modifier.padding(top=4.dp).size(18.dp),
                                            tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else {
                                        val state = remember(cloud.revision,cloud.bound,cloud.currentUpload,cloud.busy,cloud.status,cloud.failedMedia,r.conversationId) {
                                            cloud.backupStatus(r.conversationId)
                                        }
                                        when (state) {
                                            R.string.backup_ready -> Icon(Icons.Rounded.CloudDone, tr(state),
                                                Modifier.padding(top=4.dp).size(18.dp),
                                                tint=MaterialTheme.colorScheme.primary)
                                            R.string.chat_upload_failed -> IconButton(
                                                onClick = { vm.retry(r) }, modifier = Modifier.size(40.dp)) {
                                                Icon(Icons.Rounded.CloudUpload, tr(R.string.chat_retry),
                                                    tint=MaterialTheme.colorScheme.error)
                                            }
                                            R.string.backup_waiting, R.string.cloud_drive_unlock,
                                            R.string.cloud_drive_ambiguous, R.string.cloud_drive_denied ->
                                                IconButton(onClick = { setup = true }, modifier = Modifier.size(40.dp)) {
                                                    Icon(Icons.Rounded.CloudOff, tr(state),
                                                        tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            R.string.backup_syncing -> Icon(Icons.Rounded.CloudQueue, tr(state),
                                                Modifier.padding(top=4.dp).size(18.dp),
                                                tint=MaterialTheme.colorScheme.primary)
                                            else -> Icon(Icons.Rounded.CloudOff, tr(state),
                                                Modifier.padding(top=4.dp).size(18.dp),
                                                tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
    vm.review?.let { IdentityComparison(vm, it) }
}

@Composable
internal fun Confirm(label: Int, body: Int, cancel: () -> Unit, accept: () -> Unit) {
    ConfirmDialog(tr(label), tr(body), tr(label), onConfirm = accept, onDismiss = cancel)
}

private fun isolateText(value: String) = "\u2068$value\u2069"

private fun dateRange(first: Long?, firstText: String, last: Long?, lastText: String): String {
    val format = DateFormat.getDateInstance(DateFormat.SHORT)
    val start = first?.let { format.format(Date(it)) } ?: firstText
    val end = last?.let { format.format(Date(it)) } ?: lastText
    return isolateText(if (start == end) start else "$start – $end")
}

@Composable
private fun ComparisonColumn(
    heading: String, title: String, participants: List<String>,
    range: String, messages: Int, media: Int, modifier: Modifier = Modifier
) {
    Column(modifier) {
        Text(heading, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        Text(isolateText(title), style = MaterialTheme.typography.titleMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        Text(tr(R.string.identity_participants), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
        Text(isolateText(participants.joinToString(", ")), style = MaterialTheme.typography.bodyMedium)
        Text(tr(R.string.identity_dates), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
        Text(range, style = MaterialTheme.typography.bodyMedium)
        Text(modifier = Modifier.padding(top = 10.dp),
            style = MaterialTheme.typography.bodyMedium,
            text = isolateText(tr(R.string.w_messages) + " · " + messages))
        Text(tr(R.string.cp_files, media), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 2.dp))
    }
}

/**
 * Shown only when identity is uncertain. Merge is offered only with a reliable alignment;
 * Create new and Cancel never change the existing conversation.
 */
@Composable
private fun IdentityComparison(vm: ChatSession, review: ReviewState) {
    var selectedId by remember(review) { mutableStateOf(review.candidates.firstOrNull()?.record?.conversationId) }
    val selected = review.candidates.firstOrNull { it.record.conversationId == selectedId }
        ?: review.candidates.firstOrNull()
    val staged = review.staged
    com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog(
        onDismissRequest = { vm.cancelReview() },
        title = { Text(tr(R.string.identity_title)) },
        confirmButton = {
            TextButton(
                enabled = selected?.alignment != null && !vm.busy,
                onClick = { selected?.let(vm::resolveReviewMerge) }
            ) { Text(tr(R.string.identity_merge)) }
        },
        dismissButton = { TextButton(onClick = { vm.cancelReview() }) { Text(tr(R.string.w_cancel)) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr(R.string.identity_body))
                if (review.candidates.size > 1) {
                    review.candidates.forEach { candidate ->
                        val chosen = candidate.record.conversationId == selected?.record?.conversationId
                        Surface(
                            onClick = { selectedId = candidate.record.conversationId },
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            shape = MaterialTheme.shapes.large,
                            color = if (chosen) MaterialTheme.colorScheme.secondaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                if (chosen) Icon(Icons.Rounded.CheckCircle, null,
                                    tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(candidate.record.title, style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(dateRange(candidate.firstEpoch, candidate.firstText,
                                        candidate.lastEpoch, candidate.lastText),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                selected?.let { candidate ->
                    HorizontalDivider(Modifier.padding(vertical = 14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        ComparisonColumn(
                            heading = tr(R.string.identity_existing),
                            title = candidate.record.title,
                            participants = candidate.participants,
                            range = dateRange(candidate.firstEpoch, candidate.firstText,
                                candidate.lastEpoch, candidate.lastText),
                            messages = candidate.messageCount,
                            media = candidate.mediaCount,
                            modifier = Modifier.weight(1f)
                        )
                        ComparisonColumn(
                            heading = tr(R.string.identity_incoming),
                            title = staged.title,
                            participants = participantsOf(staged.messages),
                            range = dateRange(staged.messages.firstOrNull()?.epochMillis,
                                staged.messages.firstOrNull()?.time.orEmpty(),
                                staged.messages.lastOrNull()?.epochMillis,
                                staged.messages.lastOrNull()?.time.orEmpty()),
                            messages = staged.messages.size,
                            media = staged.media.size,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    val alignment = candidate.alignment
                    if (alignment != null) {
                        Text(tr(R.string.identity_overlap, alignment.overlap),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(top = 14.dp))
                        if (alignment.incomingOnly > 0) Text(tr(R.string.identity_additions, alignment.incomingOnly),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(tr(R.string.identity_unreliable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 14.dp))
                    }
                }
                TextButton(
                    onClick = { vm.resolveReviewNew() }, enabled = !vm.busy,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                ) { Text(tr(R.string.identity_new)) }
            }
        }
    )
}
