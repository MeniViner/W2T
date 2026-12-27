package w2t.local.ui

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.BackupState
import com.drdisagree.teledrive.domain.model.DriveFile
import com.drdisagree.teledrive.domain.model.FileCategory
import com.drdisagree.teledrive.presentation.components.FileGridItem
import com.drdisagree.teledrive.presentation.components.glass.GlassScaffold
import com.drdisagree.teledrive.presentation.gallery.components.DayHeaderRow
import com.drdisagree.teledrive.presentation.search.components.SearchFilterChip
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import com.drdisagree.teledrive.presentation.settings.SettingsGroup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import w2t.local.*
import w2t.local.Group
import w2t.local.Snapshot

/** Owned by the reader so an explicit jump can return to the same tab and exact offset.
 * Retain only state and derived links, never a Context, Player, job or raw transcript in a Bundle. */
internal class ConversationDetailsState {
    var tab by mutableStateOf(DetailsTab.MEDIA)
    private val filters = mutableStateMapOf<DetailsTab, Group>()
    var group: Group
        get() = filters[tab] ?: Group.ALL
        set(value) { filters[tab] = value }
    var selected by mutableStateOf(emptySet<String>())
    var preview by mutableStateOf<String?>(null)
    var links by mutableStateOf<List<LinkOccurrence>?>(null)
    var expanded by mutableStateOf(false)
    var first = 0
    var offset = 0

    companion object {
        // PageHost may be rebuilt before retained children are restored. Save only
        // navigation data, never links, selection contents or the transcript.
        val saver = listSaver<ConversationDetailsState, Any>(
            save = { state ->
                listOf(state.tab.name, state.first, state.offset, state.expanded) +
                    DetailsTab.entries.map { state.filters[it]?.name ?: Group.ALL.name }
            },
            restore = { values ->
                ConversationDetailsState().apply {
                    tab = DetailsTab.valueOf(values[0] as String)
                    first = values[1] as Int
                    offset = values[2] as Int
                    expanded = values[3] as Boolean
                    DetailsTab.entries.forEachIndexed { index, key ->
                        filters[key] = Group.valueOf(values[4 + index] as String)
                    }
                }
            }
        )
    }
}

@Composable
internal fun rememberConversationDetailsState(id: String, revision: String) =
    rememberSaveable(id, revision, saver = ConversationDetailsState.saver) { ConversationDetailsState() }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationDetails(
    vm: ChatSession, chat: Snapshot, participants: Collection<String>, state: ConversationDetailsState,
    onBack: () -> Unit, onJump: (Int) -> Unit, onBackup: () -> Unit, actions: @Composable () -> Unit
) {
    val id = chat.conversationId
    val context = LocalContext.current
    val record = remember(vm.records, id, chat.hash) {
        vm.records.singleOrNull { it.conversationId == id && it.meta.optString("hash") == chat.hash }
    }
    val drive = vm.cloud.bound
    val sharing = LocalMediaSharing.current
    val scope = rememberCoroutineScope()
    val transition = remember { java.util.UUID.randomUUID().toString() }
    var displaying by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var content by remember(id, chat.hash, drive) { mutableStateOf<ConversationContent?>(null) }
    var linksFailed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val status = key(vm.statusRevision) { vm.cloud.backupStatus(id) }
    val visible = record != null && vm.library.isVisible(record)
    LaunchedEffect(record, drive, vm.cloud.revision, status, reload) {
        if (!visible) return@LaunchedEffect
        failure = false
        try {
            content = withContext(Dispatchers.IO) { vm.conversationContent(chat, record) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = true; content = null }
    }
    LaunchedEffect(state.tab, visible, reload) {
        if (visible && state.tab == DetailsTab.LINKS && state.links == null) {
            linksFailed = false
            try {
                state.links = withContext(Dispatchers.IO) { indexLinks(chat.messages) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { linksFailed = true }
        }
    }
    val base = remember(content, state.tab) { content?.rows.orEmpty().filter { it.group in state.tab.groups } }
    val sections = remember(base, state.group) {
        base.filter { state.group == Group.ALL || it.group == state.group }.gallerySections(false)
    }
    val rows = remember(sections) { sections.flatMap { it.rows } }
    val selection = remember(rows, state.selected) { rows.visibleSelection(state.selected) }
    val preview = state.preview?.let { id -> rows.firstOrNull { it.id == id } }
    val selected = selection.isNotEmpty()
    val grid = rememberLazyGridState(state.first, state.offset)
    val links = state.tab == DetailsTab.LINKS
    val ready = if (links) state.links != null else content != null
    LaunchedEffect(ready, preview?.id, state.preview) {
        if (ready && state.preview != null && preview == null) state.preview = null
    }
    val failed = if (links) linksFailed else failure
    val locale = LocalConfiguration.current.locales[0]
    val date = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val linkDate = remember(locale, chat.zone) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(ZoneId.of(chat.zone))
    }
    LaunchedEffect(ready, visible, grid) {
        if (ready && visible) snapshotFlow { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }
            .collect { (first, offset) -> state.first = first; state.offset = offset }
    }
    if (ready && visible) DisposableEffect(state, grid) {
        onDispose {
            state.first = grid.firstVisibleItemIndex
            state.offset = grid.firstVisibleItemScrollOffset
        }
    }
    fun back() {
        when {
            state.preview != null -> state.preview = null
            selected -> state.selected = emptySet()
            else -> onBack()
        }
    }
    BackHandler(state.preview != null || selected) { back() }
    fun unavailable() = Toast.makeText(context, R.string.f_action_failed, Toast.LENGTH_SHORT).show()
    fun valid() = vm.cloud.bound === drive && record != null && vm.library.isVisible(record) &&
        vm.records.any { it.conversationId == id && it.meta.optString("hash") == chat.hash }
    fun jump(row: Int) {
        if (valid() && row in chat.messages.indices) onJump(row) else unavailable()
    }
    fun save(chosen: List<MediaRow>) {
        if (saving || !valid()) return
        saving = true
        scope.launch {
            try {
                vm.saveRows(chosen)
                Toast.makeText(context, R.string.rc_saved, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { unavailable() }
            finally { saving = false }
        }
    }
    fun toggle(row: MediaRow) {
        state.selected = if (row.id in state.selected) state.selected - row.id else state.selected + row.id
    }
    fun open(row: MediaRow) {
        if (!valid()) unavailable()
        else if (selected) toggle(row)
        else if (state.preview == null) state.preview = row.id
    }
    val batch by Exports.active.collectAsState()
    val unlocked = !saving && !sharing.busy && batch == null && visible &&
        (selection.all { it.local } || (!vm.cloud.busy && !vm.cloud.syncingMedia))
    GlassScaffold(topBar = {
        ArchiveTopBar(navigationIcon = {
            ArchiveNavigationButton(onClick = ::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back)) }
        }, title = {
            if (selected) {
                val countLabel = tr(R.string.f_selected, selection.size)
                Text(selection.size.toString(), Modifier.clearAndSetSemantics { contentDescription = countLabel },
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Text(tr(R.string.details_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }, actions = {
            if (selected) {
                IconButton({ state.selected = rows.mapTo(mutableSetOf()) { it.id } }) {
                    Icon(Icons.Rounded.SelectAll, tr(R.string.f_select_all))
                }
                IconButton({ if (valid()) sharing.start(selection) }, enabled = unlocked) {
                    Icon(Icons.Rounded.Share, tr(R.string.w_share_files))
                }
                IconButton({ save(selection) }, enabled = unlocked) {
                    Icon(Icons.Rounded.Download, tr(R.string.rc_save))
                }
                selection.singleOrNull()?.message?.let { row ->
                    IconButton({ jump(row) }, enabled = visible) {
                        Icon(Icons.Rounded.ChatBubbleOutline, tr(R.string.f_jump_to_message))
                    }
                }
            }
        })
    }) { padding ->
        when {
            !visible -> Text(tr(R.string.details_missing), Modifier.padding(padding).padding(16.dp))
            !ready && !failed -> Column(Modifier.padding(padding).padding(16.dp)) {
                Text(chat.title, style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            else -> LazyVerticalGrid(
                columns = if (state.tab == DetailsTab.MEDIA) GridCells.Fixed(3) else GridCells.Fixed(1),
                state = grid, contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxSize().padding(padding).testTag("conversation-details-grid")
            ) {
                item("profile", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ConversationAvatar(id, chat.title, Modifier.size(72.dp))
                            Text(chat.title, style = MaterialTheme.typography.headlineSmall)
                            Text(tr(R.string.st_summary, chat.messages.size, chat.media.size),
                                style = MaterialTheme.typography.bodyMedium)
                            content?.let { data ->
                                fun size(bytes: Long?) = bytes?.let { archiveSize(context, it) } ?: "—"
                                Text(tr(R.string.details_usage, size(data.localBytes), size(data.verifiedBytes)),
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!selected) {
                                FilledTonalButton({ state.expanded = !state.expanded }) {
                                    Icon(Icons.Rounded.Tune, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(tr(R.string.details_manage))
                                }
                                FilledTonalButton(onBackup, colors = if (status == R.string.cloud_drive_recovery_partial ||
                                    status == R.string.chat_upload_failed) ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                                    ) else ButtonDefaults.filledTonalButtonColors()) {
                                    Icon(if (status == R.string.backup_ready || status == R.string.st_synced) Icons.Rounded.CloudDone else Icons.Rounded.CloudQueue, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(tr(status))
                                }
                            }
                        }
                        if (!selected) {
                            if (state.expanded) {
                                val self by produceState<String?>(null, id, participants) {
                                    value = withContext(Dispatchers.IO) { vm.library.selfName(id, chat.title, participants) }
                                }
                                ConversationPhotoActions(id, chat.title, participants, self)
                                actions()
                            }
                        }
                    }
                }
                item("categories", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth()) {
                        if (!selected) DetailTabs(state.tab) {
                            if (it != state.tab) {
                                state.selected = emptySet()
                                state.tab = it
                            }
                        }
                        if (!links && !selected) DetailCategories(state.tab, base, state.group) { state.group = it }
                        if (links && state.links != null) Text(tr(R.string.details_count, state.links.orEmpty().size),
                            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelLarge)
                        if (failed) ArchiveError(tr(R.string.w_problem), tr(R.string.chat_retry)) { reload++ }
                        else if (if (links) state.links.isNullOrEmpty() else rows.isEmpty())
                            Text(tr(R.string.details_empty), Modifier.padding(16.dp))
                    }
                }
                if (links) {
                    items(state.links.orEmpty(), span = { GridItemSpan(maxLineSpan) }) { link ->
                        LinkRow(link, link.time?.let { linkDate.format(Instant.ofEpochMilli(it)) }, { jump(link.row) }, ::unavailable)
                    }
                } else for (section in sections) {
                    item("day/${section.date}", span = { GridItemSpan(maxLineSpan) }) {
                        DayHeaderRow(section.date?.format(date) ?: tr(R.string.rc_files_undated), Modifier.padding(horizontal = 12.dp))
                    }
                    items(section.rows, key = { it.id }) { row ->
                        val label = if (row.group == Group.VOICE) tr(R.string.w_voice) else row.name
                        val marked = row.id in state.selected
                        if (state.tab != DetailsTab.MEDIA) {
                            val voice = row.group == Group.VOICE
                            val icon = when (row.group) {
                                Group.VOICE -> Icons.Rounded.Mic
                                Group.AUDIO -> Icons.Rounded.MusicNote
                                Group.GIFS, Group.STICKERS -> Icons.Rounded.Image
                                else -> Icons.Rounded.Description
                            }
                            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                .semantics { this.selected = marked }
                                .combinedClickable(onClick = { open(row) }, onLongClick = { toggle(row) }),
                                shape = MaterialTheme.shapes.large,
                                color = if (marked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Icon(if (marked) Icons.Rounded.CheckCircle else icon, null, tint = MaterialTheme.colorScheme.primary)
                                    Column(Modifier.weight(1f)) {
                                        Text(label, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleSmall)
                                        val info = if (voice) row.message?.let { chat.messages.getOrNull(it)?.sender } else null
                                        Text(listOfNotNull(info, archiveSize(context, row.bytes)).joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                    if (state.tab == DetailsTab.AUDIO) Icon(Icons.Rounded.PlayCircle, null)
                                    else IconButton({ toggle(row) }) { Icon(Icons.Rounded.CheckCircleOutline, tr(R.string.f_select)) }
                                }
                            }
                        } else FileGridItem(row.detailFile(label), marked, showFavorite = false,
                            onClick = { open(row) }, onLongClick = { toggle(row) },
                            compact = state.tab == DetailsTab.MEDIA,
                            modifier = Modifier.semantics {
                                this.selected = marked
                                if (state.tab == DetailsTab.MEDIA) contentDescription = label
                            },
                            thumbnail = { GalleryCover(row, vm.cloud, it, transition, displaying == row.id) })
                    }
                }
            }
        }
    }
    if (visible && preview != null) {
        val photos = remember(rows) { rows.filter { it.group == Group.PICTURES || it.group == Group.VIDEOS } }
        val index = photos.indexOf(preview)
        fun neighbor(offset: Int): (() -> Unit)? {
            if (index < 0) return null
            val target = photos.getOrNull(index + offset) ?: return null
            return {
                if (state.preview == preview.id && valid()) state.preview = target.id
            }
        }
        LaunchedEffect(preview.id) {
            if (grid.layoutInfo.visibleItemsInfo.none { it.key == preview.id }) {
                // One additional profile item precedes the same selector and day headers as Files.
                sections.tileIndex(preview.id, true)?.let { grid.scrollToItem(it + 1) }
            }
        }
        FilePreview(vm, preview, { state.preview = null }, transition, { displaying = it },
            { if (valid()) sharing.start(listOf(preview)) }, { save(listOf(preview)) }, neighbor(-1), neighbor(1),
            message = preview.message?.let { target -> { state.preview = null; jump(target) } },
            gallery = { state.preview = null; state.tab = DetailsTab.MEDIA; state.group = Group.ALL })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailTabs(tab: DetailsTab, select: (DetailsTab) -> Unit) {
    val labels = listOf(tr(R.string.w_media), tr(R.string.rc_files), tr(R.string.details_links), tr(R.string.details_audio))
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(maxWidth, 80.dp * labels.size * scale)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            PrimaryTabRow(selectedTabIndex = tab.ordinal, modifier = Modifier.width(width)) {
                labels.forEachIndexed { index, label ->
                    Tab(selected = index == tab.ordinal, onClick = { select(DetailsTab.entries[index]) },
                        text = { Text(label) })
                }
            }
        }
    }
}

@Composable
private fun DetailCategories(tab: DetailsTab, rows: List<MediaRow>, selected: Group, select: (Group) -> Unit) {
    val counts = remember(rows) { rows.groupingBy { it.group }.eachCount() }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (listOf(Group.ALL) + tab.groups).forEach { group ->
            val label = tr(when (group) {
                Group.PICTURES -> R.string.f_pictures
                Group.VIDEOS -> R.string.f_videos
                Group.DOCUMENTS -> R.string.f_docs
                Group.STICKERS -> R.string.f_stickers
                Group.GIFS -> R.string.f_gifs
                Group.OTHER -> R.string.f_other
                Group.VOICE -> R.string.w_voice
                Group.AUDIO -> R.string.f_sound
                else -> R.string.f_all
            })
            val count = if (group == Group.ALL) rows.size else counts[group] ?: 0
            if (group == Group.ALL || count > 0)
                SearchFilterChip(selected == group, { select(group) }, "$label · $count")
        }
    }
}

private fun MediaRow.detailFile(label: String): DriveFile {
    val mime = mediaMime(name)
    return DriveFile(id, chat?.conversationId, label, bytes, mime, FileCategory.fromMimeType(mime, name),
        target.path.takeIf { local }, occurrenceDigest, null, null, null, null,
        if (verifiedKind == null) BackupState.NONE else BackupState.BACKED_UP,
        isHidden = false, isArchived = false, isFavorite = false, isEncrypted = verifiedKind == "media",
        width = decision?.width?.takeIf { it > 0 }, height = decision?.height?.takeIf { it > 0 },
        durationMs = decision?.durationMs?.takeIf { it > 0L }, trashedAt = null,
        createdAt = date, modifiedAt = date, addedAt = date)
}

@Composable
private fun LinkRow(link: LinkOccurrence, time: String?, jump: () -> Unit, failed: () -> Unit) {
    val context = LocalContext.current
    val title = listOfNotNull(link.sender, time?.let { "\u2068$it\u2069" }).joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (title.isNotEmpty()) Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text("\u2066${link.url}\u2069", maxLines = 3, overflow = TextOverflow.Ellipsis)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                if (!validWebAddress(link.url)) failed()
                else runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url).normalizeScheme())
                        .addCategory(Intent.CATEGORY_BROWSABLE))
                }.onFailure { failed() }
            }) { Text(tr(R.string.details_open)) }
            TextButton(onClick = jump) { Text(tr(R.string.f_jump_to_message)) }
        }
    }
}
