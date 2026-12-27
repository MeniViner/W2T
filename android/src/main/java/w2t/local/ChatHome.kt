package w2t.local

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassModalBottomSheet
import w2t.local.ui.ConversationAvatar

@Composable
private fun Chip(label: String, active: Boolean, icon: ImageVector? = null, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(selected = active, onClick = click, shape = CircleShape,
        color = if (active) colors.primaryContainer else if (icon != null) colors.surfaceContainer else colors.surface,
        contentColor = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
        border = if (active || icon != null) null else BorderStroke(1.dp, colors.outlineVariant)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) Icon(icon, null, Modifier.size(19.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun HomeFilters(vm: ChatSession, matches: List<Record>, groups: Set<String>) {
    val folders = vm.folders
    val count = remember(matches, groups) { matches.count { it.conversationId in groups } }
    val tab = vm.groupTab.takeIf { vm.splitChats }
    fun select(group: Boolean?, favorites: Boolean = false) {
        folders.favorites = favorites
        vm.groupTab = group
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(tr(R.string.w_all), tab == null && !folders.favorites) { select(null) }
        if (vm.splitChats) {
            Chip(tr(R.string.chat_people_tab, matches.size - count), tab == false) { select(false) }
            Chip(tr(R.string.chat_groups_tab, count), tab == true) { select(true) }
        }
        Chip(tr(R.string.chat_favorites), folders.favorites) { select(null, true) }
    }
}

@Composable
internal fun SearchFilters(folders: ChatFolders) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        fun toggle(kind: SearchKind) { folders.kind = kind.takeUnless { it == folders.kind } }
        Chip(tr(R.string.f_pictures), folders.kind == SearchKind.PHOTOS, Icons.Rounded.Photo) { toggle(SearchKind.PHOTOS) }
        Chip(tr(R.string.f_videos), folders.kind == SearchKind.VIDEOS, Icons.Rounded.Videocam) { toggle(SearchKind.VIDEOS) }
        Chip(tr(R.string.f_docs), folders.kind == SearchKind.DOCUMENTS, Icons.Rounded.Description) { toggle(SearchKind.DOCUMENTS) }
        Chip(tr(R.string.f_sound), folders.kind == SearchKind.SOUND, Icons.Rounded.Headphones) { toggle(SearchKind.SOUND) }
    }
}

@Composable
internal fun RecentChats(vm: ChatSession, records: List<Record>) {
    val recent = remember(records, vm.folders.recent) {
        val byId = records.associateBy { it.conversationId }
        vm.folders.recent.mapNotNull(byId::get)
    }
    if (recent.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(R.string.chat_recents), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = vm.folders::clearRecent) { Text(tr(R.string.chat_clear_recent)) }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(recent, key = { it.conversationId }) { record ->
            Column(Modifier.width(84.dp).clickable { vm.readConversation(record, null) }.padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ConversationAvatar(record.conversationId, record.title, Modifier.size(68.dp))
                Text(record.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun FolderAction(label: Int, icon: ImageVector, count: Int = 0, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = click),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(tr(label), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
        if (count > 0) Text(count.toString(), color = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatActions(record: Record, folders: ChatFolders, dismiss: () -> Unit, lock: () -> Unit) {
    val id = record.conversationId
    GlassModalBottomSheet(dismiss) {
        Text(record.title, Modifier.padding(16.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleLarge)
        val starred = id in folders.starred
        FolderAction(if (starred) R.string.chat_unstar else R.string.chat_star,
            if (starred) Icons.Rounded.Star else Icons.Rounded.StarBorder) { folders.star(id); dismiss() }
        if (id !in folders.locked) {
            val archived = id in folders.archived
            FolderAction(if (archived) R.string.chat_unarchive else R.string.chat_archive,
                if (archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive) { folders.archive(id); dismiss() }
        }
        FolderAction(if (id in folders.locked) R.string.chat_unlock else R.string.chat_lock,
            Icons.Rounded.Lock) { dismiss(); lock() }
    }
}
