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
import com.drdisagree.teledrive.presentation.SlidePage
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import com.drdisagree.teledrive.presentation.settings.SettingsGroup
import w2t.local.ui.ConversationDetails
import w2t.local.ui.rememberConversationDetailsState
import w2t.local.ui.DetailsReturn
import w2t.local.ui.ReaderAnchor
import w2t.local.ui.ReaderView
import w2t.local.ui.MatchControls
import w2t.local.ui.pickerDay
import androidx.compose.runtime.retain.retain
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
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
import java.util.Locale
import kotlinx.coroutines.*
import w2t.chat.*
import w2t.cloud.ShareItem
import w2t.cloud.mediaDigest
import w2t.cloud.localVideo
import w2t.cloud.recoveredPreview
import w2t.cloud.OccurrenceVideoPlayer
import w2t.local.ui.ConversationHeader
import w2t.local.ui.ReaderIndex
import w2t.local.ui.ReaderRows
import w2t.local.ui.DateSeparator
import w2t.local.ui.FilterBottomSheet
import w2t.local.ui.MediaViewer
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

@Composable
internal fun mediaLabel(name: String): String = when (mediaKind(name)) {
    MediaKind.PHOTO -> tr(R.string.reader_photo)
    MediaKind.STICKER -> tr(R.string.reader_sticker)
    MediaKind.VIDEO -> tr(R.string.reader_video)
    MediaKind.VOICE -> tr(R.string.w_voice)
    MediaKind.GIF -> tr(R.string.cf_gif)
    MediaKind.AUDIO -> tr(R.string.cf_audio)
    else -> "\u2068${name.substringAfterLast('/')}\u2069"
}

@Composable
internal fun AttachmentTile(file: File, modifier: Modifier, select: (() -> Unit)? = null,
                            previewBytes: ByteArray? = null, displayName: String = file.name, open: () -> Unit) {
    val context = LocalContext.current
    val kind = remember(displayName) { mediaKind(displayName) }
    val local = file.isFile
    val description = mediaLabel(displayName)
    var failed by remember(file, local, previewBytes) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.combinedClickable(onClick = open, onLongClick = select), shape = if (kind == MediaKind.STICKER) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.medium,
        color = if (kind == MediaKind.STICKER) Color.Transparent else colors.surfaceContainerHighest) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) {
                Icon(Icons.Rounded.BrokenImage, tr(R.string.w_attachment_failed), Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            } else if (kind !in visualKinds || (!local && previewBytes == null)) {
                Icon(if (local) iconFor(displayName) else Icons.Rounded.CloudDownload,
                    description, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            } else {
                AsyncImage(
                    model = remember(file, context, local, previewBytes) {
                        ImageRequest.Builder(context).data(if (local) file else previewBytes)
                            .diskCachePolicy(CachePolicy.DISABLED).memoryCachePolicy(CachePolicy.DISABLED)
                            .networkCachePolicy(CachePolicy.DISABLED).build()
                    },
                    contentDescription = description, onError = { failed = true },
                    contentScale = if (kind == MediaKind.STICKER) ContentScale.Fit else ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                if (kind == MediaKind.VIDEO) {
                    Icon(Icons.Rounded.PlayArrow, tr(R.string.cloud_play), Modifier.size(24.dp)
                        .background(colors.surface.copy(alpha = 0.85f), androidx.compose.foundation.shape.CircleShape)
                        .padding(4.dp), tint = colors.onSurface)
                }
            }
        }
    }
}


private fun messageText(text: String, links: Boolean): AnnotatedString = buildAnnotatedString {
    append(text)
    if (links) for (link in messageLinks(text)) {
        addLink(LinkAnnotation.Url(link.url, TextLinkStyles(
            style = SpanStyle(textDecoration = TextDecoration.Underline)
        )), link.start, link.endExclusive)
    }
}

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

internal data class ReaderPosition(val filter: ChatFilter, val index: Int, val offset: Int,
                                   val query: String = "", val draft: ChatFilter? = null)

internal fun readerAnchor(visible: List<Int>, initialRow: Int?, latest: Int): Int =
    initialRow?.let(visible::indexOf)?.takeIf { it >= 0 } ?: latest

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
 * keeps one item per occurrence even when both are linked to the same bytes.
 */
internal fun shareOccurrences(selected: Set<Int>, linked: Map<Int, Int>): List<ShareItem> =
    selected.sorted().mapNotNull { row -> linked[row]?.let { ShareItem(it, row) } }

private data class ReaderMedia(
    val digest: String? = null,
    val duration: Long? = null,
    val bytes: Long? = null,
    val missing: Boolean = false
)

@Composable
private fun MissingAttachment(reason: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Rounded.BrokenImage, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
        Text(tr(reason), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun ColumnScope.Reader(vm: ChatSession, s: Snapshot, initialRow: Int? = null,
                                closeReader: () -> Unit = { vm.close(false) }) {
    val c = LocalContext.current
    val sharing = LocalMediaSharing.current
    DisposableEffect(s.conversationId) {
        val lease = vm.library.acquireReader(s.conversationId)
        onDispose { lease.close() }
    }
    val id = s.conversationId
    var pinned by remember(id) { mutableStateOf(vm.library.isPinned(id)) }
    var pinStatus by remember(id) { mutableStateOf(vm.library.pinStatus(id)) }
    var pinJob by remember(id) { mutableStateOf<Job?>(null) }
    val pinning = pinJob != null || pinStatus.active
    DisposableEffect(id, vm) {
        val preferences = c.getSharedPreferences("media-sync", 0)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "pin-progress/$id" || key == "pinning/$id" || key == "pinned/$id") {
                pinStatus = vm.library.pinStatus(id)
                pinned = vm.library.isPinned(id)
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val activeExport by Exports.active.collectAsState()
    var preview by retain(id, s.hash) { mutableStateOf<Int?>(null) }
    var previewRow by retain(id, s.hash) { mutableStateOf<Int?>(null) }
    var showDetails by rememberSaveable(id, s.hash) { mutableStateOf(false) }
    val detailsState = rememberConversationDetailsState(id, s.hash)
    var detailsReturn by retain(id, s.hash) { mutableStateOf<DetailsReturn?>(null) }
    var chosenRow by retain(id, s.hash) { mutableStateOf<Int?>(null) }
    var pendingAnchor by retain(id, s.hash) { mutableStateOf<ReaderAnchor?>(null) }
    fun available() = !s.saved || vm.records.any {
        it.conversationId == id && it.meta.optString("hash") == s.hash && vm.library.isVisible(it)
    }
    fun unavailable() = Toast.makeText(c, R.string.reader_missing_row, Toast.LENGTH_SHORT).show()
    var dialog by rememberSaveable(s.hash) { mutableStateOf("") }
    val restored = remember(id, s.hash) { vm.readerPosition?.takeIf { vm.current === s } }
    var filter by retain(id) { mutableStateOf(restored?.filter ?: ChatFilter()) }
    var draft by retain(id) { mutableStateOf(restored?.draft) }
    var searching by rememberSaveable(s.conversationId) { mutableStateOf(false) }
    var query by retain(id) { mutableStateOf(restored?.query.orEmpty()) }
    var matchIndex by rememberSaveable(s.conversationId) { mutableIntStateOf(0) }
    var playing by rememberSaveable(s.hash) { mutableStateOf<Int?>(null) }
    var playPosition by rememberSaveable(s.hash) { mutableLongStateOf(0L) }
    var launchAudio by remember(s.hash) { mutableStateOf(false) }
    var media by rememberSaveable(id, s.hash) { mutableStateOf(false) }
    var fresh by rememberSaveable(id, s.hash) { mutableStateOf(false) }
    var selected by retain(id, s.hash) { mutableStateOf(emptySet<Int>()) }

    val scope = rememberCoroutineScope()
    val drive = vm.cloud.bound
    var previousDrive by remember(id, s.hash) { mutableStateOf(drive) }
    LaunchedEffect(vm.records, drive, vm.statusRevision) {
        if (s.saved && vm.libraryLoaded && !available()) {
            if (vm.current === s || vm.records.any { it.conversationId == id }) unavailable()
            closeReader()
        }
    }
    LaunchedEffect(drive) {
        if (previousDrive !== drive) {
            previousDrive = drive
            preview = null
            previewRow = null
            playing = null
        }
    }
    var opening by remember(s.hash, drive) { mutableStateOf<ShareItem?>(null) }
    var resolved by remember(s.hash, drive) { mutableStateOf<File?>(null) }
    val references = remember(s.hash, id) {
        s.links.linked.keys + s.links.missing + s.links.ambiguous + s.links.unsupported + s.links.excluded
    }
    val locale = LocalConfiguration.current.locales[0]
    val dates = remember(locale, s.zone) { ReaderDates(ZoneId.of(s.zone), locale) }
    val messagesState = rememberLazyListState(restored?.index ?: 0, restored?.offset ?: 0)
    var positioned by rememberSaveable(s.conversationId) { mutableStateOf(restored != null) }
    var appliedFilter by remember(s.conversationId) { mutableStateOf(filter) }
    DisposableEffect(vm, s.hash) {
        onDispose {
            if (vm.current === s && positioned) {
                vm.readerPosition = ReaderPosition(filter, messagesState.firstVisibleItemIndex,
                    messagesState.firstVisibleItemScrollOffset, query, draft)
            }
        }
    }

    @Composable
    fun details(index: Int, row: Int): ReaderMedia = key(drive, s.hash, index, row, vm.cloud.revision) {
        val info by produceState(ReaderMedia()) {
            value = withContext(Dispatchers.IO) {
                val file = s.media[index]
                if (file.isFile) return@withContext ReaderMedia(bytes = file.length())
                val decision = s.occurrence(index, row)
                val digest = s.mediaDigest(index, row)
                val prefs = c.getSharedPreferences("media-sync", 0)
                val binding = prefs.getString("binding", null)
                val missing = binding != null && digest != null &&
                    digest in prefs.getStringSet("missing/$binding/$id", null).orEmpty()
                val bytes = decision?.bytes?.takeIf { it >= 0 }
                    ?: prefs.getLong("bytes/$binding/$digest", -1L).takeIf { it >= 0 }
                ReaderMedia(digest, decision?.durationMs, bytes, missing)
            }
        }
        info
    }
    @Composable
    fun thumbnail(index: Int, info: ReaderMedia): ByteArray? {
        if (info.missing || mediaKind(s.exportName(index)) !in visualKinds) return null
        return recoveredPreview(vm.cloud, info.digest)
    }
    fun open(index: Int, row: Int) {
        if (!available() || drive !== vm.cloud.bound || s.links.linked[row] != index) { unavailable(); return }
        playing = null
        playPosition = 0L
        opening = null
        resolved = null
        if (mediaKind(s.exportName(index)) in visualKinds) {
            preview = index
            previewRow = row
        } else opening = ShareItem(index, row)
    }

    suspend fun resolveForViewing(index: Int, row: Int?): File {
        val local = withContext(Dispatchers.IO) {
            if (!s.saved) s.media[index].takeIf { it.isFile }
            else {
                check(vm.library.acceptsTarget(s, s.media[index]))
                // The local-video check accepts only exact archived or original bytes,
                // and also finds C's durable offline occurrence without any network request.
                s.localVideo(index, row)
            }
        }
        val file = local ?: vm.cloud.archivalFile(s, index, row)
        check(drive === vm.cloud.bound && available())
        return file
    }

    // Opening a second item cancels the first. No delayed callback can start a stale player.
    LaunchedEffect(opening, drive) {
        val item = opening ?: return@LaunchedEffect
        try {
            val index = item.attachment
            val local = resolveForViewing(index, item.message)
            ensureActive()
            if (drive !== vm.cloud.bound || opening != item) return@LaunchedEffect
            resolved = local
            if (!media && mediaKind(s.exportName(index)) in setOf(MediaKind.AUDIO, MediaKind.VOICE)) {
                launchAudio = true
                playing = item.message
            } else {
                preview = index
                previewRow = item.message
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Toast.makeText(c, R.string.w_attachment_failed, Toast.LENGTH_SHORT).show() }
        finally { if (opening == item) opening = null }
    }

    LaunchedEffect(playing, s.hash, drive) {
        val row = playing ?: return@LaunchedEffect
        if (resolved != null) return@LaunchedEffect
        try {
            val local = resolveForViewing(s.links.linked.getValue(row), row)
            if (playing == row) resolved = local
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { playing = null }
    }
    val mediaState = rememberLazyGridState()
    val metadata by key(id, s.hash) {
        produceState<ReaderIndex?>(null) { value = withContext(Dispatchers.IO) { ReaderIndex.read(s.messages) } }
    }
    val participants = metadata?.participants.orEmpty()
    val automaticGroup = remember(participants) { w2t.chat.isGroupChat(participants) }
    val groupChoice = vm.groupOverride(id)
    val isGroup = groupChoice ?: automaticGroup
    var self by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, s.title, participants) {
        if (participants.isNotEmpty()) self = withContext(Dispatchers.IO) { vm.library.selfName(id, s.title, participants) }
    }

    val priorRows = remember(id) { mutableMapOf<Boolean, ReaderRows>() }
    val view = ReaderView(filter, media, fresh)
    val result by key(id, s.hash, view) { produceState<ReaderRows?>(null, metadata) {
        val index = metadata ?: return@produceState
        val requested = filter
        val grid = media
        val newOnly = fresh
        val old = priorRows[grid]
        val prepared = withContext(Dispatchers.Default) {
            index.prepare(requested, ZoneId.of(s.zone), s.links.linked) {
                (!grid || it in references) && (!newOnly || it >= s.previous)
            }
        }
        if (prepared.visible.isNotEmpty()) {
            val first = if (grid) mediaState.firstVisibleItemIndex else messagesState.firstVisibleItemIndex
            val offset = if (grid) mediaState.firstVisibleItemScrollOffset else messagesState.firstVisibleItemScrollOffset
            if (!positioned && !grid) {
                messagesState.requestScrollToItem(readerAnchor(prepared.visible, initialRow, prepared.latest))
                positioned = true
            } else if (old != null) {
                val previous = old.visible.getOrNull(first)?.let { index.relocated(old.index, it) }
                val anchor = previous?.let(prepared.visible::indexOf)?.takeIf { it >= 0 }
                val pos = anchor ?: if (requested.sort != appliedFilter.sort) prepared.latest else 0
                if (grid) mediaState.requestScrollToItem(pos, if (anchor == null) 0 else offset)
                else messagesState.requestScrollToItem(pos, if (anchor == null) 0 else offset)
            }
        }
        appliedFilter = requested
        priorRows[grid] = prepared
        value = prepared
    } }
    val visible = result?.visible.orEmpty()
    fun anchor(): ReaderAnchor? {
        val index = if (media) mediaState.firstVisibleItemIndex else messagesState.firstVisibleItemIndex
        val offset = if (media) mediaState.firstVisibleItemScrollOffset else messagesState.firstVisibleItemScrollOffset
        return visible.getOrNull(index)?.let { ReaderAnchor(it, offset) }
    }
    fun restore(destination: ReaderView, target: ReaderAnchor?) {
        filter = destination.filter
        media = destination.media
        fresh = destination.fresh
        pendingAnchor = target
    }
    LaunchedEffect(result, pendingAnchor) {
        val target = pendingAnchor ?: return@LaunchedEffect
        val position = result?.visible?.indexOf(target.row) ?: return@LaunchedEffect
        if (position < 0 || !available()) unavailable()
        else if (media) mediaState.requestScrollToItem(position, target.offset)
        else messagesState.requestScrollToItem(position, target.offset)
        pendingAnchor = null
    }
    fun returnToDetails() {
        if (!available()) { unavailable(); closeReader(); return }
        detailsReturn?.let {
            restore(it.view, it.anchor)
            chosenRow = it.previousHit
        }
        detailsReturn = null
        showDetails = true
        playing = null
        opening = null
    }
    fun leaveDetails() {
        showDetails = false
        if (!available()) { unavailable(); closeReader() }
    }
    fun goToMessage(row: Int) {
        if (!showDetails || !available() || row !in s.messages.indices) { unavailable(); return }
        val origin = DetailsReturn(view, anchor(), row, chosenRow)
        chosenRow = null
        detailsReturn = origin
        restore(origin.reveal(visible), ReaderAnchor(row))
        showDetails = false
    }

    fun mediaKey(index: Int, row: Int?) = "$id/${s.hash}/${row ?: "gallery"}/$index"
    fun adjacentPhoto(offset: Int): (() -> Unit)? {
        val row = previewRow ?: return null
        val photos = result?.photos ?: return null
        val anchor = photos.indexOf(row)
        val next = if (anchor >= 0) photos.getOrNull(anchor + offset) else null
        val attachment = next?.let(s.links.linked::get) ?: return null
        return { if (previewRow == row) open(attachment, next) }
    }
    LaunchedEffect(previewRow, result) {
        val row = previewRow ?: return@LaunchedEffect
        val position = visible.indexOf(row)
        if (position < 0) return@LaunchedEffect
        // Materialize a swiped-to source before the reverse shared transition.
        if (media) {
            if (mediaState.layoutInfo.visibleItemsInfo.none { it.index == position }) mediaState.scrollToItem(position)
        } else if (messagesState.layoutInfo.visibleItemsInfo.none { it.index == position }) {
            messagesState.scrollToItem(position)
        }
    }
    val latest = result?.latest ?: -1
    val found by key(result, query, searching) { produceState<List<Int>?>(null) {
        val rows = result ?: return@produceState
        val needle = query.trim()
        if (searching && needle.isNotEmpty()) {
            delay(150)
            value = withContext(Dispatchers.IO) { rows.matches(s.messages, needle) }
        }
    } }
    val matches = found.orEmpty()
    val matchPosition = matches.getOrNull(matchIndex)
    var searchOrigin by retain(id, s.hash) { mutableStateOf<ReaderAnchor?>(null) }
    var previewMatch by retain(id, s.hash) { mutableStateOf(false) }
    fun commitMatch(position: Int) {
        val row = visible.getOrNull(position) ?: return
        previewMatch = false
        searchOrigin = null
        chosenRow = row
        pendingAnchor = ReaderAnchor(row)
    }
    fun stepMatch(direction: Int) {
        if (matches.isEmpty()) return
        matchIndex = Math.floorMod(matchIndex + direction, matches.size)
        commitMatch(matches[matchIndex])
    }
    LaunchedEffect(found, previewMatch) {
        if (!previewMatch || matches.isEmpty()) return@LaunchedEffect
        if (matchIndex !in matches.indices) matchIndex = 0
        pendingAnchor = ReaderAnchor(visible[matches[matchIndex]])
        previewMatch = false
    }

    val close = { dialog = ""; draft = null }
    LaunchedEffect(selected.isNotEmpty(), media) {
        if (selected.isNotEmpty() || media) {
            playing = null
            opening = null
        }
    }
    LaunchedEffect(vm.cloud.status) {
        if (vm.cloud.status == R.string.chat_restore_failed) Toast.makeText(c, vm.cloud.status, Toast.LENGTH_SHORT).show()
    }

    val back = {
        when {
            opening != null -> opening = null
            selected.isNotEmpty() -> selected = emptySet()
            searching -> {
                searching = false
                previewMatch = false
                searchOrigin?.let { pendingAnchor = it }
                searchOrigin = null
            }
            detailsReturn != null -> returnToDetails()
            media -> media = false
            s.saved -> closeReader()
            else -> dialog = "discard"
        }
    }
    BackHandler(enabled = !showDetails && dialog.isEmpty() && preview == null) { back() }

    val showReturnToLatest = remember(latest, messagesState) {
        derivedStateOf {
            val items = messagesState.layoutInfo.visibleItemsInfo
            items.isNotEmpty() && shouldShowReturnToLatest(latest, items.first().index, items.last().index)
        }
    }

    var saving by remember { mutableStateOf(false) }
    fun save(items: List<ShareItem>) {
        if (saving || items.isEmpty()) return
        if (!available() || drive !== vm.cloud.bound) { unavailable(); return }
        saving = true
        scope.launch {
            try {
                vm.saveSelection(s, items)
                Toast.makeText(c, R.string.rc_saved, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(c, R.string.w_partial, Toast.LENGTH_SHORT).show() }
            finally { saving = false }
        }
    }
    fun send(copy: Boolean) {
        val rows = selected
        scope.launch {
            val items = shareOccurrences(rows, s.links.linked)
            val text = withContext(Dispatchers.Default) {
                selectedText(rows, s.messages, s.links.linked, includeAttribution = !copy && items.isEmpty())
            }
            when {
                !available() || drive !== vm.cloud.bound -> unavailable()
                text == null -> Toast.makeText(c, R.string.w_large, Toast.LENGTH_SHORT).show()
                copy -> {
                    val clip = android.content.ClipData.newPlainText(null, text)
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    c.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                    selected = emptySet()
                }
                items.isNotEmpty() -> sharing.start(s, items, text = text)
                else -> c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, text), null))
            }
        }
    }
    if (selected.isNotEmpty()) SelectionToolbar(
        selected, visible, s.links.linked, media,
        onClearSelection = { selected = emptySet() },
        onToggleVisible = {
            selected = toggleVisibleSelection(selected, if (media) visible.filter { it in s.links.linked } else visible)
        },
        onShare = { send(false) },
        onCopy = { send(true) },
        onSave = { save(shareOccurrences(selected, s.links.linked)) }
    ) else ConversationHeader(
        id = id, title = s.title, filtered = filter != ChatFilter() || fresh || media,
        searching = searching, query = query,
        onBack = back,
        onDetails = { if (!showDetails) returnToDetails() },
        onSearch = {
            if (!searching) {
                searchOrigin = anchor()
                chosenRow = null
                searching = true
                previewMatch = true
            }
        },
        onFilterClick = { dialog = "sort"; opening = null; playing = null },
        onJumpClick = { dialog = "calendar" },
        onQueryChange = {
            if (searchOrigin == null) searchOrigin = anchor()
            chosenRow = null
            query = it
            matchIndex = 0
            previewMatch = true
            if (it.isBlank()) pendingAnchor = searchOrigin
        },
        onSubmit = { matchPosition?.let(::commitMatch) }
    )
    if (!searching && selected.isEmpty() && detailsReturn != null) {
        TextButton(onClick = ::returnToDetails) { Text(tr(R.string.reader_return_details)) }
    }
    // Reset row: clears media view, new-only mode and active filters.
    if (!searching && detailsReturn == null && selected.isEmpty() && (media || fresh || filter != ChatFilter())) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { media = false; fresh = false; filter = ChatFilter() }) {
                Text(tr(R.string.w_all))
            }
            if (media) {
                IconButton(onClick = {
                    selected = toggleVisibleSelection(selected, visible.filter { it in s.links.linked })
                }) { Icon(Icons.Rounded.SelectAll, tr(R.string.cp_selection)) }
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
    val showMatches = searching && query.isNotBlank() && selected.isEmpty()
    val bottom = if (showMatches) 80.dp else 8.dp
    Box(Modifier.weight(1f).padding(horizontal = 16.dp)) {
        if (opening != null) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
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
                columns = GridCells.Adaptive(72.dp * 2),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = bottom)
            ) {
                gridItems(visible, key = { it }) { i ->
                    val message = s.messages[i]
                    val file = s.links.linked[i]?.let(s.media::get)
                    val checked = i in selected
                    val highlighted = if (searching) i == matchPosition?.let(visible::getOrNull) else i == chosenRow

                    Surface(
                        onClick = { selected = if (checked) selected - i else selected + i },
                        modifier = Modifier
                            .semantics { chosen = checked }
                            .then(if (checked) Modifier.border(4.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.large) else Modifier),
                        shape = MaterialTheme.shapes.large,
                        color = when {
                            checked -> MaterialTheme.colorScheme.primaryContainer
                            highlighted -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceContainer
                        }
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (file != null) {
                                val toggle = { selected = if (checked) selected - i else selected + i }
                                val index = s.links.linked.getValue(i)
                                val shared = com.drdisagree.teledrive.presentation.LocalSharedMedia.current
                                val tile = Modifier.fillMaxWidth().aspectRatio(1f)
                                val animated = if (shared != null && mediaKind(s.exportName(index)) == MediaKind.PHOTO) with(shared) {
                                    tile.sharedElementWithCallerManagedVisibility(rememberSharedContentState(mediaKey(index, i)),
                                        preview != index || previewRow != i)
                                } else tile
                                val info = details(index, i)
                                AttachmentTile(file, animated, toggle, thumbnail(index, info), s.exportName(index)) {
                                    if (selected.isNotEmpty()) toggle() else open(index, i)
                                }
                                if (info.missing) MissingAttachment(R.string.reader_cloud_missing)
                            } else MissingAttachment(when (i) {
                                in s.links.ambiguous -> R.string.w_ambiguous
                                in s.links.excluded -> R.string.w_excluded
                                in s.links.unsupported -> R.string.w_unsupported
                                else -> R.string.w_missing
                            })
                            Text(mediaLabel(message.attachment ?: file?.name.orEmpty()), maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                            Text(dates.format(message), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (message.epochMillis == null) Text(tr(R.string.w_undated), style = MaterialTheme.typography.labelSmall)
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                                Checkbox(checked, null)
                                Spacer(Modifier.width(8.dp))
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
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(top = 8.dp, bottom = bottom)
        ) {
            itemsIndexed(visible, key = { _, row -> row }) { pos, i ->
                val m = s.messages[i]
                val mine = sentByMe(m.sender, self)
                val system = m.sender == null
                val checked = i in selected
                val groupPos = result?.groups?.getOrNull(pos) ?: GroupPosition.SINGLE
                val prior = if (pos > 0) s.messages[visible[pos - 1]] else null
                val newDay = prior == null || dates.day(prior) != dates.day(m)
                val showSenderName = isGroup && !mine && !system && (newDay || groupPos == GroupPosition.SINGLE || groupPos == GroupPosition.FIRST)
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
                val body = remember(m, file) {
                    extractBodyText(m, file).ifBlank {
                        if (file == null && reason == 0) m.text.ifBlank { m.attachment.orEmpty() } else ""
                    }
                }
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
                        else if (searching && pos == matchPosition) commitMatch(pos)
                        else if (index != null) open(index, i)
                    },
                    onLongClick = toggle,
                    isSelected = checked,
                    mediaKind = index?.let { mediaKind(s.exportName(it)) },
                    searchMatch = if (searching) pos == matchPosition else i == (chosenRow ?: detailsReturn?.target),
                    content = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            // Media content
                            if (file != null) {
                                if (playing == i && selected.isEmpty() && resolved != null) {
                                    val audio = checkNotNull(resolved)
                                    DisposableEffect(i) {
                                        launchAudio = false
                                        onDispose { }
                                    }
                                    LocalPlayback(audio, inline = true, startAt = playPosition, autoStart = launchAudio,
                                        rememberPosition = { if (playing == i) playPosition = it }) {
                                        playing = null
                                        Toast.makeText(c, R.string.w_attachment_failed, Toast.LENGTH_SHORT).show()
                                    }
                                } else {
                                    val info = details(index, i)
                                    MessageMediaContent(
                                        file = file,
                                        timestamp = timestamp,
                                        displayName = s.exportName(index),
                                        previewBytes = thumbnail(index, info),
                                        videoDuration = info.duration,
                                        bytes = info.bytes,
                                        onOpen = { open(index, i) },
                                        selecting = selected.isNotEmpty(),
                                        visualKinds = visualKinds,
                                        toggleSelection = toggle,
                                        isPreview = preview == index && previewRow == i,
                                        transitionKey = mediaKey(index, i)
                                    )
                                    if (info.missing) MissingAttachment(R.string.reader_cloud_missing)
                                }
                            }

                            // Message text
                            if (body.isNotBlank()) {
                                Text(
                                    remember(body, expanded, selected.isEmpty()) {
                                        messageText(if (long && !expanded) body.take(1400) + "…" else body, selected.isEmpty())
                                    },
                                    style = (if (system) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
                                        .copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content)
                                )
                                if (long) {
                                    TextButton(onClick = { expanded = !expanded }) {
                                        Text(tr(if (expanded) R.string.cp_less else R.string.cp_show_more))
                                    }
                                }
                            }

                            // Missing attachment indicator
                            if (reason != 0) MissingAttachment(reason)
                            else if (file == null && body.isBlank()) {
                                Text(tr(R.string.reader_empty_export), style = MaterialTheme.typography.bodyMedium,
                                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)
                            }

                        }
                    }
                )
            }
        }
        // Return to latest FAB (overlay inside content Box, no space reservation)
        ReturnToLatestFab(
            visible = showReturnToLatest.value && selected.isEmpty() && !media && !showMatches,
            onClick = {
                scope.launch {
                    if (latest >= 0) messagesState.animateScrollToItem(latest)
                }
            }
        )
    } // closes else block
        if (showMatches) MatchControls(found?.size, matchIndex, ::stepMatch,
            Modifier.align(Alignment.BottomCenter).padding(8.dp))
    } // closes Box(Modifier.weight(1f))

    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Text(tr(R.string.reader_read_only), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    // ===== FULL-SCREEN MEDIA VIEWER =====
    preview?.let { index ->
        val file = s.media.getOrNull(index)
        if (file == null) preview = null else {
            val mime = when (val ext = s.exportName(index).substringAfterLast('.', "").lowercase()) {
                "opus" -> "audio/opus"
                "m4a" -> "audio/mp4"
                "m4v" -> "video/mp4"
                "mov" -> "video/quicktime"
                "3gp" -> "video/3gpp"
                "heic" -> "image/heic"
                else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
            val row = previewRow
            val occurrence = listOf(ShareItem(index, row))
            val dismiss: () -> Unit = {
                if (preview == index && previewRow == row) {
                    preview = null
                    previewRow = null
                    resolved = null
                    if (!available()) { unavailable(); closeReader() }
                }
            }
            val video = mediaKind(s.exportName(index)) == MediaKind.VIDEO
            val image = mediaKind(s.exportName(index)) in visualKinds && !video
            if (video && s.saved) OccurrenceVideoPlayer(vm.cloud, s, index, row, dismiss,
                { sharing.start(s, occurrence) }, { save(occurrence) },
                gallery = { dismiss(); detailsState.tab = DetailsTab.MEDIA; detailsState.group = Group.ALL; returnToDetails() },
                message = row?.let { target -> { dismiss(); pendingAnchor = ReaderAnchor(target) } },
                previous = adjacentPhoto(-1), next = adjacentPhoto(1))
            else MediaViewer(
                file = resolved ?: file,
                displayName = if (image) mediaLabel(s.exportName(index)) else s.exportName(index),
                onClose = dismiss,
                onShare = { sharing.start(s, occurrence) },
                onSave = { save(occurrence) },
                scope = scope,
                mimeType = mime,
                transitionKey = mediaKey(index, previewRow),
                previousPhoto = adjacentPhoto(-1),
                nextPhoto = adjacentPhoto(1),
                previewBytes = if (image && row != null) thumbnail(index, details(index, row)) else null,
                resolveImage = if (image && s.saved) suspend { resolveForViewing(index, row) } else null
            )
        }
    }

    fun togglePin() {
        if (!available()) { unavailable(); return }
        if (pinning) pinJob?.cancel()
        else {
            val remove = pinned
            pinJob = scope.launch {
                try {
                    val ok = if (remove) withContext(Dispatchers.IO) { vm.library.unpinOffline(id) }
                    else vm.library.pinOccurrences(id) { chat, i, row -> vm.cloud.archivalFile(chat, i, row) }
                    Toast.makeText(c, when {
                        !ok -> R.string.rc_pin_failed
                        remove -> R.string.rc_unpinned
                        else -> R.string.rc_pinned
                    }, Toast.LENGTH_LONG).show()
                } finally {
                    pinStatus = vm.library.pinStatus(id)
                    pinned = vm.library.isPinned(id)
                    pinJob = null
                }
            }
        }
    }
    if (showDetails) SlidePage(::leaveDetails, slide = false) {
        ConversationDetails(vm, s, participants, detailsState, ::leaveDetails, ::goToMessage,
            onBackup = { dialog = "backup" }) {
            SettingsGroup {
                add {
                    SettingsClickRow(tr(R.string.chat_type), { dialog = "chat-type" },
                        subtitle = tr(if (isGroup) R.string.chat_group else R.string.chat_person),
                        icon = if (isGroup) Icons.Rounded.Group else Icons.Rounded.Person)
                }
                add { SettingsClickRow(tr(R.string.w_choose_name), { dialog = "identity" },
                    subtitle = self, icon = Icons.Rounded.Person) }
                add(visible = media || references.isNotEmpty()) {
                    SettingsClickRow(tr(if (media) R.string.w_messages else R.string.reader_media_only),
                        { media = !media; leaveDetails() },
                        icon = if (media) Icons.AutoMirrored.Rounded.Chat else Icons.Rounded.PhotoLibrary)
                }
                add(visible = s.previous > 0) {
                    SettingsClickRow(tr(if (fresh) R.string.w_all else R.string.w_new),
                        { fresh = !fresh; leaveDetails() },
                        icon = if (fresh) Icons.Rounded.History else Icons.Rounded.FiberNew)
                }
                add(visible = s.saved && s.media.isNotEmpty()) {
                    val progress = listOfNotNull(
                        if (pinStatus.incomplete) tr(R.string.reader_incomplete) else null,
                        if (pinStatus.total > 0) tr(R.string.reader_pin_progress, pinStatus.done, pinStatus.total) else null,
                        if (pinStatus.neededBytes > 0) tr(R.string.reader_space,
                            archiveSize(c, pinStatus.neededBytes)) else null
                    ).joinToString(" · ").takeIf { it.isNotEmpty() }
                    SettingsClickRow(tr(when {
                        pinning -> R.string.share_pause
                        pinned -> R.string.rc_unpin
                        pinStatus.incomplete -> R.string.reader_resume
                        else -> R.string.rc_pin
                    }), ::togglePin, progress, icon = Icons.Rounded.OfflinePin, enabled = !pinning || pinJob != null)
                }
                add(visible = pinStatus.incomplete && !pinning && !pinned) {
                    SettingsClickRow(tr(R.string.rc_unpin), {
                        if (available()) scope.launch { withContext(Dispatchers.IO) { vm.library.unpinOffline(id) } }
                    }, icon = Icons.Rounded.RemoveCircleOutline)
                }
            }
            if (vm.current === s && s.saved) {
                Spacer(Modifier.height(16.dp))
                SettingsGroup {
                    add {
                        SettingsClickRow(tr(R.string.w_chat_move_to_trash), { dialog = "remove" },
                            titleColor = MaterialTheme.colorScheme.error, icon = Icons.Rounded.DeleteOutline,
                            enabled = !pinning && !vm.cloud.syncingMedia && activeExport == null)
                    }
                }
            }
        }
    }
    val impact by produceState<Result<RemovalScope>?>(null, dialog, id) {
        value = null
        if (dialog == "remove") value = withContext(Dispatchers.IO) { runCatching { vm.library.removalImpact(id) } }
    }
    // ===== DIALOGS =====
    when (dialog) {
        "keep" -> Confirm(R.string.w_retain, R.string.w_keepbody, close) { close(); vm.load { vm.library.retain(s) } }
        "remove" -> com.drdisagree.teledrive.presentation.ActionPage(
            onDismissRequest = close, title = { Text(tr(R.string.w_chat_move_to_trash)) },
            text = {
                Column {
                    Text(tr(R.string.rc_trash_notice, s.messages.size, s.media.size))
                    if (impact == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (impact?.isFailure == true) Text(tr(R.string.reader_scope_error))
                    impact?.getOrNull()?.shared?.takeIf { it > 0 }?.let { Text(tr(R.string.reader_shared, it)) }
                    if (s.media.isNotEmpty()) TextButton(enabled = impact?.isSuccess == true, onClick = { close(); if (vm.current === s && available()) vm.close(true, keepMedia = true) }) {
                        Text(tr(R.string.rc_retain))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = impact?.isSuccess == true, onClick = { close(); if (vm.current === s && available()) vm.close(true) }) {
                    Text(tr(if (s.media.isEmpty()) R.string.w_chat_move_to_trash else R.string.rc_trash_all))
                }
            },
            dismissButton = { TextButton(onClick = close) { Text(tr(R.string.w_cancel)) } }
        )
        "discard" -> Confirm(R.string.w_discard, R.string.w_discardbody, close) { close(); vm.close(false) }
        "sort" -> FilterBottomSheet(
            messages = metadata?.metadata ?: s.messages,
            zone = s.zone,
            conversationId = s.conversationId,
            legacyTitle = s.title,
            applied = filter,
            draft = draft,
            onDraftChange = { draft = it },
            acceptRow = { (!media || it in references) && (!fresh || it >= s.previous) },
            onFilterChange = { filter = it.copy(query = ""); matchIndex = 0; chosenRow = null },
            onDismiss = close
        )
        "calendar" -> {
            val picker = rememberDatePickerState()
            DatePickerDialog(onDismissRequest = close, confirmButton = {
                TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                    val day = pickerDay(checkNotNull(picker.selectedDateMillis))
                    val position = result?.days?.get(day)
                    if (position == null) Toast.makeText(c, R.string.reader_no_date, Toast.LENGTH_SHORT).show()
                    else commitMatch(position)
                    close()
                }) { Text(tr(R.string.w_done)) }
            }, dismissButton = {
                TextButton(onClick = close) { Text(tr(R.string.w_cancel)) }
            }) { DatePicker(state = picker) }
        }
        "chat-type" -> GlassAlertDialog(onDismissRequest = close,
            title = { Text(tr(R.string.chat_type)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr(R.string.chat_type_hint), style = MaterialTheme.typography.bodyMedium)
                    FilterRadio(tr(R.string.chat_auto), groupChoice == null) {
                        vm.changeGroup(id, null, automaticGroup)
                        close()
                    }
                    FilterRadio(tr(R.string.chat_person), groupChoice == false) {
                        vm.changeGroup(id, false, automaticGroup)
                        close()
                    }
                    FilterRadio(tr(R.string.chat_group), groupChoice == true) {
                        vm.changeGroup(id, true, automaticGroup)
                        close()
                    }
                }
            }, confirmButton = { TextButton(onClick = close) { Text(tr(R.string.w_cancel)) } })
        "identity" -> GlassAlertDialog(onDismissRequest = close,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column {
                        Text(tr(R.string.w_identity))
                        participants.forEach { name ->
                            TextButton(onClick = {
                                self = if (name == self) null else name
                                vm.library.setSelfName(s.conversationId, self)
                                close()
                            }) {
                                RadioButton(selected = name == self, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                Text(name)
                            }
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = close) { Text(tr(R.string.w_done)) } })
        "backup" -> {
            val record = vm.records.firstOrNull { it.conversationId == s.conversationId }
            if (record != null) ChatBackupDialog(vm, record, close)
            else LaunchedEffect(Unit) { close() }
        }
    }
}
