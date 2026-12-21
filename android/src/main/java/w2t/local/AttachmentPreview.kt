package w2t.local

import android.content.ClipData
import androidx.compose.material.icons.rounded.*
import com.drdisagree.teledrive.presentation.LocalSharedMedia
import com.drdisagree.teledrive.presentation.LocalPageVisibility
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import androidx.compose.foundation.gestures.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import kotlinx.coroutines.*
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

private const val TTL = 15L * 60 * 1000
private val leases = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private fun Context.outgoing() = File(cacheDir, "w2t-share")
private fun File.expired() = System.currentTimeMillis() - lastModified() !in 0L until TTL

/** Private copies only. A stale chooser grant cannot open an expired copy after a restart. */
class AttachmentProvider : FileProvider() {
    override fun onCreate(): Boolean {
        val ready = super.onCreate()
        context?.outgoing()?.let { root ->
            leases.launch {
                root.listFiles()?.filter { it.expired() }?.forEach { it.deleteRecursively() }
            }
        }
        return ready
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val segments = uri.pathSegments
        if (mode != "r" || segments.size != 3 || segments.first() != "outgoing" ||
            segments.any { '/' in it || it == ".." || it == "." }) throw FileNotFoundException()
        val lease = File(requireNotNull(context).outgoing(), segments[1])
        if (lease.expired()) throw FileNotFoundException()
        return super.openFile(uri, mode) ?: throw FileNotFoundException()
    }
}

private fun privateAttachment(context: Context, file: File): Boolean {
    val src = file.canonicalFile
    val root = context.noBackupFilesDir.canonicalFile
    val allowed = listOf(File(root, "library"), File(context.cacheDir,"chat-media"), File(root, "staging"),
        File(root, "archive-media"), File(context.filesDir, "drive/payloads"))
    return src.isFile && src.canRead() && allowed.any { src.path.startsWith(it.canonicalPath + File.separator) }
}

internal suspend fun sendCopies(context: Context, files: List<File>, mime: String = "*/*", share: Boolean = true,
                                displayName: String? = null, text: String? = null) {
    require(files.isNotEmpty() && files.size <= 250)
    val root = context.outgoing()
    val copies = mutableListOf<File>()
    var sent = false
    try {
        val uris = withContext(Dispatchers.IO) {
            files.mapTo(arrayListOf<Uri>()) { file ->
            val lease = File(root, UUID.randomUUID().toString())
            val name = displayName ?: file.name
            check(privateAttachment(context, file))
            check(root.isDirectory || root.mkdirs())
            check(lease.mkdir())
            copies.add(lease)
            require(name !in setOf("", ".", "..") && File(name).name == name)
            val copy = File(lease, name)
            val size = file.length()
            check(lease.usableSpace >= size)
            file.inputStream().use { input ->
                copy.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(copy.length() == size)
            check(lease.setLastModified(System.currentTimeMillis()))
            FileProvider.getUriForFile(context, "${context.packageName}.attachment", copy)
        }
        }
        val uri = uris.first()
        val action = if (uris.size > 1) Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
            else if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        action.clipData = ClipData.newRawUri(null, uri).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        if (!text.isNullOrBlank()) action.putExtra(Intent.EXTRA_TEXT,text)
        action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(action, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, WorkspaceActivity::class.java)))
        context.startActivity(chooser)
        sent = true
        val app = context.applicationContext
        leases.launch {
            delay(TTL)
            uris.forEach { runCatching { app.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            copies.forEach { it.deleteRecursively() }
        }
    } finally {
        if (!sent) withContext(NonCancellable + Dispatchers.IO) { copies.forEach { it.deleteRecursively() } }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun LocalPlayback(file: File, inline: Boolean = false, failed: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val player = remember(file, context) { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = failed()
        }
        player.addListener(listener)
        // Explicit file-only data source, no manifest handling or remote fallback.
        player.setMediaSource(ProgressiveMediaSource.Factory(FileDataSource.Factory())
            .createMediaSource(MediaItem.fromUri(Uri.fromFile(file))))
        player.prepare()
        player.playWhenReady = true
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    DisposableEffect(owner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player.pause()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (inline) {
        val foreground = androidx.compose.material3.LocalContentColor.current.toArgb()
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        val accent = MaterialTheme.colorScheme.primary.toArgb()
        AndroidView(factory = {
            android.view.LayoutInflater.from(it).inflate(R.layout.voice_controls, null)
                as androidx.media3.ui.PlayerControlView
        }, update = { controls ->
            controls.layoutDirection = if (rtl) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
            controls.player = player
            controls.showTimeoutMs = 0
            controls.findViewById<android.widget.ImageButton>(androidx.media3.ui.R.id.exo_play_pause).setColorFilter(accent)
            controls.findViewById<android.widget.TextView>(androidx.media3.ui.R.id.exo_position).setTextColor(foreground)
            controls.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress).apply {
                scaleX = if (rtl) -1f else 1f
                setPlayedColor(accent)
                setScrubberColor(accent)
                setBufferedColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accent,80))
                setUnplayedColor(androidx.core.graphics.ColorUtils.setAlphaComponent(foreground,50))
            }
            controls.show()
        }, onRelease = { it.player = null }, modifier = Modifier.fillMaxWidth().height(52.dp))
        return
    }
    AndroidView(
        factory = { PlayerView(it).apply { controllerShowTimeoutMs = 0 } },
        onReset = null,
        update = { it.player = player },
        onRelease = { it.player = null },
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
internal fun AttachmentPreview(file: File, close: () -> Unit) =
    AttachmentPreview(file, file.name, close) { file }

@Composable
internal fun AttachmentPreview(
    file: File, displayName: String, close: () -> Unit, resolve: suspend () -> File = { file }
) {
    val context = LocalContext.current
    val available by produceState<Boolean?>(null, file) {
        value = withContext(Dispatchers.IO) { runCatching { privateAttachment(context, file) }.getOrDefault(false) }
    }
    val mime = remember(file) {
        when (val ext = file.extension.lowercase()) {
            "opus" -> "audio/opus"
            "m4a" -> "audio/mp4"
            "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "heic" -> "image/heic"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }
    var failed by remember(file) { mutableStateOf(false) }
    if (available == null) return
    if (available == false || failed) {
        LaunchedEffect(file) {
            android.widget.Toast.makeText(context,R.string.w_attachment_failed,android.widget.Toast.LENGTH_SHORT).show()
            close()
        }
        return
    }
    val image = mime.startsWith("image/")
    if (!image && !mime.startsWith("video/") && !mime.startsWith("audio/")) {
        LaunchedEffect(file) {
            try { sendCopies(context,listOf(resolve()),mime,false,displayName); close() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        return
    }
    com.drdisagree.teledrive.presentation.SlidePage(close, slide = false) {
        Surface(Modifier.fillMaxSize(),color = Color.Black,contentColor = Color.White) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(),contentAlignment = Alignment.Center) {
                if (image) {
                    var zoom by remember { mutableFloatStateOf(1f) }
                    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
                    val gestures = rememberTransformableState { change, pan, _ ->
                        zoom = (zoom * change).coerceIn(1f, 6f)
                        offset = if (zoom == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
                    }
                    val shared = LocalSharedMedia.current
                    val visibility = LocalPageVisibility.current
                    val imageModifier = if (shared != null && visibility != null) with(shared) {
                        Modifier.sharedElement(rememberSharedContentState(file.path),visibility)
                    } else Modifier
                    AsyncImage(
                        model = remember(context,file) {
                            ImageRequest.Builder(context).data(file)
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .networkCachePolicy(CachePolicy.DISABLED).build()
                        }, contentDescription = displayName,
                        modifier = imageModifier.fillMaxSize().graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            val dx = size.width * (zoom - 1f) / 2f
                            val dy = size.height * (zoom - 1f) / 2f
                            translationX = offset.x.coerceIn(-dx,dx)
                            translationY = offset.y.coerceIn(-dy,dy)
                        }.transformable(gestures),
                        onError = { failed = true }
                    )
                } else LocalPlayback(file) { failed = true }
                Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                    val scope = rememberCoroutineScope()
                    var menu by remember { mutableStateOf(false) }
                    FilledTonalIconButton(onClick = { menu=true }) { Icon(Icons.Rounded.MoreVert,tr(R.string.cp_more)) }
                    GlassDropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem(text={Text(tr(R.string.w_attachment_share))},leadingIcon={Icon(Icons.Rounded.Share,null)},onClick={
                            menu = false
                            scope.launch {
                                try { sendCopies(context,listOf(resolve()),mime,displayName=displayName) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { android.widget.Toast.makeText(context,R.string.w_attachment_error,android.widget.Toast.LENGTH_SHORT).show() }
                            }
                        })
                    }
                }
                FilledTonalIconButton(onClick = close,modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack,tr(R.string.w_back))
                }
            }
        }
    }
}
