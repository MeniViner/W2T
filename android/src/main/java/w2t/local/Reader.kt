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
import com.drdisagree.teledrive.presentation.LocalSharedMedia
import com.drdisagree.teledrive.presentation.search.DriveSearchField
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.selected as chosen
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.IconTooltip
import com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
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
    var positioned by rememberSaveable { mutableStateOf(false) }
    fun open(index: Int, row: Int? = null) {
        val file = s.media[index]
        if (file.isFile) show(index, row)
        else if (vm.cloud.bound != null) vm.cloud.restoreMedia(s,index,row) { show(index, row) }
        else Toast.makeText(c, R.string.chat_setup, Toast.LENGTH_SHORT).show()
    }
    val mediaState = rememberLazyGridState()
    var fresh by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable(stateSaver = selectedRows) { mutableStateOf(emptySet<Int>()) }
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
            f.apply(s.messages,s.zone).visible.filter { (!onlyMedia || it in references) &&
                (!onlyNew || it >= s.previous) }
        }
    }
    val visible = result.orEmpty()
    LaunchedEffect(result,media) {
        if (positioned && !media && visible.isNotEmpty() && filter != ChatFilter()) messagesState.scrollToItem(0)
        if (visible.isNotEmpty() && !media && !positioned) {
            messagesState.scrollToItem(if (filter == ChatFilter()) visible.lastIndex else 0)
            positioned = true
        }
    }
    val hidden = remember(result, selected) {
        if (selected.isEmpty() || result == null) 0 else selected.size - visible.count { it in selected }
    }
    val close = { dialog = "" }
    val exporting by Exports.active.collectAsState()
    LaunchedEffect(vm.cloud.status) {
        if (vm.cloud.status == R.string.chat_restore_failed) Toast.makeText(c,vm.cloud.status,Toast.LENGTH_SHORT).show()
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
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(top=10.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back)) }
        if (searching) {
            val focus = remember { androidx.compose.ui.focus.FocusRequester() }
            Box(Modifier.weight(1f)) {
                DriveSearchField(filter.query,{ filter = filter.copy(query = it) },tr(R.string.cf_search),
                    Modifier.focusRequester(focus))
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        } else Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(s.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (filter != ChatFilter()) Text(tr(R.string.cp_results,visible.size),
                style = MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!searching) IconButton(onClick = { searching = true }) {
            Icon(Icons.Rounded.Search,tr(R.string.cf_search))
        }
        IconButton(onClick = { dialog = if (searching) "calendar" else "sort" }) {
            if (searching) Icon(Icons.Rounded.CalendarMonth,tr(R.string.w_by_date))
            else Icon(Icons.Rounded.Tune,tr(R.string.w_filters_sort))
        }
        if (!searching) Box {
            var menu by remember { mutableStateOf(false) }
            IconButton(onClick={menu=true}) { Icon(Icons.Rounded.MoreVert,tr(R.string.cp_more)) }
            GlassDropdownMenu(menu,{menu=false}) {
                DropdownMenuItem(leadingIcon={Icon(Icons.Rounded.Person,null)},text={Text(tr(R.string.w_choose_name))},onClick={menu=false;dialog="identity"})
                if (references.isNotEmpty()) DropdownMenuItem(text={Text(tr(if(media) R.string.w_all else R.string.w_media))},
                    onClick={menu=false;playing = null; media=!media})
                if (s.previous > 0) DropdownMenuItem(text={Text(tr(if(fresh) R.string.w_all else R.string.w_new))},
                    onClick={menu=false;fresh=!fresh})
                DropdownMenuItem(enabled = false,onClick = {},text = {
                    if (s.media.isEmpty()) Text(tr(R.string.w_local))
                    else {
                        val state = remember(vm.cloud.bound,vm.cloud.revision,vm.cloud.currentUpload,vm.cloud.status,vm.cloud.failedMedia,s.conversationId) {
                            vm.cloud.backupStatus(s.conversationId)
                        }
                        Text(tr(state))
                    }
                },
                    leadingIcon = { Icon(if (s.media.isNotEmpty() && vm.cloud.backupStatus(s.conversationId) == R.string.backup_ready) Icons.Rounded.CloudDone else Icons.Rounded.CloudQueue,null) })
                if (s.saved && exporting == null && !vm.cloud.syncingMedia) DropdownMenuItem(text={Text(tr(R.string.w_remove),color=MaterialTheme.colorScheme.error)},
                    onClick={menu=false;dialog="remove"})
            }
        }
    }
    if (searching) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text(tr(R.string.cp_results,visible.size), Modifier.weight(1f),style=MaterialTheme.typography.labelMedium)
        filter.from?.let { day ->
            InputChip(true, { filter=filter.copy(from=null,untilInclusive=null) }, { Text(day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale))) },
                trailingIcon={ Icon(Icons.Rounded.Close,tr(R.string.w_clear)) })
        }
    }
    if (media || fresh || (!searching && filter != ChatFilter())) {
        TextButton(onClick={ media=false;fresh=false;filter=ChatFilter() }) { Text(tr(R.string.w_all)) }
    }
    if (media) {
        val unavailable = references.size - s.links.linked.size
        if (unavailable > 0) Text(tr(R.string.cp_unavailable,unavailable),style=MaterialTheme.typography.labelLarge)
    }
    if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (visible.isEmpty()) Text(tr(R.string.w_nothing), Modifier.align(Alignment.CenterHorizontally).padding(top = 20.dp),
        style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (media) LazyVerticalGrid(state = mediaState, columns=GridCells.Adaptive(145.dp),modifier=Modifier.weight(1f),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp),
        contentPadding=PaddingValues(vertical=8.dp)) {
        gridItems(visible,key={it}) { i ->
            val message=s.messages[i]
            val file=s.links.linked[i]?.let(s.media::get)
            val checked=i in selected
            Surface(onClick={selected=if(checked) selected-i else selected+i},
                modifier=Modifier.semantics { chosen=checked },
                shape=MaterialTheme.shapes.large,
                border=if(checked) BorderStroke(2.dp,MaterialTheme.colorScheme.primary) else null,
                color=if(checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    if (file != null) {
                        val toggle = { selected = if(checked) selected-i else selected+i }
                        AttachmentTile(file, Modifier.fillMaxWidth().height(110.dp), toggle) {
                            if (selected.isNotEmpty()) toggle() else open(s.links.linked.getValue(i), i)
                        }
                    } else MissingAttachment(when (i) {
                        in s.links.ambiguous -> R.string.w_ambiguous
                        in s.links.excluded -> R.string.w_excluded
                        in s.links.unsupported -> R.string.w_unsupported
                        else -> R.string.w_missing
                    })
                    Text("\u2068${message.attachment ?: message.text}\u2069",maxLines=2,
                        overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelLarge)
                    Text(dates.format(message), style=MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (message.epochMillis == null) Text(tr(R.string.w_undated), style = MaterialTheme.typography.labelSmall)
                    Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.heightIn(min=48.dp)) {
                        Checkbox(checked,null)
                        Spacer(Modifier.width(6.dp))
                        Text(message.sender ?: tr(R.string.w_system),maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
    } else LazyColumn(Modifier.weight(1f), state = messagesState, verticalArrangement = Arrangement.spacedBy(7.dp),
        contentPadding = PaddingValues(vertical = 8.dp)) {
        itemsIndexed(visible,key={ _,row -> row }) { pos,i ->
            val m = s.messages[i]
            val mine = sentByMe(m.sender, self)
            val colors = MaterialTheme.colorScheme
            val prior = if(pos>0) s.messages[visible[pos-1]] else null
            val newDay = prior == null || dates.day(prior) != dates.day(m)
            if (newDay) Box(Modifier.fillMaxWidth().padding(vertical=5.dp),contentAlignment=Alignment.Center) {
                Surface(shape=MaterialTheme.shapes.large,color=colors.surfaceContainerHigh) {
                    Text(dates.day(m) ?: tr(R.string.chat_date_fallback),Modifier.padding(horizontal=12.dp, vertical=5.dp),
                        style=MaterialTheme.typography.labelMedium)
                }
            }
            val index = s.links.linked[i]
            val file = index?.let(s.media::get)
            val system = m.sender == null
            val checked = i in selected
            val toggle = { selected = if (checked) selected-i else selected+i }
            val reason = when (i) {
                in s.links.missing -> R.string.w_missing
                in s.links.ambiguous -> R.string.w_ambiguous
                in s.links.excluded -> R.string.w_excluded
                in s.links.unsupported -> R.string.w_unsupported
                else -> 0
            }
            BoxWithConstraints(Modifier.fillMaxWidth(),contentAlignment=when {
                system -> Alignment.Center
                mine -> Alignment.CenterEnd
                else -> Alignment.CenterStart
            }) {
                Surface(modifier=Modifier.widthIn(max=maxWidth * 0.86f)
                    .semantics { chosen=checked }
                    .combinedClickable(onLongClick=toggle, onClick={
                        if(selected.isNotEmpty()) toggle() else if(index!=null) open(index, i)
                    }),
                    contentColor=when {
                        checked -> colors.onTertiaryContainer
                        mine && !system -> colors.onPrimaryContainer
                        else -> colors.onSurface
                    },
                    color=when {
                        checked -> colors.tertiaryContainer
                        system -> colors.surfaceContainerLow
                        mine -> colors.primaryContainer
                        else -> colors.surfaceContainerHigh
                    },
                    shape=androidx.compose.foundation.shape.RoundedCornerShape(
                        topStart=if(!mine && !system) 4.dp else 18.dp, topEnd=if(mine) 4.dp else 18.dp,
                        bottomStart=18.dp,bottomEnd=18.dp)) {
                    Column(Modifier.padding(horizontal=12.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                        if(!mine && !system && (newDay || prior.sender != m.sender))
                            Text(m.sender.orEmpty(), style=MaterialTheme.typography.labelLarge,color=colors.primary)
                        if(file!=null) {
                            if(!file.isFile) TextButton(onClick={open(index, i)}) {
                                Icon(Icons.Rounded.CloudDownload,null)
                                Text(if (mediaKind(file.name)==MediaKind.VOICE) tr(R.string.w_voice) else file.name,maxLines=1,overflow=TextOverflow.Ellipsis)
                            } else if (playing == file) {
                                LocalPlayback(file, inline = true) {
                                    playing = null
                                    Toast.makeText(c,R.string.w_attachment_failed,Toast.LENGTH_SHORT).show()
                                }
                            } else if(mediaKind(file.name) in visualKinds) {
                                val shared = LocalSharedMedia.current
                                val tile = Modifier.width(244.dp).height(186.dp)
                                val animated = if (shared == null || mediaKind(file.name)==MediaKind.VIDEO) tile else with(shared) {
                                    tile.sharedElementWithCallerManagedVisibility(rememberSharedContentState(file.path),preview != index)
                                }
                                AttachmentTile(file,animated,toggle) { if(selected.isEmpty()) open(index, i) else toggle() }
                            } else Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                Icon(if(mediaKind(file.name) in listOf(MediaKind.AUDIO,MediaKind.VOICE)) Icons.Rounded.PlayCircle else iconFor(file.name),
                                    tr(if (mediaKind(file.name) in listOf(MediaKind.AUDIO,MediaKind.VOICE)) R.string.cloud_play else R.string.w_attachment_open),Modifier.size(36.dp))
                                Text(if (mediaKind(file.name)==MediaKind.VOICE) tr(R.string.w_voice) else file.name,maxLines=2,overflow=TextOverflow.Ellipsis)
                            }
                        }
                        val body = if(file == null || m.attachment.isNullOrBlank()) m.text else
                            m.text.lineSequence().filterNot { line ->
                                line.contains(m.attachment.orEmpty()) && (mediaKind(file.name)==MediaKind.VOICE || line.endsWith(")") || line.startsWith("<attached:",true))
                            }.joinToString("\n").trim()
                        var expanded by remember { mutableStateOf(false) }
                        val long = body.length > 1400
                        if(body.isNotEmpty()) Text(if(long && !expanded) body.take(1400)+"…" else body,
                            style=if(system) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
                        if(long) TextButton(onClick={expanded=!expanded}) { Text(tr(if(expanded) R.string.cp_less else R.string.cp_show_more)) }
                        if(reason!=0) MissingAttachment(reason)
                        if(!system) Text(dates.time(m),Modifier.align(Alignment.End),style=MaterialTheme.typography.labelSmall,
                            color=LocalContentColor.current.copy(alpha=.78f))
                    }
                }
            }
        }
    }
    if (selected.isNotEmpty() || media) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (hidden > 0) Text(tr(R.string.reader_hidden, hidden),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            val select = tr(if (media) R.string.cp_selection else R.string.w_visible)
            IconTooltip(select) {
                IconButton(onClick = {
                    selected = selected + if (media) visible.filter { it in s.links.linked } else visible
                }, enabled = visible.isNotEmpty()) { Icon(Icons.Rounded.SelectAll, select) }
            }
            if (selected.isNotEmpty()) {
                IconTooltip(tr(R.string.w_clear)) {
                    IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Rounded.Close, tr(R.string.w_clear)) }
                }
                val shareLabel = tr(if (selected.any { it in s.links.linked }) R.string.w_share_files else R.string.w_share)
                Text(selected.size.toString(),style=MaterialTheme.typography.titleMedium,modifier=Modifier.weight(1f))
                IconTooltip(shareLabel) {
                    IconButton(onClick = {
                        val ids=selected.sorted()
                        val items = ids.mapNotNull { row -> s.links.linked[row]?.let { ShareItem(it, row) } }
                        val attachments = items.map { it.attachment }.distinct()
                        scope.launch {
                            if (items.isNotEmpty()) {
                                if (attachments.size > 250) {
                                    Toast.makeText(c,R.string.w_large,Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                try {
                                    val files = vm.cloud.filesForShare(s,items)
                                    val text = withContext(Dispatchers.IO) {
                                        buildString {
                                            for (id in ids) if (id !in s.links.linked) {
                                                val line = s.messages[id].text
                                                require(length + line.length + 1 <= 60000)
                                                appendLine(line)
                                            }
                                        }
                                    }
                                    sendCopies(c,files,text=text)
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { Toast.makeText(c,R.string.w_attachment_error,Toast.LENGTH_SHORT).show() }
                                return@launch
                            }
                            val body=withContext(Dispatchers.IO) {
                                val out=StringBuilder()
                                for (i in ids) {
                                    val m=s.messages[i]
                                    if (out.length+m.text.length+m.time.length+m.sender.orEmpty().length+4>60000) return@withContext null
                                    out.append(m.time).append(' ').append(m.sender.orEmpty()).append(' ').appendLine(m.text)
                                }
                                out.toString()
                            }
                            if (body==null) Toast.makeText(c,R.string.w_large,Toast.LENGTH_SHORT).show()
                            else c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT,body),null))
                        }
                    }) { Icon(Icons.Rounded.Share, shareLabel) }
                }
            }
        }
    }
    preview?.let { index ->
        val file = s.media.getOrNull(index)
        if (file == null) preview = null else AttachmentPreview(file, s.exportName(index), {
            preview = null; previewRow = null
        }) {
            // The viewer shares the full archival file for the occurrence it displays, never the
            // filename or the first message that happens to reference the same bytes.
            vm.cloud.archivalFile(s, index, previewRow)
        }
    }
    when (dialog) {
        "keep" -> Confirm(R.string.w_retain,R.string.w_keepbody,close) { close(); vm.load { vm.library.retain(s) } }
        "remove" -> Confirm(R.string.w_remove,R.string.w_removebody,close) { close(); vm.close(true) }
        "discard" -> Confirm(R.string.w_discard,R.string.w_discardbody,close) { close(); vm.close(false) }
        "sort" -> com.drdisagree.teledrive.presentation.components.glass.GlassModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=22.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(tr(R.string.w_filters_sort), Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick=close) { Text(tr(R.string.w_done)) }
                }
                Text(tr(R.string.cp_results,visible.size),style=MaterialTheme.typography.labelLarge)
                FilterControls(s.messages,s.zone,s.conversationId,s.title,filter) { filter=it; positioned=false }
                Spacer(Modifier.height(16.dp))
            }
        }
        "calendar" -> {
            val picker = rememberDatePickerState(initialSelectedDateMillis = filter.from?.toEpochDay()?.times(86400000L)
                ?: s.messages.lastOrNull()?.epochMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneId.of(s.zone)).toLocalDate().toEpochDay()*86400000L })
            DatePickerDialog(onDismissRequest = close,confirmButton = {
                TextButton(enabled=picker.selectedDateMillis!=null,onClick={
                    val day = java.time.LocalDate.ofEpochDay(Math.floorDiv(picker.selectedDateMillis!!,86400000L))
                    filter = filter.copy(from=day,untilInclusive=day)
                    positioned = false
                    close()
                }) { Text(tr(R.string.w_done)) }
            },dismissButton={ TextButton(onClick={filter=filter.copy(from=null,untilInclusive=null);close()}) {Text(tr(R.string.cf_any))} }) {
                DatePicker(state = picker)
            }
        }
        "identity" -> GlassAlertDialog(onDismissRequest = close,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column {
                        Text(tr(R.string.w_identity))
                        val names by produceState<List<String>>(emptyList()) {
                            value=withContext(Dispatchers.IO){ s.messages.mapNotNullTo(linkedSetOf()) { it.sender }.toList() }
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
            },confirmButton = { TextButton(onClick = close) { Text(tr(R.string.w_done)) } })
    }
}
