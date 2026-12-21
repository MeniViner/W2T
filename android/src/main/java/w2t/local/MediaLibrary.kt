package w2t.local

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.FileQuerySpec
import com.drdisagree.teledrive.presentation.components.glass.*
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import w2t.cloud.*

private fun isolate(value: String) = "\u2068$value\u2069"
private fun sizeText(context: android.content.Context, bytes: Long) =
    "\u2066" + Formatter.formatShortFileSize(context,bytes) + "\u2069"

private val groups = listOf(R.string.f_all,R.string.f_pictures,R.string.f_videos,R.string.f_sound,R.string.f_docs)
private val locations = listOf(R.string.f_all,R.string.f_cloud,R.string.f_local_only,R.string.f_cloud_only,R.string.f_encrypted)
private val orders = listOf(R.string.f_newest,R.string.f_oldest,R.string.f_largest,R.string.f_smallest,R.string.f_name)

@Composable
private fun Summary(data: MediaCatalog, connected: Boolean) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Surface(shape=MaterialTheme.shapes.extraLarge,color=colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                for (online in listOf(true,false)) {
                    val size = if (online) data.backedBytes else data.localBytes
                    val count = if (online) data.backed?.size else data.local.size
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            Icon(if (online) Icons.Rounded.CloudDone else Icons.Rounded.Smartphone,null,
                                Modifier.size(18.dp),tint=colors.primary)
                            Text(tr(if (online) R.string.f_cloud else R.string.f_local),style=MaterialTheme.typography.labelLarge)
                        }
                        Text(size?.let { sizeText(context,it) } ?: "—",
                            style=MaterialTheme.typography.headlineSmall, maxLines=1)
                        Text(if (count == null) tr(if (connected) R.string.f_offline else R.string.f_unknown)
                            else if (count==1) tr(R.string.f_one) else tr(R.string.f_total,count),style=MaterialTheme.typography.bodySmall,
                            color=colors.onSurfaceVariant)
                    }
                }
            }
            if (data.localBytes > 0) {
                val spans = remember(data) { data.local.groupBy { it.group }.mapValues { it.value.sumOf { row -> row.bytes } } }
                Row(Modifier.fillMaxWidth().padding(top=16.dp),horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                    val palette = listOf(colors.primary,colors.tertiary,colors.secondary,colors.outline)
                    Group.entries.drop(1).forEachIndexed { idx,key ->
                        val bytes = spans[key] ?: 0L
                        if (bytes > 0) Spacer(Modifier.weight(bytes.toFloat()/data.localBytes).height(7.dp)
                            .background(palette[idx],MaterialTheme.shapes.small))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaLibrary(vm: ChatSession, cloud: CloudSession) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drive = cloud.bound
    var reload by remember { mutableIntStateOf(0) }
    var data by remember(drive) { mutableStateOf(MediaCatalog(emptyList(),null)) }
    var error by remember(drive) { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var acting by remember { mutableStateOf(false) }
    var preview by remember(drive) { mutableStateOf<MediaRow?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var group by rememberSaveable { mutableStateOf(Group.ALL) }
    var location by rememberSaveable(drive) { mutableStateOf(Location.ALL) }
    var order by rememberSaveable { mutableStateOf(Ordering.NEWEST) }
    var menu by remember { mutableStateOf("") }
    var selected by remember(drive) { mutableStateOf(emptySet<String>()) }
    var upload by remember(drive) { mutableStateOf<MediaRow?>(null) }
    var deletion by remember(drive) { mutableStateOf("") }
    val batch by Exports.active.collectAsState()
    val unlocked = !acting && !cloud.busy && !cloud.syncingMedia && batch == null && !loading
    LaunchedEffect(drive,reload,cloud.revision,vm.records) {
        loading = true
        try {
            val legacy = cloud.files.observeFiles(FileQuerySpec()).first()
            data = withContext(Dispatchers.IO) { catalog(vm.app,vm.library,legacy,null) }
            if (drive != null) {
                val snapshot = cloud.inventory(drive)
                data = withContext(Dispatchers.IO) { catalog(vm.app,vm.library,legacy,snapshot) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.f_remote_error }
        finally { loading = false }
    }
    val shown = remember(data,query,group,location,order) { data.rows.filtered(query,group,location,order) }
    val selection = remember(shown,selected) { shown.filter { it.id in selected } }
    val local = selection.filter { it.local }
    val backups = selection.mapNotNull { it.backup }.distinctBy { it.messageId }
    fun action(block: suspend () -> Unit) {
        if (acting) return
        acting = true
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.f_action_failed }
            finally { acting = false; selected = emptySet(); reload++ }
        }
    }
    fun toggle(row: MediaRow) {
        selected = if (row.id in selected) selected - row.id else selected + row.id
    }
    fun open(row: MediaRow) {
        if (selected.isNotEmpty()) toggle(row)
        else if (row.local && row.target.isFile) preview = row
        else if (drive != null && row.backup != null) action {
            cloud.readBackup(drive,row.backup,row.target)
            if (drive === cloud.bound) preview = row
        }
    }
    fun resetSearch() { query = ""; searching = false }
    BackHandler(selected.isNotEmpty() || searching) {
        if (selected.isNotEmpty()) selected = emptySet() else resetSearch()
    }
    GlassScaffold(topBar = {
        TopAppBar(title = {
            GlassToolbarTitle { Text(if (selected.isEmpty()) tr(R.string.f_all_files) else tr(R.string.f_selected,selection.size)) }
        },actions = {
            if (selected.isNotEmpty()) {
                IconButton(onClick={selected = shown.map { it.id }.toSet()}) { Icon(Icons.Rounded.SelectAll,tr(R.string.f_select_all)) }
                Box {
                    IconButton(onClick={ menu = "delete" }, enabled = unlocked && selection.isNotEmpty()) {
                        Icon(Icons.Rounded.DeleteOutline,tr(R.string.f_delete))
                    }
                    GlassDropdownMenu(menu == "delete",{menu=""}) {
                        if (local.isNotEmpty()) DropdownMenuItem(text={Text(tr(R.string.f_from_device))},
                            onClick={menu="";deletion="local"})
                        if (backups.isNotEmpty()) DropdownMenuItem(text={Text(tr(R.string.f_from_cloud))},
                            onClick={menu="";deletion="cloud"})
                    }
                }
                IconButton(onClick={selected=emptySet()}) { Icon(Icons.Rounded.Close,tr(R.string.w_cancel)) }
            } else {
                IconButton(onClick={if (searching) resetSearch() else searching=true}) {
                    Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search,tr(R.string.f_search))
                }
                Box {
                    IconButton(onClick={menu="sort"}) { Icon(Icons.Rounded.SwapVert,tr(R.string.f_sort)) }
                    GlassDropdownMenu(menu=="sort",{menu=""}) {
                        Ordering.entries.forEach { option ->
                            DropdownMenuItem(text={Text(tr(orders[option.ordinal]))},onClick={ order=option;menu="" },
                                trailingIcon={ if (option == order) Icon(Icons.Rounded.Check,null) })
                        }
                    }
                }
                Box {
                    IconButton(onClick={menu="filter"}) {
                        Icon(Icons.Rounded.Tune,tr(R.string.f_filter),tint=if(location==Location.ALL) LocalContentColor.current else MaterialTheme.colorScheme.primary)
                    }
                    GlassDropdownMenu(menu=="filter",{menu=""}) {
                        Location.entries.forEach { option ->
                            DropdownMenuItem(text={Text(tr(locations[option.ordinal]))},onClick={location=option;menu=""},
                                enabled=option==Location.ALL || data.remote!=null,
                                trailingIcon={if (option == location) Icon(Icons.Rounded.Check,null)})
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text={Text(tr(R.string.f_refresh))},enabled=!loading,onClick={menu="";error=0;reload++})
                    }
                }
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).padding(horizontal=16.dp)
            .padding(bottom=LocalBottomBarInset.current)) {
            if (searching) com.drdisagree.teledrive.presentation.search.DriveSearchField(
                query,{query=it;selected=emptySet()},tr(R.string.f_search))
            if (error != 0) TextButton(onClick={error=0;reload++}) { Text(tr(error)+" · "+tr(R.string.chat_retry)) }
            if (acting) LinearProgressIndicator(Modifier.fillMaxWidth())
            val list = rememberLazyListState()
            LaunchedEffect(group,location,order,query) { list.scrollToItem(0) }
            LazyColumn(state=list,modifier=Modifier.fillMaxSize()) {
                if (!searching) item { Summary(data,drive!=null) }
                item {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical=10.dp),
                        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        if (location!=Location.ALL) InputChip(true,{location=Location.ALL;selected=emptySet()},
                            label={Text(tr(locations[location.ordinal]))},trailingIcon={Icon(Icons.Rounded.Close,null,Modifier.size(16.dp))})
                        Group.entries.forEach { category ->
                            com.drdisagree.teledrive.presentation.search.components.SearchFilterChip(
                                group==category,{ group=category;selected=emptySet() },tr(groups[category.ordinal]))
                        }
                    }
                }
                if (shown.isEmpty()) item {
                    Box(Modifier.fillMaxWidth().padding(vertical=42.dp),contentAlignment=Alignment.Center) {
                        if (loading) CircularProgressIndicator()
                        else Text(tr(if (query.isBlank() && group==Group.ALL && location==Location.ALL)
                            R.string.f_empty else R.string.f_no_results),color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(shown,key={it.id}) { row ->
                    val marked = row.id in selected
                    val subtitle = listOf(row.source.takeIf { it.isNotBlank() }?.let(::isolate),sizeText(context,row.bytes),
                        isolate(DateFormat.getDateInstance(DateFormat.SHORT).format(Date(row.date)))).filterNotNull().joinToString(" · ")
                    ListItem(
                        modifier = Modifier.combinedClickable(onClick={open(row)},onLongClick={toggle(row)}),
                        colors=ListItemDefaults.colors(containerColor=if (marked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface),
                        leadingContent={
                            if (marked) Icon(Icons.Rounded.CheckCircle,null,Modifier.size(46.dp),tint=MaterialTheme.colorScheme.primary)
                            else AttachmentTile(row.target,Modifier.size(46.dp)) { open(row) }
                        },
                        headlineContent={Text(row.name,maxLines=1,overflow=TextOverflow.Ellipsis)},
                        supportingContent={Text(subtitle,maxLines=1,overflow=TextOverflow.Ellipsis)},
                        trailingContent={
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Icon(when {
                                    marked -> Icons.Rounded.Check
                                    row.backup?.encrypted == true -> Icons.Rounded.Lock
                                    row.backup!=null -> Icons.Rounded.CloudDone
                                    else -> Icons.Rounded.Smartphone
                                },tr(when {
                                    row.backup?.encrypted == true -> R.string.f_encrypted
                                    row.backup != null -> R.string.f_cloud
                                    else -> R.string.f_local
                                }),tint=MaterialTheme.colorScheme.primary,modifier=Modifier.size(17.dp))
                                if (selected.isEmpty()) Box {
                                    IconButton(onClick={menu=row.id}) { Icon(Icons.Rounded.MoreVert,tr(R.string.f_more)) }
                                    GlassDropdownMenu(menu==row.id,{menu=""}) {
                                        DropdownMenuItem(text={Text(tr(R.string.f_select))},onClick={menu="";toggle(row)})
                                        if (row.local && row.backup==null && drive!=null && data.remote!=null)
                                            DropdownMenuItem(text={Text(tr(R.string.f_backup_now))},enabled=unlocked,
                                                onClick={menu="";upload=row})
                                        if (row.local) DropdownMenuItem(text={Text(tr(R.string.f_from_device))},enabled=unlocked,
                                            onClick={menu="";selected=setOf(row.id);deletion="local"})
                                        if (row.backup!=null) DropdownMenuItem(text={Text(tr(R.string.f_from_cloud))},enabled=unlocked,
                                            onClick={menu="";selected=setOf(row.id);deletion="cloud"})
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }
    preview?.let { row ->
        val chat = row.chat
        AttachmentPreview(row.target,row.name,{ preview=null }) {
            val snapshot = chat?.let { withContext(Dispatchers.IO) { vm.library.open(it) } }
            // The Files view has no message row, so the canonical occurrence of the slot applies.
            val index = snapshot?.positions?.indexOf(row.position)?.takeIf { it >= 0 }
                ?: row.position
            if (snapshot != null && index in snapshot.media.indices) {
                cloud.archivalFile(snapshot, index)
            } else row.target
        }
    }
    upload?.let { row ->
        com.drdisagree.teledrive.presentation.ActionPage(onDismissRequest={upload=null},title={Text(tr(R.string.f_backup_now))},
            text={Text(tr(if (cloud.encryptMedia) R.string.f_upload_secure else R.string.f_upload_plain,row.name))},
            confirmButton={TextButton(enabled=unlocked,onClick={
                upload=null
                action { cloud.backupFile(checkNotNull(drive),row.target) }
            }) { Text(tr(R.string.f_backup_now)) }},
            dismissButton={TextButton(onClick={upload=null}) {Text(tr(R.string.w_cancel))}})
    }
    if (deletion.isNotEmpty()) {
        val remote = deletion=="cloud"
        com.drdisagree.teledrive.presentation.ActionPage(onDismissRequest={deletion=""},title={Text(tr(if(remote) R.string.f_from_cloud else R.string.f_from_device))},
            text={
                val count = if (remote) backups.size else local.size
                val label = when {
                    count == 1 && remote -> R.string.f_cloud_single
                    count == 1 -> R.string.f_local_single
                    remote -> R.string.f_confirm_cloud
                    else -> R.string.f_confirm_local
                }
                Text(tr(label,count))
            },
            confirmButton={TextButton(enabled=unlocked && selection.isNotEmpty(),onClick={
                deletion=""
                action {
                    if (remote) cloud.removeBackups(checkNotNull(drive),backups)
                    else {
                        val ids = local.mapNotNull { it.legacyId }
                        if (ids.isNotEmpty()) checkNotNull(cloud.trash.moveFilesToTrash(ids).getOrNull())
                        withContext(Dispatchers.IO) {
                            // The confirmation page above is the deliberate deletion semantics.
                            for (row in local.filter { it.legacyId==null }) deleteLocal(vm.app,vm.library,row,confirmed = true)
                        }
                    }
                }
            }) {Text(tr(R.string.f_delete),color=MaterialTheme.colorScheme.error)}},
            dismissButton={TextButton(onClick={deletion=""}) {Text(tr(R.string.w_cancel))}})
    }
}
