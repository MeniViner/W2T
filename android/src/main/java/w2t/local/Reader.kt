package w2t.local

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.selected as chosen
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog
import com.drdisagree.teledrive.presentation.components.iconFor
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.BitSet
import java.util.Locale
import kotlinx.coroutines.*
import w2t.chat.*
import w2t.cloud.ShareItem
import w2t.local.ui.ConversationHeader
import w2t.local.ui.DateSeparator
import w2t.local.ui.FilterBottomSheet
import w2t.local.ui.MediaViewer
import w2t.local.ui.MediaGridSelectionToolbar
import w2t.local.ui.MessageBubble
import w2t.local.ui.MessageMediaContent
import w2t.local.ui.ReturnToLatestFab
import w2t.local.ui.SelectionToolbar
import w2t.local.ui.extractBodyText
import w2t.local.ui.GroupPosition

private val visualKinds = setOf(MediaKind.PHOTO, MediaKind.STICKER, MediaKind.GIF, MediaKind.VIDEO)

internal class ReaderDates(private val zone: ZoneId, locale: Locale) {
    private val seconds = Regex(""":\d{2}:\d{2}""")
    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    private val minutes = DateTimeFormatter.ofPattern("HH:mm", locale)
    private val precise = DateTimeFormatter.ofPattern("HH:mm:ss", locale)

    fun day(message: ChatMessage) = message.epochMillis?.let { date.format(Instant.ofEpochMilli(it).atZone(zone)) }
    fun time(message: ChatMessage) = message.epochMillis?.let { minutes.format(Instant.ofEpochMilli(it).atZone(zone)) } ?: message.time

    fun format(message: ChatMessage): String {
        val instant = message.epochMillis ?: return message.time
        val time = Instant.ofEpochMilli(instant).atZone(zone)
        val pattern = if (seconds.containsMatchIn(message.time)) precise else minutes
        return "${date.format(time)} · \u2066${pattern.format(time)}\u2069"
    }
}

// Save occurrence indexes only. Never place a transcript, file path or sender in the Bundle.
private val selectedRows = Saver<Set<Int>, ByteArray>(
    save = { selected -> BitSet().apply { selected.forEach { set(it) } }.toByteArray() },
    restore = { BitSet.valueOf(it).stream().toArray().toSet() }
)

@Composable
internal fun AttachmentTile(file: File, modifier: Modifier, select: (() -> Unit)? = null, open: () -> Unit) {
    val context = LocalContext.current
    val kind = remember(file) { mediaKind(file.name) }
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.combinedClickable(onClick = open, onLongClick = select), shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerHighest) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(iconFor(file.name), tr(R.string.w_pick), Modifier.size(28.dp), tint = colors.onSurfaceVariant)
            if (kind in visualKinds) {
                AsyncImage(
                    model = remember(file, context) {
                        ImageRequest.Builder(context).data(file).diskCachePolicy(CachePolicy.DISABLED)
                            .memoryCachePolicy(CachePolicy.DISABLED).networkCachePolicy(CachePolicy.DISABLED).build()
                    },
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                if (kind == MediaKind.VIDEO) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(32.dp)
                        .background(colors.surface.copy(alpha = 0.85f), androidx.compose.foundation.shape.CircleShape)
                        .padding(4.dp), tint = colors.onSurface)
                }
            }
        }
    }
}


// Pure reader decisions, kept separate from composition so regression tests can
// cover sort orders, filters and selection without a rendered check.

/** Position within [visible] of the latest message, or -1 when empty. */
internal fun latestVisiblePosition(visible: List<Int>, messages: List<ChatMessage>): Int {
    var best = -1
    var bestTime = Long.MIN_VALUE
    var bestRow = -1
    visible.forEachIndexed { pos, row ->
        val time = messages.getOrNull(row)?.epochMillis ?: Long.MIN_VALUE
        if (time > bestTime || (time == bestTime && row > bestRow)) {
            best = pos; bestTime = time; bestRow = row
        }
    }
    return best
}

/** True when the latest row is more than one item outside the rendered window. */
internal fun shouldShowReturnToLatest(latestPosition: Int, firstVisible: Int, lastVisible: Int): Boolean =
    latestPosition >= 0 && firstVisible >= 0 &&
        (latestPosition < firstVisible - 1 || latestPosition > lastVisible + 1)

/**
 * Select-all-visible toggle. Clearing visible rows must never drop selections
 * hidden by the current filter, and an empty visible list changes nothing.
 */
internal fun toggleVisibleSelection(selected: Set<Int>, visible: List<Int>): Set<Int> =
    if (visible.isNotEmpty() && visible.all { it in selected }) selected - visible.toSet()
    else selected + visible

internal enum class MediaTap { TOGGLE_SELECTION, OPEN }

/** While any selection is active, media taps toggle membership instead of opening. */
internal fun mediaTap(selecting: Boolean): MediaTap =
    if (selecting) MediaTap.TOGGLE_SELECTION else MediaTap.OPEN

/**
 * One share item per selected message row, in row order. A repeated attachment
 * keeps one item per occurrence; deduplication for the size limit happens at
 * the call site and must not collapse occurrences here.
 */
internal fun shareOccurrences(selected: Set<Int>, linked: Map<Int, Int>): List<ShareItem> =
    selected.sorted().mapNotNull { row -> linked[row]?.let { ShareItem(it, row) } }

@Composable
private fun MissingAttachment(reason: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Rounded.BrokenImage, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
        Text(tr(reason), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun ColumnScope.Reader(vm: ChatSession, s: Snapshot) {
    val c = LocalContext.current
    var preview by remember { mutableStateOf<Int?>(null) }
    var previewRow by remember { mutableStateOf<Int?>(null) }
    var dialog by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ChatFilter()) }
    var searching by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<File?>(null) }
    var media by rememberSaveable { mutableStateOf(false) }
    var fresh by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable(stateSaver = selectedRows) { mutableStateOf(emptySet<Int>()) }

    // The message row identifies which occurrence of the attachment the viewer was opened from.
    fun show(index: Int, row: Int? = null) {
        val file = s.media[index]
        if (!media && mediaKind(file.name) in setOf(MediaKind.AUDIO, MediaKind.VOICE)) playing = file
        else { playing = null; preview = index; previewRow = row }
    }

    val scope = rememberCoroutineScope()
    val references = remember(s.links) {
        s.links.linked.keys + s.links.missing + s.links.ambiguous + s.links.unsupported + s.links.excluded
    }
    val locale = LocalConfiguration.current.locales[0]
    val dates = remember(locale, s.zone) { ReaderDates(ZoneId.of(s.zone), locale) }
    val messagesState = rememberLazyListState()
    var positioned by rememberSaveable(s.conversationId) { mutableStateOf(false) }
    var appliedFilter by remember(s.conversationId) { mutableStateOf<ChatFilter?>(null) }

    fun open(index: Int, row: Int? = null) {
        val file = s.media[index]
        if (file.isFile) show(index, row)
        else if (vm.cloud.bound != null) vm.cloud.restoreMedia(s, index, row) { show(index, row) }
        else Toast.makeText(c, R.string.chat_setup, Toast.LENGTH_SHORT).show()
    }

    val mediaState = rememberLazyGridState()
    val participants = remember(s) { s.messages.mapNotNullTo(linkedSetOf()) { it.sender } }
    var self by remember(s.conversationId) { mutableStateOf<String?>(null) }

    // Reading a stored preference may touch the library on disk, so it never runs in composition.
    LaunchedEffect(s.conversationId, s.title) {
        self = withContext(Dispatchers.IO) { vm.library.selfName(s.conversationId, s.title, participants) }
    }

    val result by produceState<List<Int>?>(null, filter, media, fresh) {
        val f = filter
        val onlyMedia = media
        val onlyNew = fresh
        if (f.query.isNotBlank()) delay(150)
        value = withContext(Dispatchers.Default) {
            f.apply(s.messages, s.zone).visible.filter { (!onlyMedia || it in references) &&
                (!onlyNew || it >= s.previous) }
        }
    }
    val visible = result.orEmpty()

    LaunchedEffect(result, media) {
        if (visible.isEmpty() || media) return@LaunchedEffect
        val latest = latestVisiblePosition(visible, s.messages)
        when {
            // First layout for this conversation, including after process
            // recreation with a restored list state: land on the latest row
            // in whatever order the current sort produced.
            !positioned -> {
                if (latest >= 0) messagesState.scrollToItem(latest)
                positioned = true
                appliedFilter = filter
            }
            // A sort change re-targets latest; other filter changes show the
            // first matching row. Recomposition alone never moves the reader,
            // so a restored reading position survives.
            filter != appliedFilter -> {
                val sortChanged = appliedFilter?.sort != filter.sort
                appliedFilter = filter
                messagesState.scrollToItem(if (sortChanged && latest >= 0) latest else 0)
            }
        }
    }

    val close = { dialog = "" }
    val exporting by Exports.active.collectAsStateWithLifecycle()
    LaunchedEffect(vm.cloud.status) {
        if (vm.cloud.status == R.string.chat_restore_failed) Toast.makeText(c, vm.cloud.status, Toast.LENGTH_SHORT).show()
    }

    val back = {
        when {
            selected.isNotEmpty() -> selected = emptySet()
            searching -> { searching = false; filter = filter.copy(query = "") }
            s.saved -> vm.close(false)
            else -> dialog = "discard"
        }
    }
    BackHandler { back() }

    // Compute group positions for visible messages - respect date boundaries
    val groupPositions = remember(visible, s.messages, dates) {
        val positions = mutableMapOf<Int, GroupPosition>()
        var currentSender: String? = null
        var currentDay: String? = null
        var groupStart = -1
        var groupCount = 0

        visible.forEachIndexed { pos, msgIndex ->
            val msg = s.messages[msgIndex]
            val sender = msg.sender
            val day = dates.day(msg)
            val isSameSender = sender == currentSender && sender != null
            val isSameDay = day == currentDay && day != null
            val isSameGroup = isSameSender && isSameDay

            if (!isSameGroup) {
                // Finalize previous group
                if (groupCount > 0) {
                    val single = groupCount == 1
                    for (i in groupStart until groupStart + groupCount) {
                        positions[i] = when {
                            single -> GroupPosition.SINGLE
                            i == groupStart -> GroupPosition.FIRST
                            i == groupStart + groupCount - 1 -> GroupPosition.LAST
                            else -> GroupPosition.MIDDLE
                        }
                    }
                }
                // Start new group
                currentSender = sender
                currentDay = day
                groupStart = pos
                groupCount = 1
            } else {
                groupCount++
            }
        }

        // Finalize last group
        if (groupCount > 0) {
            val single = groupCount == 1
            for (i in groupStart until groupStart + groupCount) {
                positions[i] = when {
                    single -> GroupPosition.SINGLE
                    i == groupStart -> GroupPosition.FIRST
                    i == groupStart + groupCount - 1 -> GroupPosition.LAST
                    else -> GroupPosition.MIDDLE
                }
            }
        }
        positions
    }

    // Track scroll position for "return to latest" FAB - reactive observation
    // Keyed on the current visible rows: an unkeyed remember would capture the
    // first composition's list and go stale after filtering or re-sorting.
    val showReturnToLatest = remember(visible, s.messages) {
        derivedStateOf {
            val info = messagesState.layoutInfo.visibleItemsInfo
            if (info.isEmpty()) false else shouldShowReturnToLatest(
                latestVisiblePosition(visible, s.messages),
                info.minOf { it.index },
                info.maxOf { it.index }
            )
        }
    }

    // ===== HEADER =====
    ConversationHeader(
        title = s.title,
        filter = filter,
        visibleCount = visible.size,
        searching = searching,
        onBack = back,
        onSearchToggle = { searching = true },
        onFilterClick = { dialog = if (searching) "calendar" else "sort" },
        onQueryChange = { filter = filter.copy(query = it) },
        onClearFilters = { filter = filter.copy(from = null, untilInclusive = null) },
        showAvatar = true,
        overflowItems = {
            // Identity selection
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr(R.string.w_choose_name)) },
                leadingIcon = { Icon(Icons.Rounded.Person, null) },
                onClick = { dialog = "identity" }
            )
            // Media view toggle
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(if (media) tr(R.string.w_messages) else tr(R.string.w_media)) },
                leadingIcon = { Icon(if (media) Icons.AutoMirrored.Rounded.Chat else Icons.Rounded.PhotoLibrary, null) },
                onClick = { playing = null; media = !media }
            )
            // New-only toggle (only when the export has prior-message markers)
            if (s.previous > 0) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(tr(if (fresh) R.string.w_all else R.string.w_new)) },
                    leadingIcon = { Icon(if (fresh) Icons.Rounded.History else Icons.Rounded.FiberNew, null) },
                    onClick = { fresh = !fresh }
                )
            }
            // Backup status
            if (vm.cloud.bound != null) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(tr(R.string.w_auto)) },
                    leadingIcon = { Icon(Icons.Rounded.CloudQueue, null) },
                    onClick = { dialog = "backup" }
                )
            }
            // Delete conversation
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(tr(R.string.w_delete)) },
                leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                onClick = { dialog = "remove" }
            )
        }
    )

    // Reset row: clears media view, new-only mode and active filters.
    if (media || fresh || (!searching && filter != ChatFilter())) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { media = false; fresh = false; filter = ChatFilter() }) {
                Text(tr(R.string.w_all))
            }
            if (media) {
                val unavailable = references.size - s.links.linked.size
                if (unavailable > 0) {
                    Text(
                        tr(R.string.cp_unavailable, unavailable),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    // ===== CONTENT =====
    // A single weighted Box owns the remaining vertical space. The FAB overlays
    // it instead of reserving its own row, so the list keeps full height.
    Box(Modifier.weight(1f)) {
        if (result == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        } else if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr(R.string.w_nothing),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (media) {
            // Media grid view
            LazyVerticalGrid(
                state = mediaState,
                columns = GridCells.Adaptive(145.dp),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                gridItems(visible, key = { it }) { i ->
                    val message = s.messages[i]
                    val file = s.links.linked[i]?.let(s.media::get)
                    val checked = i in selected

                    Surface(
                        onClick = { selected = if (checked) selected - i else selected + i },
                        modifier = Modifier
                            .semantics { chosen = checked }
                            .border(if (checked) 2.dp else 0.dp, if (checked) MaterialTheme.colorScheme.primary else Color.Transparent, MaterialTheme.shapes.large),
                        shape = MaterialTheme.shapes.large,
                        color = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (file != null) {
                                val toggle = { selected = if (checked) selected - i else selected + i }
                                AttachmentTile(file, Modifier.fillMaxWidth().height(110.dp), toggle) {
                                    if (selected.isNotEmpty()) toggle() else open(s.links.linked.getValue(i), i)
                                }
                            } else MissingAttachment(when (i) {
                                in s.links.ambiguous -> R.string.w_ambiguous
                                in s.links.excluded -> R.string.w_excluded
                                in s.links.unsupported -> R.string.w_unsupported
                                else -> R.string.w_missing
                            })
                            Text("\u2068${message.attachment ?: message.text}\u2069", maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                            Text(dates.format(message), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (message.epochMillis == null) Text(tr(R.string.w_undated), style = MaterialTheme.typography.labelSmall)
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                                Checkbox(checked, null)
                                Spacer(Modifier.width(6.dp))
                                Text(message.sender ?: tr(R.string.w_system), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
    } else {
        // Message list view
        LazyColumn(
            Modifier.fillMaxSize(),
            state = messagesState,
            verticalArrangement = Arrangement.spacedBy(2.dp), // Tight spacing - we handle group gaps
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            itemsIndexed(visible, key = { _, row -> row }) { pos, i ->
                val m = s.messages[i]
                val mine = sentByMe(m.sender, self)
                val system = m.sender == null
                val checked = i in selected
                val groupPos = groupPositions[pos] ?: GroupPosition.SINGLE
                val prior = if (pos > 0) s.messages[visible[pos - 1]] else null
                val newDay = prior == null || dates.day(prior) != dates.day(m)
                val showSenderName = !mine && !system && (newDay || prior.sender != m.sender)
                val timestamp = if (!system) dates.time(m) else null

                // Date separator
                if (newDay) {
                    DateSeparator(dateLabel = dates.day(m) ?: tr(R.string.chat_date_fallback))
                }

                val index = s.links.linked[i]
                val file = index?.let(s.media::get)
                val reason = when (i) {
                    in s.links.missing -> R.string.w_missing
                    in s.links.ambiguous -> R.string.w_ambiguous
                    in s.links.excluded -> R.string.w_excluded
                    in s.links.unsupported -> R.string.w_unsupported
                    else -> 0
                }
                val toggle = { selected = if (checked) selected - i else selected + i }

                // Message body text (without attachment reference)
                val body = extractBodyText(m, file)
                val long = body.length > 1400
                var expanded by remember(i) { mutableStateOf(false) }

                MessageBubble(
                    mine = mine,
                    system = system,
                    groupPosition = groupPos,
                    showSenderName = showSenderName,
                    senderName = m.sender.orEmpty(),
                    timestamp = timestamp,
                    onClick = {
                        if (selected.isNotEmpty()) toggle()
                        else if (index != null) open(index, i)
                    },
                    onLongClick = toggle,
                    isSelected = checked,
                    content = {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            // Sender name (handled by MessageBubble when showSenderName=true)

                            // Media content
                            if (file != null) {
                                if (!file.isFile) {
                                    TextButton(onClick = { if (mediaTap(selected.isNotEmpty()) == MediaTap.TOGGLE_SELECTION) toggle() else open(index, i) }) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Icon(Icons.Rounded.CloudDownload, null, Modifier.size(20.dp))
                                            Text(
                                                if (mediaKind(file.name) == MediaKind.VOICE) tr(R.string.w_voice) else file.name,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                } else if (playing == file) {
                                    w2t.local.LocalPlayback(file, inline = true) {
                                        playing = null
                                        Toast.makeText(c, R.string.w_attachment_failed, Toast.LENGTH_SHORT).show()
                                    }
                                } else {
                                    MessageMediaContent(
                                        file = file,
                                        message = m,
                                        playing = playing,
                                        onError = { playing = null },
                                        onOpen = { open(index, i) },
                                        selected = checked,
                                        selecting = selected.isNotEmpty(),
                                        visualKinds = visualKinds,
                                        toggleSelection = toggle,
                                        isPreview = preview == index
                                    )
                                }
                            }

                            // Message text
                            if (body.isNotEmpty()) {
                                Text(
                                    if (long && !expanded) body.take(1400) + "…" else body,
                                    style = if (system) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge
                                )
                                if (long) {
                                    TextButton(onClick = { expanded = !expanded }) {
                                        Text(tr(if (expanded) R.string.cp_less else R.string.cp_show_more))
                                    }
                                }
                            }

                            // Missing attachment indicator
                            if (reason != 0) MissingAttachment(reason)

                            // Timestamp (handled by MessageBubble)
                        }
                    }
                )
            }
        }
        // Return to latest FAB (overlay inside content Box, no space reservation)
        ReturnToLatestFab(
            visible = showReturnToLatest.value && selected.isEmpty() && !media,
            onClick = {
                scope.launch {
                    val latest = latestVisiblePosition(visible, s.messages)
                    if (latest >= 0) messagesState.animateScrollToItem(latest)
                }
            }
        )
    } // closes else block
    } // closes Box(Modifier.weight(1f))

    // ===== SELECTION TOOLBAR =====
    if (selected.isNotEmpty() || media) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (media) {
            MediaGridSelectionToolbar(
                selected = selected,
                visible = visible,
                linkedMap = s.links.linked,
                scope = scope,
                onClearSelection = { selected = emptySet() },
                onToggleVisible = {
                    selected = toggleVisibleSelection(selected, visible.filter { it in s.links.linked })
                },
                onShare = {
                    val ids = selected.toList().sorted()
                    val items = shareOccurrences(selected, s.links.linked)
                    val attachments = items.map { it.attachment }.distinct()
                    scope.launch {
                        if (items.isNotEmpty()) {
                            if (attachments.size > 250) {
                                Toast.makeText(c, R.string.w_large, Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            try {
                                val files = vm.cloud.filesForShare(s, items)
                                val text = withContext(Dispatchers.IO) {
                                    buildString {
                                        for (id in ids) if (id !in s.links.linked) {
                                            val line = s.messages[id].text
                                            require(length + line.length + 1 <= 60000)
                                            appendLine(line)
                                        }
                                    }
                                }
                                sendCopies(c, files, text = text)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { Toast.makeText(c, R.string.w_attachment_error, Toast.LENGTH_SHORT).show() }
                            return@launch
                        }
                        val body = withContext(Dispatchers.IO) {
                            val out = StringBuilder()
                            for (i in ids) {
                                val m = s.messages[i]
                                if (out.length + m.text.length + m.time.length + m.sender.orEmpty().length + 4 > 60000) return@withContext null
                                out.append(m.time).append(' ').append(m.sender.orEmpty()).append(' ').appendLine(m.text)
                            }
                            out.toString()
                        }
                        if (body == null) Toast.makeText(c, R.string.w_large, Toast.LENGTH_SHORT).show()
                        else c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, body), null))
                    }
                }
            )
        } else {
            SelectionToolbar(
                selected = selected,
                visible = visible,
                messages = s.messages,
                linkedMap = s.links.linked,
                scope = scope,
                onClearSelection = { selected = emptySet() },
                onToggleVisible = {
                    selected = toggleVisibleSelection(selected, visible)
                },
                onShare = {
                    val ids = selected.toList().sorted()
                    val items = shareOccurrences(selected, s.links.linked)
                    val attachments = items.map { it.attachment }.distinct()
                    scope.launch {
                        if (items.isNotEmpty()) {
                            if (attachments.size > 250) {
                                Toast.makeText(c, R.string.w_large, Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            try {
                                val files = vm.cloud.filesForShare(s, items)
                                val text = withContext(Dispatchers.IO) {
                                    buildString {
                                        for (id in ids) if (id !in s.links.linked) {
                                            val line = s.messages[id].text
                                            require(length + line.length + 1 <= 60000)
                                            appendLine(line)
                                        }
                                    }
                                }
                                sendCopies(c, files, text = text)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { Toast.makeText(c, R.string.w_attachment_error, Toast.LENGTH_SHORT).show() }
                            return@launch
                        }
                        val body = withContext(Dispatchers.IO) {
                            val out = StringBuilder()
                            for (i in ids) {
                                val m = s.messages[i]
                                if (out.length + m.text.length + m.time.length + m.sender.orEmpty().length + 4 > 60000) return@withContext null
                                out.append(m.time).append(' ').append(m.sender.orEmpty()).append(' ').appendLine(m.text)
                            }
                            out.toString()
                        }
                        if (body == null) Toast.makeText(c, R.string.w_large, Toast.LENGTH_SHORT).show()
                        else c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, body), null))
                    }
                }
            )
        }
    }

    // ===== FULL-SCREEN MEDIA VIEWER =====
    preview?.let { index ->
        val file = s.media.getOrNull(index)
        if (file == null) preview = null else {
            val mime = when (val ext = file.extension.lowercase()) {
                "opus" -> "audio/opus"
                "m4a" -> "audio/mp4"
                "m4v" -> "video/mp4"
                "mov" -> "video/quicktime"
                "3gp" -> "video/3gpp"
                "heic" -> "image/heic"
                else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
            MediaViewer(
                file = file,
                displayName = s.exportName(index),
                onClose = { preview = null; previewRow = null },
                onShare = {
                    scope.launch {
                        try {
                            val archivalFile = vm.cloud.archivalFile(s, index, previewRow)
                            sendCopies(c, listOf(archivalFile), mime, displayName = s.exportName(index))
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            Toast.makeText(c, R.string.w_attachment_error, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                scope = scope,
                mimeType = mime
            )
        }
    }

    // ===== DIALOGS =====
    when (dialog) {
        "keep" -> Confirm(R.string.w_retain, R.string.w_keepbody, close) { close(); vm.load { vm.library.retain(s) } }
        "remove" -> Confirm(R.string.w_remove, R.string.w_removebody, close) { close(); vm.close(true) }
        "discard" -> Confirm(R.string.w_discard, R.string.w_discardbody, close) { close(); vm.close(false) }
        "sort" -> FilterBottomSheet(
            messages = s.messages,
            zone = s.zone,
            conversationId = s.conversationId,
            legacyTitle = s.title,
            filter = filter,
            visibleCount = visible.size,
            onFilterChange = { filter = it; positioned = false },
            onDismiss = close,
            onFromDateClick = { dialog = "calendarFrom" },
            onUntilDateClick = { dialog = "calendarUntil" }
        )
        "calendarFrom" -> {
            val picker = rememberDatePickerState(
                initialSelectedDateMillis = filter.from?.toEpochDay()?.times(86400000L)
                    ?: s.messages.lastOrNull()?.epochMillis?.let {
                        Instant.ofEpochMilli(it).atZone(ZoneId.of(s.zone)).toLocalDate().toEpochDay() * 86400000L
                    }
            )
            DatePickerDialog(
                onDismissRequest = close,
                confirmButton = {
                    TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                        val day = java.time.LocalDate.ofEpochDay(Math.floorDiv(picker.selectedDateMillis!!, 86400000L))
                        filter = filter.copy(from = day)
                        positioned = false
                        close()
                    }) { Text(tr(R.string.w_done)) }
                },
                dismissButton = {
                    TextButton(onClick = { filter = filter.copy(from = null); close() }) {
                        Text(tr(R.string.cf_any))
                    }
                }
            ) {
                DatePicker(state = picker)
            }
        }
        "calendarUntil" -> {
            val picker = rememberDatePickerState(
                initialSelectedDateMillis = filter.untilInclusive?.toEpochDay()?.times(86400000L)
                    ?: filter.from?.toEpochDay()?.times(86400000L)
                    ?: s.messages.lastOrNull()?.epochMillis?.let {
                        Instant.ofEpochMilli(it).atZone(ZoneId.of(s.zone)).toLocalDate().toEpochDay() * 86400000L
                    }
            )
            DatePickerDialog(
                onDismissRequest = close,
                confirmButton = {
                    TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                        val day = java.time.LocalDate.ofEpochDay(Math.floorDiv(picker.selectedDateMillis!!, 86400000L))
                        filter = filter.copy(untilInclusive = day)
                        positioned = false
                        close()
                    }) { Text(tr(R.string.w_done)) }
                },
                dismissButton = {
                    TextButton(onClick = { filter = filter.copy(untilInclusive = null); close() }) {
                        Text(tr(R.string.cf_any))
                    }
                }
            ) {
                DatePicker(state = picker)
            }
        }
        "identity" -> GlassAlertDialog(onDismissRequest = close,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column {
                        Text(tr(R.string.w_identity))
                        val names by produceState<List<String>>(emptyList()) {
                            value = withContext(Dispatchers.IO) { s.messages.mapNotNullTo(linkedSetOf()) { it.sender }.toList() }
                        }
                        names.forEach { name ->
                            TextButton(onClick = {
                                self = if (name == self) null else name
                                vm.library.setSelfName(s.conversationId, self)
                                close()
                            }) { Text(name) }
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = close) { Text(tr(R.string.w_done)) } })
        "backup" -> GlassAlertDialog(onDismissRequest = close,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column {
                        Text(tr(R.string.w_auto))
                        Text(
                            if (vm.cloud.status > 0) tr(vm.cloud.status) else tr(R.string.w_unverified),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }, confirmButton = { TextButton(onClick = close) { Text(tr(R.string.w_done)) } })
    }
}
