package w2t.local

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import w2t.account.ChatConnection
import w2t.account.LocalChatConnection
import w2t.account.LocalLoginOnline
import com.drdisagree.teledrive.presentation.navigation.LocalOpenAccount
import w2t.local.ui.ConversationAvatar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.drdisagree.teledrive.presentation.platform.LocalDeviceOwnerGate
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.drdisagree.teledrive.presentation.components.ConfirmDialog
import com.drdisagree.teledrive.presentation.components.glass.GlassScaffold
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import com.drdisagree.teledrive.presentation.components.glass.GlassModalBottomSheet


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Chats(vm: ChatSession, cloud: w2t.cloud.CloudSession) {
    val connection = LocalChatConnection.current
    val openAccount = LocalOpenAccount.current
    val accountAction = connection.action()
    val conversationList = rememberLazyListState()
    var history by rememberSaveable { mutableStateOf(false) }
    val batch by Exports.active.collectAsState()
    val failed by Exports.failed.collectAsState()
    val completed by Exports.completed.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) vm.receive(it)
    }
    var chooseSource by rememberSaveable { mutableStateOf(false) }
    if (chooseSource && vm.sources.isEmpty() && !vm.busy) {
        val context = androidx.compose.ui.platform.LocalContext.current
        var missing by rememberSaveable { mutableStateOf(false) }
        GlassModalBottomSheet({ chooseSource = false }) {
            Text(tr(R.string.v5_import), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
            com.drdisagree.teledrive.presentation.settings.SettingsGroup {
                add {
                    com.drdisagree.teledrive.presentation.settings.SettingsClickRow(tr(R.string.v5_file), {
                        chooseSource = false
                        picker.launch(arrayOf("*/*"))
                    }, icon = Icons.Rounded.FolderOpen)
                }
                add {
                    com.drdisagree.teledrive.presentation.settings.SettingsClickRow(tr(R.string.v5_whatsapp), {
                        val intent = listOf("com.whatsapp", "com.whatsapp.w4b").firstNotNullOfOrNull {
                            context.packageManager.getLaunchIntentForPackage(it)
                        }
                        if (intent == null) missing = true else try {
                            context.startActivity(intent)
                            chooseSource = false
                        } catch (_: android.content.ActivityNotFoundException) { missing = true }
                        catch (_: SecurityException) { missing = true }
                    }, tr(if (missing) R.string.v5_unavailable else R.string.v5_export), icon = Icons.Rounded.Share)
                }
            }
            TextButton({ chooseSource = false }, Modifier.fillMaxWidth()) { Text(tr(R.string.w_cancel)) }
        }
    }
    val query = vm.query
    val searchFocus = remember { FocusRequester() }
    var detail by remember(cloud.bound) { mutableStateOf<String?>(null) }

    val folders = vm.folders
    val folder = folders.folder
    val home = folder == ChatFolder.HOME
    val gate = LocalDeviceOwnerGate.current
    val verify = tr(R.string.chat_verify)
    val lockedLabel = tr(R.string.chat_locked)
    val context = androidx.compose.ui.platform.LocalContext.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var actions by remember(folder) { mutableStateOf<String?>(null) }
    val all = remember(vm.records, cloud.revision) { vm.records.filter(vm.library::isVisible) }
    val visibleRecords = remember(all, folders.locked, folders.archived, folder) {
        all.filter { folders.includes(it.conversationId) }
    }
    val archiveCount = remember(all, folders.locked, folders.archived) {
        all.count { it.conversationId in folders.archived && it.conversationId !in folders.locked }
    }
    DisposableEffect(vm) { onDispose { vm.leaveLocked() } }
    fun authenticate(confirmed: () -> Unit) {
        gate.require(lockedLabel, verify, { reason ->
            if (reason != null) android.widget.Toast.makeText(context, reason, android.widget.Toast.LENGTH_LONG).show()
        }) {
            if (scope.isActive && owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) confirmed()
        }
    }
    var byName by rememberSaveable { mutableStateOf(false) }
    var pendingOnly by rememberSaveable { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    fun navigate(target: ChatFolder) {
        vm.clearSearch()
        vm.groupTab = null
        pendingOnly = false
        folders.enter(target)
    }
    LaunchedEffect(folder, vm.groupTab, folders.favorites, vm.searchOpen, folders.kind, query) {
        if (vm.current == null && (conversationList.firstVisibleItemIndex != 0 || conversationList.firstVisibleItemScrollOffset != 0))
            conversationList.scrollToItem(0)
    }
    // Cloud progress can refresh record metadata many times without changing any searchable field.
    val searchable = remember(visibleRecords) {
        visibleRecords.map { record ->
            listOf(record.conversationId, record.meta.optString("hash"), record.title,
                record.meta.optString("transcript"), record.zone(), record.meta.optBoolean("dayFirst"))
        }
    }
    val result = key(query, searchable) {
        produceState<SearchResults?>(null) {
            if (query.isNotBlank()) {
                delay(180)
                value = withContext(Dispatchers.IO) { vm.search.find(visibleRecords, query) }
            }
        }.value
    }
    val searching = query.isNotBlank() && result == null
    val matches = remember(visibleRecords, query, result, byName, pendingOnly, cloud.revision,
        vm.statusRevision, cloud.bound, cloud.currentUpload, cloud.transferStage, cloud.waitingForNetwork,
        cloud.status, cloud.busy, cloud.failedMedia) {
        val matches = visibleRecords.filter { record ->
            (query.isBlank() || result?.hits?.containsKey(record.conversationId) == true) &&
                (!pendingOnly || cloud.backupStatus(record.conversationId) !in setOf(R.string.backup_ready, R.string.st_synced))
        }
        if (byName) matches.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        else matches.sortedByDescending { it.meta.optLong("last", it.created) }
    }
    val groups by remember(visibleRecords, vm) {
        derivedStateOf {
            visibleRecords.filter { record ->
                vm.groupOverride(record.conversationId) ?: w2t.chat.isGroupChat(record.participants())
            }.mapTo(hashSetOf()) { it.conversationId }
        }
    }
    val groupTab = vm.groupTab.takeIf { vm.splitChats }
    val kind = folders.kind
    val shown = remember(matches, groups, groupTab, folders.favorites, folders.starred, vm.searchOpen, kind) {
        if (vm.searchOpen) matches.filter { kind == null || kind.matches(it) }
        else matches.filter {
            (!folders.favorites || it.conversationId in folders.starred) &&
                (groupTab == null || (it.conversationId in groups) == groupTab)
        }
    }
    var showTrash by rememberSaveable { mutableStateOf(false) }
    val trash = remember(vm.trashed, cloud.revision, folders.locked) {
        vm.trashed.filter { it.conversationId !in folders.locked && vm.library.showInTrash(it) }
    }
    BackHandler(!home && vm.current == null) { navigate(ChatFolder.HOME) }
    BackHandler(showTrash) { showTrash = false }
    val current = vm.current
    val snap = current?.takeIf { !it.saved || all.any { record -> record.conversationId == it.conversationId && folders.accessible(it.conversationId) } }
    LaunchedEffect(current, cloud.revision) {
        if (current?.saved == true && snap == null) vm.close(false)
    }
    LaunchedEffect(vm.sources, vm.imported) {
        if (vm.sources.isNotEmpty() || vm.imported != null) {
            chooseSource = false
            history = false
            showTrash = false
            vm.clearSearch()
            pendingOnly = false
            folders.favorites = false
            if (vm.sources.isNotEmpty() && vm.review == null) navigate(ChatFolder.HOME)
        }
    }
    LaunchedEffect(vm.imported, visibleRecords, shown, vm.busy, snap) {
        val id = vm.imported ?: return@LaunchedEffect
        if (!folders.includes(id)) {
            vm.imported = null
            return@LaunchedEffect
        }
        if (groupTab != null && visibleRecords.any { it.conversationId == id } && groupTab != (id in groups)) {
            vm.groupTab = id in groups
            return@LaunchedEffect
        }
        val index = shown.indexOfFirst { it.conversationId == id }
        if (!vm.busy && snap == null && index >= 0) {
            conversationList.scrollToItem(index + 1)
            vm.imported = null
        }
    }
    BackHandler(vm.searchOpen && snap == null) { vm.clearSearch() }
    BackHandler((vm.busy && snap == null) || batch?.automatic == false) {}
    val library = !history && snap == null && vm.sources.isEmpty() && batch?.automatic != false && !vm.busy
    val tick = rememberFilterTick()
    if (options) {
        var name by remember { mutableStateOf(byName) }
        var pending by remember { mutableStateOf(pendingOnly) }
        GlassModalBottomSheet({ options = false }) {
            Text(tr(R.string.w_filters_sort), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
            FilterRadio(tr(R.string.f_newest), !name) { name = false }
            FilterRadio(tr(R.string.f_name), name) { name = true }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(pending, role = Role.Checkbox) { pending = it }.padding(horizontal = 16.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(pending, onCheckedChange = null)
                Text(tr(R.string.w_pending_only), Modifier.padding(start = 8.dp))
            }
            FilterButtons({ name = false; pending = false }) {
                tick(byName != name || pendingOnly != pending)
                byName = name; pendingOnly = pending; options = false
            }
        }
    }
    GlassScaffold(topBar = {
        if (library && vm.searchOpen) {
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp)) {
                SearchWithFilter({ options = true }) {
                    TextField(query, { vm.query = it },
                        modifier = Modifier.weight(1f).focusRequester(searchFocus),
                        shape = CircleShape, singleLine = true,
                        placeholder = { Text(tr(R.string.cp_library_search), maxLines = 1) },
                        leadingIcon = {
                            IconButton(onClick = vm::clearSearch) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
                            }
                        },
                        trailingIcon = if (query.isEmpty()) null else { {
                            IconButton(onClick = { vm.query = "" }) { Icon(Icons.Rounded.Close, tr(R.string.w_clear)) }
                        } },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent))
                    LaunchedEffect(Unit) { searchFocus.requestFocus() }
                }
                SearchFilters(folders)
            }
        } else if (snap == null && !history) ArchiveTopBar(
            navigationIcon = {
                if (showTrash || vm.choices.isNotEmpty() || !home) ArchiveNavigationButton(onClick = {
                    when {
                        showTrash -> showTrash = false
                        vm.choices.isNotEmpty() -> vm.cancelChoice()
                        else -> navigate(ChatFolder.HOME)
                    }
                }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back)) }
            },
            title = {
                if (home && !showTrash && library) Text("W2T", color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                else Text(tr(when {
                    showTrash -> R.string.w_chat_trash
                    folder == ChatFolder.ARCHIVED -> R.string.chat_archived
                    folder == ChatFolder.LOCKED -> R.string.chat_locked
                    else -> R.string.w_chats
                }), maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            actions = {
                if (library && !showTrash && home) Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, tr(R.string.chat_menu)) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(tr(R.string.v5_import)) },
                            onClick = { menu = false; chooseSource = true })
                        if (accountAction != null) DropdownMenuItem(text = { Text(tr(accountAction)) },
                            onClick = { menu = false; openAccount() })
                        if (trash.isNotEmpty()) DropdownMenuItem(text = { Text(tr(R.string.w_chat_trash)) },
                            onClick = { menu = false; showTrash = true })
                    }
                }
            }
        )
    }) { padding ->
        Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
            .then(if (snap == null && !history) Modifier.padding(horizontal = 16.dp) else Modifier)
            .padding(bottom = LocalBottomBarInset.current)) {
            if (failed) {
                Text(tr(R.string.w_partial), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { Exports.failed.value = false }) { Text(tr(R.string.w_done)) }
            }
            if (vm.error) {
                Text(tr(vm.problem), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { vm.error = false }) { Text(tr(R.string.w_done)) }
            }
            if (vm.busy && vm.importing) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.large) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Icon(Icons.Rounded.FileOpen, null)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(tr(R.string.st_import), style = MaterialTheme.typography.titleMedium)
                                Text(tr(R.string.w_progress) + if (vm.progress > 0) " · " +
                                    archiveSize(vm.app, vm.progress) else "",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { vm.job?.cancel() }) { Text(tr(R.string.w_cancel)) }
                        }
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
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
                vm.busy && snap == null && !vm.importing || !vm.libraryLoaded -> Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                    Text(tr(R.string.w_progress), style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                }
                history -> History { history = false }
                snap != null -> key(snap.dir) {
                    com.drdisagree.teledrive.presentation.SlidePage({ vm.close(false) }, slide = false) {
                        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                            Reader(vm, snap, initialRow = vm.searchAnchor)
                        }
                    }
                }
                vm.choices.isNotEmpty() -> {
                    BackHandler { vm.cancelChoice() }
                    Column(Modifier.verticalScroll(rememberScrollState()).imePadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (vm.choices.isNotEmpty()) {
                            Text(tr(R.string.w_select))
                            vm.choices.forEachIndexed { i,path ->
                                TextButton(onClick = { vm.importChat(i) }) { Text(path) }
                            }
                        }
                    }
                }
                showTrash -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(trash, key = { it.conversationId }) { record ->
                        val expiry = vm.library.trashExpiresAt(record.conversationId)
                        val restorable = vm.library.canRestore(record)
                        ListItem(headlineContent = { Text(record.title) },
                            supportingContent = {
                                if (!restorable) Text(tr(R.string.rc_expired))
                                else if (expiry != null && expiry > System.currentTimeMillis())
                                    Text(tr(R.string.rc_until, DateFormat.getDateTimeInstance(
                                        DateFormat.MEDIUM, DateFormat.SHORT).format(Date(expiry))))
                            },
                            trailingContent = { TextButton(enabled = restorable, onClick = { vm.restoreFromTrash(record) }) {
                                Text(tr(R.string.w_chat_restore))
                            } })
                    }
                }
                all.isEmpty() && vm.busy -> Unit
                all.isEmpty() && home -> EmptyChats(
                    connection, LocalLoginOnline.current, cloud.busy, cloud.waitingForNetwork, cloud.status,
                    onImport = { chooseSource = true }, openAccount = openAccount,
                    google = cloud.google
                )
                else -> {
                    val recentOnly = vm.searchOpen && query.isBlank() && kind == null && !pendingOnly
                    LazyColumn(state = conversationList, verticalArrangement = Arrangement.spacedBy(4.dp),
                        contentPadding = PaddingValues(bottom = 104.dp)) {
                        item {
                            Column {
                                if (!vm.searchOpen) {
                                    SearchWithFilter({ options = true }) {
                                        val placeholder = tr(R.string.cp_library_search)
                                        Surface(onClick = { vm.searchOpen = true },
                                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                                                .semantics { contentDescription = placeholder },
                                            shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                Icon(Icons.Rounded.Search, null)
                                                Text(placeholder, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                    HomeFilters(vm, matches, groups)
                                    if (home) {
                                        FolderAction(R.string.chat_locked, Icons.Rounded.Lock) {
                                            authenticate { navigate(ChatFolder.LOCKED) }
                                        }
                                        FolderAction(R.string.chat_archived, Icons.Rounded.Archive, archiveCount) {
                                            navigate(ChatFolder.ARCHIVED)
                                        }
                                        if (releaseUpdates) UpdatePermissionRow(suggestion = true)
                                    }
                                } else if (recentOnly) RecentChats(vm, matches)
                                if (pendingOnly) Text(tr(R.string.w_pending_only), Modifier.padding(8.dp))
                            }
                        }
                        if (recentOnly) return@LazyColumn
                        if (searching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        else if (result?.incomplete == true) item { Text(tr(R.string.f_search_incomplete)) }
                        else if (shown.isEmpty() && visibleRecords.isEmpty() && !vm.searchOpen) item {
                            Text(tr(R.string.chat_empty_folder), Modifier.padding(16.dp))
                        }
                        else if (shown.isEmpty()) item {
                            com.drdisagree.teledrive.presentation.components.EmptyState(
                                icon = Icons.Rounded.SearchOff,
                                title = tr(if (pendingOnly) R.string.f_no_pending else R.string.f_no_chats),
                                actionLabel = tr(R.string.w_clear),
                                onAction = {
                                    pendingOnly = false
                                    vm.groupTab = null
                                    folders.favorites = false
                                    vm.clearSearch()
                                })
                        }
                        items(shown, key = { it.conversationId }) { r ->
                            val hit = result?.hits?.get(r.conversationId)
                            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp)
                                .combinedClickable(onLongClickLabel = tr(R.string.chat_menu),
                                    onLongClick = { actions = r.conversationId }, onClick = { vm.readConversation(r, hit) }),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                ConversationAvatar(r.conversationId, r.title, Modifier.size(48.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(r.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.titleMedium)
                                    val snippet = r.meta.optString("snippet")
                                    val description = if (!r.meta.optBoolean("snippetAttachment")) null else when (w2t.chat.mediaKind(snippet)) {
                                        w2t.chat.MediaKind.PHOTO -> R.string.f_pictures
                                        w2t.chat.MediaKind.VIDEO -> R.string.f_videos
                                        w2t.chat.MediaKind.VOICE -> R.string.w_voice
                                        w2t.chat.MediaKind.AUDIO -> R.string.f_sound
                                        w2t.chat.MediaKind.DOCUMENT -> R.string.f_docs
                                        w2t.chat.MediaKind.STICKER -> R.string.f_stickers
                                        w2t.chat.MediaKind.GIF -> R.string.f_gifs
                                        w2t.chat.MediaKind.UNKNOWN -> null
                                    }
                                    val base = (hit?.excerpt ?: description?.let { tr(it) } ?: snippet).ifBlank {
                                        tr(R.string.cp_files,r.meta.optJSONArray("media")?.length() ?: 0)
                                    }
                                    val uploading = cloud.currentUpload == r.conversationId
                                    Column {
                                        Text(if (uploading && cloud.totalCount > 0) base + " · " +
                                            tr(R.string.backup_file_count,cloud.verifiedCount,cloud.totalCount) else base,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                textDirection = androidx.compose.ui.text.style.TextDirection.Content),
                                            maxLines=1,overflow=TextOverflow.Ellipsis)
                                        if (uploading && cloud.totalCount > 0) LinearProgressIndicator(
                                            progress = { cloud.verifiedCount.toFloat()/cloud.totalCount.coerceAtLeast(1) },
                                            modifier = Modifier.fillMaxWidth().padding(top=8.dp))
                                    }
                                }
                                Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                    val last = r.meta.optLong("last")
                                    Text(if (last > 0 && last != r.created) DateFormat.getDateInstance(DateFormat.SHORT).apply {
                                        timeZone = java.util.TimeZone.getTimeZone(r.zone())
                                    }.format(Date(last)).let(::ltrValue) else tr(R.string.chat_date_fallback),
                                        style=MaterialTheme.typography.labelSmall)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (r.conversationId in folders.starred) Icon(Icons.Rounded.Star,
                                            tr(R.string.chat_favorites), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                        ChatStatusAction(vm, r) { detail = r.conversationId }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (library && home && !showTrash && all.isNotEmpty() && !vm.searchOpen) {
            ExtendedFloatingActionButton(onClick = { chooseSource = true },
                modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).navigationBarsPadding()
                    .padding(bottom = LocalBottomBarInset.current + 24.dp, end = 16.dp),
                icon = { Icon(Icons.Rounded.Add, null) }, text = { Text(tr(R.string.v5_import)) })
        }
        }
    }
    if (snap == null) {
        visibleRecords.firstOrNull { it.conversationId == actions }?.let { r ->
            ChatActions(r, folders, { actions = null }) {
                authenticate {
                    folders.changeLock(r.conversationId)
                    if (folder == ChatFolder.LOCKED) navigate(ChatFolder.HOME)
                    else if (vm.searchOpen) vm.clearSearch()
                }
            }
        }
        vm.review?.takeIf(vm::ownsReview)?.let { review ->
            if (review.candidates.any { !folders.accessible(it.record.conversationId) }) {
                AlertDialog(onDismissRequest = vm::cancelReview,
                    title = { Text(lockedLabel) }, text = { Text(verify) },
                    confirmButton = { TextButton({ authenticate { navigate(ChatFolder.LOCKED) } }) { Text(lockedLabel) } },
                    dismissButton = { TextButton(vm::cancelReview) { Text(tr(R.string.w_cancel)) } })
            } else IdentityComparison(vm, review)
        }
        visibleRecords.firstOrNull { it.conversationId == detail }?.let { record ->
            ChatBackupDialog(vm, record) { detail = null }
        }
    }
}

internal fun ChatConnection.action(): Int? = when (this) {
    ChatConnection.LOCAL, ChatConnection.PAUSED, ChatConnection.RETRY -> R.string.account_connect
    ChatConnection.RESUME -> R.string.a_resume
    ChatConnection.LOCKED -> R.string.f_account
    else -> null
}

@Composable
internal fun EmptyChats(
    connection: ChatConnection, online: Boolean, busy: Boolean, waiting: Boolean, status: Int,
    onImport: () -> Unit, openAccount: () -> Unit, google: w2t.firebase.GoogleSession? = null
) {
    val activity = androidx.activity.compose.LocalActivity.current
    val connected = connection == ChatConnection.CONNECTED
    val restoring = connected && online && !waiting && busy || google?.syncing == true
    val detail = when (connection) {
        ChatConnection.DISABLED -> R.string.account_offline
        ChatConnection.LOCAL -> R.string.a_not_connected
        ChatConnection.PAUSED -> R.string.account_paused
        ChatConnection.RETRY -> R.string.account_failed
        ChatConnection.RESUME -> if (online) R.string.a_pending else R.string.a_network
        ChatConnection.LOCKED -> R.string.account_locked
        ChatConnection.CHANGING -> R.string.a_connecting
        ChatConnection.CONNECTED -> when {
            !online || waiting -> R.string.a_backup_waiting
            restoring -> null
            status != 0 -> status
            else -> null
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        if (restoring) LinearProgressIndicator()
        com.drdisagree.teledrive.presentation.components.EmptyState(
            icon = Icons.Rounded.Forum,
            title = tr(if (restoring) R.string.a_check_archive else R.string.empty_chats),
            description = when {
                google?.missingAccount == true -> tr(R.string.google_missing)
                google?.failed == true && google.store == null -> tr(R.string.google_sign_in_failed)
                google?.syncing == true -> tr(R.string.google_progress)
                google?.available == true && google.store == null -> tr(R.string.google_consent)
                google?.store != null && !connected -> tr(R.string.google_media)
                else -> detail?.let { tr(it) }
            },
            actionLabel = tr(R.string.v5_import), onAction = onImport
        )
        if (activity != null && google?.available == true && (google.store == null || google.failed)) {
            TextButton(
                onClick = { if (google.store == null) google.login(activity) else google.request() },
                enabled = !google.busy && !google.syncing
            ) {
                Text(tr(if (google.store == null) R.string.google_connect else R.string.google_retry))
            }
        }
        connection.action()?.let { action ->
            FilledTonalButton(onClick = openAccount, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr(action))
            }
        }
    }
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
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.large).padding(12.dp)) {
        Text(heading, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        Text(isolateText(title), style = MaterialTheme.typography.titleMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(tr(R.string.identity_participants), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        Text(isolateText(participants.joinToString(", ")), style = MaterialTheme.typography.bodyMedium)
        Text(tr(R.string.identity_dates), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        Text(range, style = MaterialTheme.typography.bodyMedium)
        Text(modifier = Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            text = isolateText(tr(R.string.w_messages) + " · " + messages))
        Text(tr(R.string.cp_files, media), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 4.dp))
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
        title = { Text(tr(if (selected == null) R.string.v5_import else R.string.identity_title)) },
        confirmButton = {
            TextButton(
                enabled = selected?.alignment != null && !vm.busy,
                onClick = { selected?.let(vm::resolveReviewMerge) }
            ) { Text(tr(R.string.identity_merge)) }
        },
        dismissButton = { TextButton(onClick = { vm.cancelReview() }) { Text(tr(R.string.w_cancel)) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (selected != null) Text(tr(R.string.identity_body))
                if (review.candidates.size > 1) {
                    review.candidates.forEach { candidate ->
                        val chosen = candidate.record.conversationId == selected?.record?.conversationId
                        Surface(
                            onClick = { selectedId = candidate.record.conversationId },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            shape = MaterialTheme.shapes.large,
                            color = if (chosen) MaterialTheme.colorScheme.secondaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                if (chosen) Icon(Icons.Rounded.CheckCircle, null,
                                    tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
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
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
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
                            modifier = Modifier.padding(top = 12.dp))
                        if (candidate.reviewedText) Text(tr(when {
                            alignment.incomingOnly == 0 && alignment.entries.any { it.fromIncoming } -> R.string.identity_fill_text
                            alignment.incomingOnly == 0 -> R.string.identity_already_saved
                            else -> R.string.identity_keep_both
                        }), style = MaterialTheme.typography.bodyMedium)
                        if (alignment.incomingOnly > 0) Text(tr(R.string.identity_additions, alignment.incomingOnly),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(tr(when {
                            candidate.mediaConflict -> R.string.identity_file_conflict
                            candidate.differentClock -> R.string.identity_clock_conflict
                            else -> R.string.identity_unreliable
                        }),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 12.dp))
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

@Composable
internal fun FilterButtons(reset: () -> Unit, apply: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(reset) { Text(tr(R.string.v5_reset)) }
        Button(apply) { Text(tr(R.string.v5_apply)) }
    }
}

@Composable
internal fun FilterRadio(label: String, active: Boolean, enabled: Boolean = true, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(active, enabled = enabled, role = Role.RadioButton, onClick = choose)
        .padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        RadioButton(active, onClick = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp),
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


@Composable
private fun SearchWithFilter(openFilters: () -> Unit, search: @Composable RowScope.() -> Unit) {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        if (rtl) search()
        IconButton(onClick = openFilters) {
            Icon(Icons.Rounded.Tune, tr(R.string.w_filters_sort))
        }
        if (!rtl) search()
    }
}
