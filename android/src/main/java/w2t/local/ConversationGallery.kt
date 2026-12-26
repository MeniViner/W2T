package w2t.local

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.LocalSharedMedia
import com.drdisagree.teledrive.presentation.SlidePage
import com.drdisagree.teledrive.presentation.components.iconFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import w2t.cloud.*
import w2t.local.ui.MediaViewer
import w2t.save.MediaSaver

@Composable
internal fun ConversationGallery(vm: ChatSession, chat: Snapshot, close: () -> Unit) {
    SlidePage(close, slide = false) {
        MediaLibrary(vm, vm.cloud, initialFolder = chat.conversationId, close = close)
    }
}

internal fun Context.openSavedFolder(id: String?): Boolean {
    val directory = MediaSaver.savedDirectory(this, id)
    return runCatching {
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(directory, DocumentsContract.Document.MIME_TYPE_DIR))
    }.recoverCatching {
        startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
    }.isSuccess
}

private fun mediaKey(scope: String, row: MediaRow) = "files/$scope/${row.id}"

@Composable
internal fun GalleryCover(
    row: MediaRow, cloud: CloudSession, tile: Modifier, transitionScope: String,
    displayed: Boolean, showDuration: Boolean = true
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val visual = row.group == Group.PICTURES || row.group == Group.VIDEOS ||
        row.group == Group.GIFS || row.group == Group.STICKERS
    val remote = if (visual && !row.local) recoveredPreview(cloud, row.verifiedPreview) else null
    val model = remember(context, row.id, row.target, row.local, remote) {
        val source = if (row.local) row.target else remote
        if (source == null || !visual) null else ImageRequest.Builder(context).data(source)
            .diskCachePolicy(CachePolicy.DISABLED).memoryCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED).build()
    }
    val shared = LocalSharedMedia.current
    val cover = if (row.group == Group.PICTURES && shared != null) with(shared) {
        tile.sharedElementWithCallerManagedVisibility(rememberSharedContentState(mediaKey(transitionScope, row)), !displayed)
    } else tile
    Box(cover.background(colors.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        if (row.group != Group.VIDEOS) Icon(iconFor(row.name), null, Modifier.size(24.dp), colors.onSurfaceVariant)
        if (model != null) AsyncImage(model, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (row.group == Group.VIDEOS) {
            Icon(Icons.Rounded.PlayArrow, tr(R.string.cf_video), Modifier.size(32.dp)
                .background(colors.surface.copy(alpha = 0.9f), CircleShape).padding(4.dp), tint = colors.onSurface)
            val duration = row.decision?.durationMs ?: 0L
            if (duration > 0L && showDuration) {
                val seconds = duration / 1000
                Text("%d:%02d".format(seconds / 60, seconds % 60), style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurface, modifier = Modifier.align(Alignment.BottomStart).padding(5.dp)
                        .background(colors.surface.copy(alpha = 0.9f), CircleShape).padding(horizontal = 6.dp, vertical = 2.dp))
            }
        }
    }
}

internal suspend fun ChatSession.resolveRow(row: MediaRow): Pair<Snapshot, ShareItem> = withContext(Dispatchers.IO) {
    val record = checkNotNull(row.chat)
    check(library.readable(record))
    val snapshot = library.openForReading(record)
    val item = row.itemIn(snapshot)
    check(library.acceptsTarget(snapshot, snapshot.media[item.attachment]))
    snapshot to item
}

internal suspend fun ChatSession.archival(row: MediaRow): java.io.File {
    val (snapshot, item) = resolveRow(row)
    return cloud.archivalFile(snapshot, item.attachment, item.message)
}

/** The displayed row, selection actions, transition and eventual return tile always move together. */
@Composable
internal fun FilePreview(
    vm: ChatSession, row: MediaRow, close: () -> Unit,
    transitionScope: String, displayed: (String?) -> Unit,
    share: () -> Unit, save: () -> Unit, previous: (() -> Unit)?, next: (() -> Unit)?,
    message: (() -> Unit)? = null, gallery: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val drive = remember { vm.cloud.bound }
    DisposableEffect(row.chat?.conversationId) {
        val lease = vm.library.acquireReader(checkNotNull(row.chat).conversationId)
        onDispose { lease.close() }
    }
    if (vm.cloud.bound !== drive) {
        LaunchedEffect(Unit) { close() }
        return
    }
    if (row.group == Group.PICTURES) {
        // Start the same transition as Reader immediately, including on a cold restore.
        // Sharing and saving still resolve the full occurrence independently of this preview.
        val poster = if (!row.local) recoveredPreview(vm.cloud, row.verifiedPreview) else null
        DisposableEffect(row.id) {
            displayed(row.id)
            onDispose { displayed(null) }
        }
        val mime = mediaMime(row.name).takeIf { it.startsWith("image/") } ?: "image/*"
        MediaViewer(row.target, row.name, close, share, save, scope, mime,
            mediaKey(transitionScope, row), previous, next, previewBytes = poster,
            resolveImage = {
                val copy = vm.archival(row)
                check(vm.cloud.bound === drive)
                copy
            })
        return
    }
    var pending by remember(row.id) { mutableStateOf(false) }
    LaunchedEffect(row.id) {
        kotlinx.coroutines.delay(175)
        pending = true
    }
    var retry by remember(row.id) { mutableIntStateOf(0) }
    var snapshot by remember(row.id) { mutableStateOf<Pair<Snapshot, ShareItem>?>(null) }
    var file by remember(row.id) { mutableStateOf<java.io.File?>(null) }
    var failed by remember(row.id, retry) { mutableStateOf(false) }
    LaunchedEffect(row.id, retry) {
        try {
            val resolved = vm.resolveRow(row)
            val (chat, item) = resolved
            if (row.group == Group.VIDEOS) snapshot = resolved
            else {
                val copy = vm.cloud.archivalFile(chat, item.attachment, item.message)
                check(vm.cloud.bound === drive)
                file = copy
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { failed = true }
    }
    val video = snapshot
    val resolved = file
    when {
        video != null -> OccurrenceVideoPlayer(vm.cloud, video.first, video.second.attachment, video.second.message,
            close, share, save, gallery, message, previous, next)
        resolved != null -> AttachmentPreview(resolved, row.name, close, share, save) { vm.archival(row) }
        failed || pending -> {
            val poster = recoveredPreview(vm.cloud, row.verifiedPreview)
            SlidePage(close, slide = false) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (poster != null) AsyncImage(poster, null, Modifier.fillMaxWidth().weight(1f, fill = false))
                        if (failed) {
                            Text(tr(R.string.w_attachment_failed))
                            TextButton(onClick = { retry++ }) { Text(tr(R.string.chat_retry)) }
                        } else CircularProgressIndicator()
                        TextButton(onClick = close) { Text(tr(R.string.w_cancel)) }
                    }
                }
            }
        }
    }
}
