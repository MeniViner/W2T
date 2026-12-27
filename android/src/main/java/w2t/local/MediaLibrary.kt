package w2t.local

import com.drdisagree.teledrive.presentation.components.EmptyState
import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import com.drdisagree.teledrive.domain.model.BackupState
import com.drdisagree.teledrive.domain.model.DriveFile
import com.drdisagree.teledrive.domain.model.DriveFolder
import com.drdisagree.teledrive.domain.model.FileCategory
import com.drdisagree.teledrive.presentation.components.FileGridItem
import com.drdisagree.teledrive.presentation.components.FolderGridItem
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.*
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import android.widget.Toast
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected as chosen
import com.drdisagree.teledrive.presentation.gallery.components.DayHeaderRow
import com.drdisagree.teledrive.presentation.gallery.components.GalleryTabSelector
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import w2t.cloud.*

private fun isolate(value: String) = "\u2068$value\u2069"
private fun sizeText(context: android.content.Context, bytes: Long) =
    archiveSize(context, bytes)

private val groups = listOf(R.string.f_all,R.string.f_pictures,R.string.f_videos,R.string.f_sound,R.string.f_docs,
    R.string.f_gallery, R.string.w_voice, R.string.f_stickers, R.string.f_gifs, R.string.f_other)
private val locations = listOf(R.string.f_all,R.string.f_cloud,R.string.f_local_only,R.string.f_cloud_only,R.string.f_encrypted)
private val protectionNames = listOf(R.string.rc_files_any, R.string.rc_files_plain, R.string.f_encrypted)
private val orders = listOf(R.string.f_newest,R.string.f_oldest,R.string.f_largest,R.string.f_smallest,R.string.f_name,R.string.cf_type)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Summary(data: MediaCatalog, connected: Boolean) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var details by rememberSaveable { mutableStateOf(false) }
    val detailsLabel = tr(R.string.rc_storage_types)
    val palette = listOf(colors.primary, colors.tertiary, colors.secondary, colors.outline,
        colors.primaryContainer, colors.tertiaryContainer, colors.secondaryContainer, colors.inversePrimary)
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().semantics { contentDescription = detailsLabel }.clickable(onClickLabel = detailsLabel) { details = true }.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr(R.string.f_local), style = MaterialTheme.typography.titleSmall)
            Text(sizeText(context, data.localBytes), style = MaterialTheme.typography.headlineMedium)
            if (data.byType.isNotEmpty()) {
                Row(Modifier.fillMaxWidth()) {
                    data.segments(palette).forEach { (fraction, color) ->
                        Spacer(Modifier.weight(fraction).height(8.dp).background(color))
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    data.byType.forEachIndexed { i, (group, _) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Spacer(Modifier.size(12.dp).background(palette[i % palette.size], MaterialTheme.shapes.small))
                            Text(tr(groups[group.ordinal]), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
    if (details) GlassModalBottomSheet(onDismissRequest = { details = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(detailsLabel, style = MaterialTheme.typography.titleMedium)
            Text(tr(R.string.st_usage, data.local.size, sizeText(context, data.localBytes)))
            Text(tr(R.string.f_cloud) + " · " + (data.backedBytes?.let { sizeText(context, it) }
                ?: tr(if (connected) R.string.f_offline else R.string.f_unknown)))
            if (data.stale) Text(tr(R.string.rc_files_stale), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            if (data.reclaimableBytes > 0) Text(tr(R.string.f_reclaimable, sizeText(context, data.reclaimableBytes)),
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
            data.byType.forEachIndexed { index, (group, bytes) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.size(12.dp).background(palette[index % palette.size], MaterialTheme.shapes.small))
                    Text(tr(groups[group.ordinal]), Modifier.weight(1f))
                    Text(sizeText(context, bytes))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaLibrary(
    vm: ChatSession, cloud: CloudSession, initialFolder: String? = null, close: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val sharing = LocalMediaSharing.current
    val scope = rememberCoroutineScope()
    val tick = rememberFilterTick()
    val drive = cloud.bound
    val snackbar = remember(drive) { SnackbarHostState() }
    val resources = androidx.compose.ui.platform.LocalResources.current
    var reload by remember { mutableIntStateOf(0) }
    var folderId by rememberSaveable(initialFolder) { mutableStateOf(initialFolder) }
    var trash by rememberSaveable { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val fileList = rememberLazyGridState()
    var grid by rememberSaveable { mutableStateOf(true) }
    var data by remember(drive) { mutableStateOf(MediaCatalog(emptyList(),null)) }
    var error by remember(drive) { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var acting by remember { mutableStateOf(false) }
    val transitionScope = remember { java.util.UUID.randomUUID().toString() }
    var previewId by rememberSaveable(drive) { mutableStateOf<String?>(null) }
    // Documents are handed to another app. Never reopen that chooser after process restoration.
    var externalId by remember(drive) { mutableStateOf<String?>(null) }
    var displayedPhoto by remember(drive) { mutableStateOf<String?>(null) }
    var reader by retain(drive?.drive?.account, drive?.drive?.chatId, folderId) {
        mutableStateOf<Pair<Snapshot, Int>?>(null)
    }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var group by rememberSaveable(initialFolder) { mutableStateOf(if (initialFolder == null) Group.ALL else Group.GALLERY) }
    val gallery = group == Group.GALLERY
    var protection by rememberSaveable(drive) { mutableStateOf(FileProtection.ALL) }
    var location by rememberSaveable(drive) { mutableStateOf(Location.ALL) }
    var order by rememberSaveable { mutableStateOf(Ordering.NEWEST) }
    var menu by remember { mutableStateOf("") }
    val selectionMemory = retain(drive?.drive?.account, drive?.drive?.chatId, folderId) { FileSelectionMemory() }
    var selected by rememberSaveable(drive, folderId, stateSaver = selectionMemory.saver) { mutableStateOf(emptySet<String>()) }
    var deletion by remember(drive) { mutableStateOf("") }
    val batch by Exports.active.collectAsState()
    val unlocked = !acting && !cloud.busy && !cloud.syncingMedia && batch == null && !loading
    LaunchedEffect(drive,reload,cloud.revision,vm.records,vm.trashed) {
        loading = true
        try {
            data = withContext(Dispatchers.IO) { catalog(vm.app, vm.library, emptyList(), null, chatsOnly = true) }
            if (drive != null) {
                // A stalled remote inventory or a long-running transfer holding the
                // lock must not keep the local catalog in its initial loading state.
                val snapshot = kotlinx.coroutines.withTimeoutOrNull(30_000L) { cloud.inventory(drive) }
                    ?: throw java.io.IOException("Inventory unavailable")
                data = withContext(Dispatchers.IO) { catalog(vm.app, vm.library, emptyList(), snapshot, chatsOnly = true) }
                // An explicitly selected soft limit affects only recoverable cache files.
                val prefs = vm.app.getSharedPreferences("chat.import", 0)
                if (prefs.contains("imageLimit")) {
                    val candidates = withContext(Dispatchers.IO) {
                        val root = java.io.File(vm.app.cacheDir, "chat-media")
                        overBudget(data.rows.eligibleCopies().filter { it.target.startsWith(root) }, imageCacheLimit(vm.app))
                    }
                    for (row in candidates) {
                        cloud.verifyBackup(drive, checkNotNull(row.backup))
                        check(drive === cloud.bound)
                        withContext(Dispatchers.IO) { vm.library.evictVerified(row) }
                    }
                    if (candidates.isNotEmpty()) data = withContext(Dispatchers.IO) {
                        catalog(vm.app, vm.library, emptyList(), snapshot, chatsOnly = true)
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.f_remote_error }
        finally { loading = false }
    }
    val records = remember(vm.records, vm.trashed, cloud.revision, vm.folders.locked, vm.folders.folder, initialFolder) {
        (vm.records.filter(vm.library::isVisible) + vm.trashed.filter {
            vm.library.isInVisibleTrash(it) && vm.library.isRetained(it.conversationId)
        }).filter {
            it.conversationId !in vm.folders.locked ||
                (initialFolder == it.conversationId && vm.folders.folder == ChatFolder.LOCKED)
        }
    }
    val folder = records.firstOrNull { it.conversationId == folderId }
    var allFiles by rememberSaveable { mutableStateOf(false) }
    val atRoot = folderId == null && !searching && !allFiles && !trash
    val trashed = remember(vm.trashed, drive, vm.folders.locked) { vm.trashed.filter { it.conversationId !in vm.folders.locked && vm.library.showInTrash(it) } }
    val available = remember(data, records) {
        val ids = records.mapTo(mutableSetOf()) { it.conversationId }
        data.rows.filter { it.chat?.conversationId in ids }
    }
    val base = remember(available, folderId, query, location, order, protection, atRoot, trash) {
        if (atRoot || trash) emptyList() else available.filter { folderId == null || folderId == it.chat?.conversationId }
            .visibleFiles(query, Group.ALL, location, order, protection)
    }
    val categories = remember(base) { base.groupBy { it.group } }
    val sections = remember(base, categories, group, order) {
        when (group) {
            Group.GALLERY -> base.filter { it.group == Group.PICTURES || it.group == Group.VIDEOS }
                .gallerySections(order == Ordering.OLDEST)
            Group.ALL -> listOf(FileSection(null, base))
            else -> listOf(FileSection(null, categories[group].orEmpty()))
        }
    }
    val shown = remember(sections) { sections.flatMap { it.rows } }
    val photos = remember(shown) { shown.filter { it.group == Group.PICTURES || it.group == Group.VIDEOS } }
    val recent = remember(available) {
        available.asSequence().filter { it.date > 0 }.sortedByDescending { it.date }.take(5).toList()
    }
    val folders = remember(available) { available.groupBy { it.chat?.conversationId } }
    val folderSizes = remember(folders) { folders.mapValues { it.value.storageSize() } }
    val sortedRecords = remember(records, folderSizes, order) {
        when (order) {
            Ordering.OLDEST -> records.sortedBy { it.meta.optLong("last") }
            Ordering.NEWEST -> records.sortedByDescending { it.meta.optLong("last") }
            Ordering.NAME, Ordering.TYPE -> records.sortedBy { it.title.lowercase() }
            Ordering.LARGEST, Ordering.SMALLEST -> records.sortedBy { r ->
                (if (order == Ordering.LARGEST) -1 else 1) *
                    (folderSizes[r.conversationId] ?: 0L)
            }
        }
    }
    val selection = remember(shown, selected) { shown.visibleSelection(selected) }
    val canExport = !acting && !sharing.busy && batch == null && selection.isNotEmpty() &&
        (selection.all { it.local } || unlocked)
    val local = remember(selection) { selection.eligibleCopies() }
    LaunchedEffect(loading, available, shown, folderId, records, vm.libraryLoaded) {
        if (!loading && vm.libraryLoaded) {
            // Temporarily filtered occurrences remain selected for the same folder only.
            // All actions always consume the visible intersection in display order.
            if (selected.isNotEmpty()) selected = available.asSequence()
                .filter { it.id in selected && (folderId == null || it.chat?.conversationId == folderId) }
                .mapTo(mutableSetOf()) { it.id }
            if (previewId != null && shown.none { it.id == previewId }) previewId = null
            reader?.first?.let { current ->
                if (records.none { it.conversationId == current.conversationId && it.meta.optString("hash") == current.hash })
                    reader = null
            }
            if (externalId != null && shown.none { it.id == externalId }) externalId = null
            if (folderId != null && folder == null) {
                if (close != null) close() else folderId = null
            }
        }
    }
    fun action(refresh: Boolean = true, block: suspend () -> Unit) {
        if (acting) return
        acting = true
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.f_action_failed }
            finally { acting = false; if (refresh) { selected = emptySet(); reload++ } }
        }
    }
    fun toggle(row: MediaRow) {
        selected = if (row.id in selected) selected - row.id else selected + row.id
    }
    fun open(row: MediaRow) {
        when {
            selected.isNotEmpty() -> toggle(row)
            row.group == Group.DOCUMENTS || row.group == Group.OTHER -> externalId = row.id
            else -> previewId = row.id
        }
    }
    fun navigate(row: MediaRow) {
        scope.launch {
            if (fileList.layoutInfo.visibleItemsInfo.none { it.key == row.id }) {
                fileList.scrollToItem(sections.tileIndex(row.id, gallery) ?: return@launch)
            }
            previewId = row.id
        }
    }
    fun jumpToMessage(row: MediaRow) = action(refresh = false) {
        val (snapshot, item) = vm.resolveRow(row)
        if (vm.library.isVisible(checkNotNull(row.chat))) reader = snapshot to checkNotNull(item.message)
    }
    fun resetSearch() { query = ""; searching = false }
    fun back() {
        when {
            selected.isNotEmpty() -> selected = emptySet()
            searching -> resetSearch()
            trash -> trash = false
            close != null -> close()
            folderId != null && allFiles -> folderId = null
            else -> {
                folderId = null
                allFiles = false
                group = Group.ALL
                location = Location.ALL
                protection = FileProtection.ALL
            }
        }
    }
    BackHandler(selected.isNotEmpty() || !atRoot) { back() }
    GlassScaffold(snackbarHost = {
        GlassSnackbarHost(snackbar, Modifier.padding(bottom = if (close == null) LocalBottomBarInset.current else 0.dp))
    }, topBar = {
        ArchiveTopBar(
            navigationIcon = {
                if (!atRoot) ArchiveNavigationButton(onClick = ::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back)) }
            },
            title = { Text(if (selected.isNotEmpty()) tr(R.string.f_selected,selection.size)
                else if (trash) tr(R.string.w_chat_trash) else if (atRoot) tr(R.string.rc_files) else folder?.title ?: tr(R.string.f_all_files), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            actions = {
            if (selected.isNotEmpty()) {
                IconButton(onClick = { selected = shown.mapTo(mutableSetOf()) { it.id } }) {
                    Icon(Icons.Rounded.SelectAll,tr(R.string.f_select_all))
                }
                IconButton(enabled = canExport,
                    onClick = { sharing.start(selection) }) {
                    Icon(Icons.Rounded.Share, tr(R.string.w_share_files))
                }
                Box {
                    IconButton(onClick = { menu = "selection" }) { Icon(Icons.Rounded.MoreVert, tr(R.string.f_more)) }
                    GlassDropdownMenu(menu == "selection", { menu = "" }) {
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.Save, null) }, text = { Text(tr(R.string.rc_save)) }, enabled = canExport,
                            onClick = {
                                menu = ""
                                val id = selection.map { it.chat?.conversationId }.distinct().singleOrNull()
                                action {
                                    vm.saveRows(selection)
                                    scope.launch {
                                        val result = snackbar.showSnackbar(resources.getString(R.string.rc_saved),
                                            resources.getString(R.string.w_folder_open), duration = SnackbarDuration.Long)
                                        if (result == SnackbarResult.ActionPerformed && drive === cloud.bound &&
                                            !context.openSavedFolder(id)) error = R.string.f_action_failed
                                    }
                                }
                            })
                        val remote = selection.filter { !it.local && it.backup != null }
                        if (remote.isNotEmpty()) DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.Download, null) }, text = { Text(tr(R.string.f_download)) },
                            enabled = unlocked, onClick = {
                                menu = ""
                                action { for (row in remote) { check(drive === cloud.bound); vm.archival(row) } }
                            })
                        if (selection.size == 1 && selection.single().message != null && selection.single().chat?.let(vm.library::isVisible) == true) DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.ChatBubbleOutline, null) }, text = { Text(tr(R.string.f_jump_to_message)) },
                            onClick = { menu = ""; jumpToMessage(selection.single()) })
                        if (local.isNotEmpty()) DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.CleaningServices, null) }, text = { Text(tr(R.string.rc_files_free)) },
                            enabled = unlocked, onClick = { menu = ""; deletion = "local" })
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.Tune, null) }, text = { Text(tr(R.string.w_filters_sort)) }, onClick = { menu = "filter" })
                    }
                }
            } else if (!trash) {
                IconButton(onClick = { grid = !grid }) {
                    Icon(if (grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView, tr(R.string.f_layout))
                }
                IconButton(onClick={if (searching) resetSearch() else { searching=true; if (atRoot) allFiles = true }}) {
                    Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search,tr(R.string.f_search))
                }
            }
            if (!trash) {
                Box {
                    if (selected.isEmpty()) IconButton(onClick={menu="filter"}) {
                        Icon(Icons.Rounded.Tune,tr(R.string.w_filters_sort),tint=if(location==Location.ALL && protection==FileProtection.ALL) LocalContentColor.current else MaterialTheme.colorScheme.primary)
                    }
                    if (menu == "filter") {
                        var draftGroup by remember { mutableStateOf(group) }
                        var draftOrder by remember { mutableStateOf(order) }
                        var draftLocation by remember { mutableStateOf(location) }
                        var draftProtection by remember { mutableStateOf(protection) }
                        var draftFolder by remember { mutableStateOf(folderId) }
                        var pickFolder by remember { mutableStateOf(false) }
                        GlassModalBottomSheet({ menu = "" }) {
                            Text(tr(R.string.w_filters_sort), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
                            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                                Ordering.entries.filterNot {
                                    atRoot && it == Ordering.TYPE || gallery && it !in listOf(Ordering.NEWEST, Ordering.OLDEST)
                                }.forEach { option ->
                                    FilterRadio(tr(orders[option.ordinal]), option == draftOrder) { draftOrder = option }
                                }
                                HorizontalDivider()
                                if (folderId == null && close == null && records.isNotEmpty() && selected.isEmpty()) {
                                    DropdownMenuItem(text = { Text(tr(R.string.rc_files_chat)) },
                                        onClick = { pickFolder = !pickFolder }, leadingIcon = { Icon(Icons.Rounded.Folder, null) })
                                    if (pickFolder) {
                                        FilterRadio(tr(R.string.f_all_files), draftFolder == null) { draftFolder = null }
                                        sortedRecords.forEach { record ->
                                            FilterRadio(record.title, draftFolder == record.conversationId) { draftFolder = record.conversationId }
                                        }
                                    }
                                }
                                if (!gallery) Group.entries.filter { it != Group.GALLERY }.forEach { type ->
                                    FilterRadio(tr(groups[type.ordinal]), type == draftGroup) { draftGroup = type }
                                }
                                HorizontalDivider()
                                Location.entries.filterNot { it == Location.SECURE }.forEach { option ->
                                    FilterRadio(tr(locations[option.ordinal]), option == draftLocation, option == Location.ALL || data.remote != null) { draftLocation = option }
                                }
                                HorizontalDivider()
                                FileProtection.entries.forEach { option ->
                                    FilterRadio(tr(protectionNames[option.ordinal]), option == draftProtection, option == FileProtection.ALL || data.remote != null) { draftProtection = option }
                                }
                                HorizontalDivider()
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) }, text = { Text(tr(R.string.w_folder_open)) }, onClick = {
                                    menu = ""
                                    if (!context.openSavedFolder(folderId)) error = R.string.f_action_failed
                                })
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.Refresh, null) }, text={Text(tr(R.string.f_refresh))},enabled=!loading,onClick={menu="";error=0;reload++})
                            }
                            FilterButtons({
                                if (!gallery) draftGroup = Group.ALL
                                draftOrder = Ordering.NEWEST
                                draftProtection = FileProtection.ALL
                                draftLocation = Location.ALL
                            }) {
                                tick(draftFolder != folderId || draftGroup != group || draftOrder != order ||
                                    draftProtection != protection || draftLocation != location)
                                if (draftFolder != folderId || atRoot && (draftGroup != Group.ALL || draftLocation != Location.ALL ||
                                        draftProtection != FileProtection.ALL)) allFiles = true
                                folderId = draftFolder
                                group = draftGroup
                                order = draftOrder
                                protection = draftProtection
                                location = draftLocation
                                menu = ""
                            }
                        }
                    }
                }
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().padding(horizontal=16.dp)) {
            if (searching) com.drdisagree.teledrive.presentation.search.DriveSearchField(
                query,{query=it},tr(R.string.f_search))
            if (error != 0) TextButton(onClick={error=0;reload++}) { Text(tr(error)+" · "+tr(R.string.chat_retry)) }
            if (acting) LinearProgressIndicator(Modifier.fillMaxWidth())
            val rootList = rememberLazyGridState()
            val trashList = rememberLazyGridState()
            val list = if (atRoot) rootList else if (trash) trashList else fileList
            var anchor by rememberSaveable(drive, folderId) { mutableStateOf<String?>(null) }
            var offset by rememberSaveable(drive, folderId) { mutableIntStateOf(0) }
            LaunchedEffect(sections, gallery, grid, folderId, atRoot, trash, loading) {
                if (atRoot || trash || loading || shown.isEmpty()) return@LaunchedEffect
                // Restore by the occurrence key, never by the old page or by file name.
                val target = anchor?.let { sections.tileIndex(it, gallery) }
                // A filter can temporarily hide the anchor. Keep it until another
                // occurrence is scrolled into place or that revision leaves the library.
                val hidden = anchor?.takeIf { id -> target == null && available.any { it.id == id } }
                fileList.scrollToItem(target ?: 0, if (target == null) 0 else offset)
                snapshotFlow {
                    val first = fileList.firstVisibleItemIndex
                    if (first == 0) null else {
                        val item = fileList.layoutInfo.visibleItemsInfo.firstOrNull {
                            (it.key as? String)?.startsWith("chat/") == true
                        }
                        item?.let { it.key as String to if (it.index == first) fileList.firstVisibleItemScrollOffset else 0 }
                    }
                }.collect {
                    if (it == null && hidden != null && anchor == hidden) return@collect
                    anchor = it?.first
                    offset = it?.second ?: 0
                }
            }
            val gap = if (gallery) 4.dp else 8.dp
            LazyVerticalGrid(columns = when {
                trash || !grid -> GridCells.Fixed(1)
                gallery -> GridCells.Adaptive(48.dp * 2)
                atRoot -> GridCells.Adaptive(72.dp * 2)
                else -> GridCells.Adaptive(48.dp * 2)
            }, state = list, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = if (close == null) LocalBottomBarInset.current else 0.dp),
                verticalArrangement = Arrangement.spacedBy(gap),
                horizontalArrangement = Arrangement.spacedBy(gap)) {
                if (trash) {
                    items(trashed, key = { it.conversationId }) { record ->
                        ListItem(headlineContent = { Text(record.title) }, trailingContent = {
                            TextButton(enabled = unlocked && vm.library.canRestore(record),
                                onClick = { vm.restoreFromTrash(record) }) { Text(tr(R.string.w_chat_restore)) }
                        })
                    }
                    if (trashed.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        EmptyState(Icons.Rounded.DeleteOutline, tr(R.string.f_empty),
                            actionLabel = tr(R.string.w_back), onAction = ::back)
                    }
                } else if (atRoot) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        if (loading && data.rows.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else Column {
                            Summary(data, drive != null)
                            FileDestination(tr(R.string.f_all_files), Icons.Rounded.Collections) { allFiles = true }
                            FileDestination(tr(R.string.w_chat_trash), Icons.Rounded.DeleteOutline) { trash = true }
                            if (records.isEmpty() && available.isEmpty())
                                EmptyState(Icons.Rounded.FolderOpen, tr(R.string.f_empty))
                            if (records.isNotEmpty()) {
                                Text(tr(R.string.st_chats), style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp))
                            }
                        }
                    }
                    items(sortedRecords, key = { "folder/${it.conversationId}" }) { record ->
                        val openFolder = { folderId = record.conversationId; group = Group.ALL }
                        val contents = folders[record.conversationId].orEmpty()
                        val count = contents.size
                        val details = (if (vm.library.isRetained(record.conversationId)) tr(R.string.rc_retained) + " · " else "") +
                            (if (count == 1) tr(R.string.f_one) else tr(R.string.f_total, count)) +
                            (if (count > 0) " · " + (folderSizes[record.conversationId]?.let { sizeText(context, it) } ?: "—") else "")
                        if (grid) FolderGridItem(DriveFolder(record.conversationId, null, record.title,
                            isHidden = false, isArchived = false, isFavorite = false, trashedAt = null,
                            createdAt = record.created, modifiedAt = record.created, fileCount = count),
                            onClick = openFolder, onLongClick = openFolder, details = details, compact = true)
                        else ListItem(headlineContent = { Text(record.title) },
                            supportingContent = { Text(details) },
                            leadingContent = { Icon(Icons.Rounded.Folder, null) },
                            modifier = Modifier.clickable(onClick = openFolder))
                    }
                    if (recent.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(tr(R.string.files_recent), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                    }
                    items(recent, key = { "recent/${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { row ->
                        ListItem(headlineContent = { Text(row.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
                            supportingContent = { Text(row.chat?.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.clickable {
                                resetSearch()
                                location = Location.ALL
                                protection = FileProtection.ALL
                                group = Group.ALL
                                allFiles = true
                                open(row)
                            })
                    }
                } else {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            GalleryTabSelector(listOf(tr(R.string.f_all_files), tr(R.string.f_gallery)),
                                if (gallery) 1 else 0) { tab ->
                                group = if (tab == 0) Group.ALL else Group.GALLERY
                                if (tab == 1) {
                                    grid = true
                                    if (order != Ordering.OLDEST) order = Ordering.NEWEST
                                }
                            }
                            if (!gallery || location != Location.ALL || protection != FileProtection.ALL) {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (location != Location.ALL) InputChip(true, { location = Location.ALL },
                                        label = { Text(tr(locations[location.ordinal])) },
                                        trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(16.dp)) })
                                    if (protection != FileProtection.ALL) InputChip(true, { protection = FileProtection.ALL },
                                        label = { Text(tr(protectionNames[protection.ordinal])) },
                                        trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(16.dp)) })
                                    if (!gallery) Group.entries.filter { it != Group.GALLERY }.forEach { category ->
                                        val items = if (category == Group.ALL) base else categories[category].orEmpty()
                                        val size = remember(items) { items.storageSize() }?.let { sizeText(context, it) } ?: "—"
                                        val label = tr(groups[category.ordinal]) + " · " + items.size + " · " + size
                                        com.drdisagree.teledrive.presentation.search.components.SearchFilterChip(
                                            group == category, { group = category }, label)
                                    }
                                }
                            }
                        }
                    }
                    if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().padding(vertical=24.dp),contentAlignment=Alignment.Center) {
                            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else {
                                val filtered = query.isNotBlank() || group != Group.ALL ||
                                    location != Location.ALL || protection != FileProtection.ALL
                                EmptyState(
                                    Icons.Rounded.FolderOpen, tr(if (filtered) R.string.f_no_results else R.string.f_empty),
                                    actionLabel = tr(if (filtered) R.string.v5_reset else R.string.w_back),
                                    onAction = {
                                        if (!filtered) back() else {
                                            query = ""
                                            group = Group.ALL
                                            location = Location.ALL
                                            protection = FileProtection.ALL
                                        }
                                    }
                                )
                            }
                        }
                    }
                    sections.forEach { section ->
                        if (gallery) item(key = "day/${section.date}", span = { GridItemSpan(maxLineSpan) }) {
                            DayHeaderRow(section.date?.format(formatter)?.let(::ltrValue) ?: tr(R.string.rc_files_undated))
                        }
                        items(section.rows, key = { it.id }) { row ->
                            val label = if (row.group == Group.VOICE) tr(R.string.w_voice) else row.name
                            val marked = row.id in selected
                            if (grid) {
                                val mime = mediaMime(row.name)
                                val file = DriveFile(row.id, row.chat?.conversationId, label, row.bytes, mime,
                                    FileCategory.fromMimeType(mime, row.name), row.target.path.takeIf { row.local },
                                    row.backup?.file?.sha256, null, null, null, null,
                                    if (row.backup != null) BackupState.BACKED_UP else BackupState.NONE,
                                    isHidden = false, isArchived = false, isFavorite = false,
                                    isEncrypted = row.backup?.encrypted == true, width = row.decision?.width?.takeIf { it > 0 },
                                    height = row.decision?.height?.takeIf { it > 0 }, durationMs = row.decision?.durationMs?.takeIf { it > 0L },
                                    trashedAt = null, createdAt = row.date, modifiedAt = row.date, addedAt = row.date)
                                FileGridItem(file, marked, showFavorite = false, onClick = { open(row) }, onLongClick = { toggle(row) },
                                    compact = gallery, modifier = Modifier.semantics {
                                        chosen = marked
                                        if (gallery) contentDescription = label
                                    },
                                    thumbnail = { tile -> GalleryCover(row, cloud, tile, transitionScope, displayedPhoto == row.id) })
                            } else {
                                val subtitle = listOfNotNull(row.source.takeIf { it.isNotBlank() }?.let(::isolate),
                                    if (row.bytes > 0L) sizeText(context, row.bytes) else "—",
                                    row.originalDay()?.format(formatter)?.let(::ltrValue)).joinToString(" · ")
                                ListItem(
                                    modifier = Modifier.semantics { chosen = marked }
                                        .combinedClickable(onClick = { open(row) }, onLongClick = { toggle(row) }),
                                    colors=ListItemDefaults.colors(containerColor=if (marked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface),
                                    leadingContent={
                                        if (marked) Icon(Icons.Rounded.CheckCircle,null,Modifier.size(48.dp),tint=MaterialTheme.colorScheme.primary)
                                        else GalleryCover(row, cloud, Modifier.size(48.dp), transitionScope,
                                            displayedPhoto == row.id, showDuration = false)
                                    },
                                    headlineContent={Text(label,maxLines=1,overflow=TextOverflow.MiddleEllipsis)},
                                    supportingContent={Text(subtitle,maxLines=1,overflow=TextOverflow.Ellipsis)},
                                    trailingContent={
                                        Row(verticalAlignment=Alignment.CenterVertically) {
                                            Icon(when {
                                                marked -> Icons.Rounded.Check
                                                row.backup?.encrypted == true -> Icons.Rounded.Lock
                                                row.backup!=null -> Icons.Rounded.CloudDone
                                                !row.local -> Icons.Rounded.CloudOff
                                                else -> Icons.Rounded.Smartphone
                                            },tr(when {
                                                row.backup?.encrypted == true -> R.string.f_encrypted
                                                row.backup != null -> R.string.f_cloud
                                                !row.local -> R.string.w_unverified
                                                else -> R.string.f_local
                                            }),tint=MaterialTheme.colorScheme.primary,modifier=Modifier.size(16.dp))
                                            if (selected.isEmpty()) Box {
                                                IconButton(onClick={menu=row.id}) { Icon(Icons.Rounded.MoreVert,tr(R.string.f_more)) }
                                                GlassDropdownMenu(menu==row.id,{menu=""}) {
                                                    DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.CheckCircle, null) }, text={Text(tr(R.string.f_select))},onClick={menu="";toggle(row)})
                                                    if (row.message != null && row.chat?.let(vm.library::isVisible) == true) DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.ChatBubbleOutline, null) }, text = { Text(tr(R.string.f_jump_to_message)) },
                                                        onClick = { menu = ""; jumpToMessage(row) })
                                                    if (row.reclaimableBytes > 0) DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.CleaningServices, null) },
                                                        text = { Text(tr(R.string.rc_files_free)) }, enabled = unlocked,
                                                        onClick = { menu = ""; selected = setOf(row.id); deletion = "local" })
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
        }
    }
    reader?.takeIf { (chat, _) -> records.any {
        it.conversationId == chat.conversationId && it.meta.optString("hash") == chat.hash && vm.library.isVisible(it)
    } }?.let { (chat, row) ->
        com.drdisagree.teledrive.presentation.SlidePage({ reader = null }, slide = false) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                Reader(vm, chat, row) { reader = null }
            }
        }
    }
    (previewId ?: externalId)?.let { id -> shown.firstOrNull { it.id == id } }?.let { row ->
        val index = photos.indexOf(row)
        val before = photos.getOrNull(index - 1)
        val after = if (index >= 0) photos.getOrNull(index + 1) else null
        FilePreview(vm, row, { previewId = null; externalId = null }, transitionScope, { displayedPhoto = it },
            share = { sharing.start(listOf(row)) },
            save = {
                action(refresh = false) {
                    vm.saveRows(listOf(row))
                    Toast.makeText(context, R.string.rc_saved, Toast.LENGTH_SHORT).show()
                }
            },
            previous = before?.let { { navigate(it) } }, next = after?.let { { navigate(it) } },
            message = if (row.message != null && row.chat?.let(vm.library::isVisible) == true) ({
                previewId = null
                jumpToMessage(row)
            }) else null,
            gallery = { previewId = null; group = Group.GALLERY })
    }
    if (deletion.isNotEmpty()) {
        com.drdisagree.teledrive.presentation.ActionPage(
            onDismissRequest = { deletion = "" }, title = { Text(tr(R.string.rc_files_free)) },
            text = { Text(tr(R.string.rc_files_confirm, local.size, selection.size,
                sizeText(context, local.sumOf { it.reclaimableBytes }))) },
            confirmButton = {
                TextButton(enabled = unlocked && local.isNotEmpty(), onClick = {
                    deletion = ""
                    action {
                        val session = checkNotNull(drive)
                        var freed = 0L
                        try {
                            for (row in local) {
                                cloud.verifyBackup(session, checkNotNull(row.backup))
                                check(session === cloud.bound)
                                freed += withContext(Dispatchers.IO) {
                                    val size = row.target.length()
                                    check(vm.library.evictVerified(row))
                                    size
                                }
                            }
                        } finally {
                            if (freed > 0) Toast.makeText(context, resources.getString(R.string.rc_files_freed,
                                sizeText(context, freed)), Toast.LENGTH_LONG).show()
                        }
                    }
                }) { Text(tr(R.string.rc_files_free)) }
            },
            dismissButton = { TextButton(onClick = { deletion = "" }) { Text(tr(R.string.w_cancel)) } }
        )
    }
}

@Composable
private fun FileDestination(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, go: () -> Unit) {
    Surface(onClick = go, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null)
            Text(label, Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
        }
    }
}
