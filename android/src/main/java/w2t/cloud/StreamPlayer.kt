package w2t.cloud

import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.media.MediaByteSource
import com.drdisagree.teledrive.core.media.PartedTelegramDataSource
import com.drdisagree.teledrive.presentation.preview.player.TransportRow
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import w2t.drive.DownloadProgress
import w2t.local.Library
import w2t.local.ShareLeases
import w2t.local.Snapshot
import w2t.local.audioClock
import w2t.local.exportName
import w2t.local.pinnedOccurrence
import w2t.local.privateAttachment
import w2t.local.ui.extractBodyText

private sealed interface Playback {
    data class Local(val file: File) : Playback
    class Ranges(val label: String, val source: () -> MediaByteSource) : Playback
}

@Composable
internal fun StreamPlayer(drive: BoundDrive, item: CloudFile, dismiss: () -> Unit) {
    val source = remember(drive, item) { Playback.Ranges(item.label) { drive.stream(item) } }
    StandaloneVideo(source, dismiss)
}

@Composable
internal fun StreamPlayer(
    label: String,
    source: () -> MediaByteSource,
    dismiss: () -> Unit,
    download: (() -> Unit)? = null
) {
    val playback = remember(label, source) { Playback.Ranges(label, source) }
    StandaloneVideo(playback, dismiss, download = download)
}

@Composable
internal fun LocalVideoPlayer(file: File, dismiss: () -> Unit, share: () -> Unit, save: (() -> Unit)?) {
    StandaloneVideo(Playback.Local(file), dismiss, share, save)
}

@Composable
private fun StandaloneVideo(
    source: Playback, dismiss: () -> Unit, share: (() -> Unit)? = null,
    save: (() -> Unit)? = null, download: (() -> Unit)? = null
) {
    val position = rememberSaveable(source) { mutableLongStateOf(0L) }
    var attempt by remember(source) { mutableIntStateOf(0) }
    val name = when (source) {
        is Playback.Local -> source.file.name
        is Playback.Ranges -> source.label
    }
    VideoDialog(dismiss, VideoInfo(name), position, share, save) { controls ->
        key(attempt) {
            PlayerSurface(source, position, null, controls) {
                PlaybackFailure(retry = { attempt++ }, download = download)
            }
        }
    }
}

internal fun Snapshot.localVideo(index: Int, row: Int?): File? {
    val expected = mediaDigest(index, row) ?: return null
    val durable = pinnedOccurrence(expected)
    if (durable.isFile && fullHash(durable) == expected) return durable
    val source = media[index]
    if (!source.isFile) return null
    val digest = fullHash(source)
    // The unmodified import is valid for viewing, never a substitute for corrected share bytes.
    return source.takeIf { digest == expected || digest == sourceDigest(index) }
}

private enum class OpenMode { PLAY, DOWNLOAD, EXTERNAL }

/** Reader, Files and Gallery supply the exact same snapshot, attachment and optional message row. */
@Composable
internal fun OccurrenceVideoPlayer(
    cloud: CloudSession,
    chat: Snapshot,
    index: Int,
    row: Int?,
    dismiss: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    gallery: (() -> Unit)? = null, message: (() -> Unit)? = null,
    previous: (() -> Unit)? = null, next: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val library = remember(context) { Library(context.applicationContext) }
    val drive = remember { cloud.bound }
    if (drive !== cloud.bound || (drive != null && !cloud.alive())) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    val digest = remember(chat.conversationId, chat.hash, index, row) { chat.mediaDigest(index, row) }
    val poster = if (chat.media.getOrNull(index)?.isFile == false) recoveredPreview(cloud, digest) else null
    val position = key(chat.conversationId, chat.hash, index, row) {
        rememberSaveable { mutableLongStateOf(0L) }
    }
    // Never relaunch a chooser or a full download solely because Android recreated the Activity.
    var mode by remember(chat.conversationId, chat.hash, index, row) { mutableStateOf(OpenMode.PLAY) }
    var attempt by remember(chat.conversationId, chat.hash, index, row) { mutableIntStateOf(0) }
    var playback by remember(chat.conversationId, chat.hash, index, row, mode, attempt) { mutableStateOf<Playback?>(null) }
    var progress by remember(chat.conversationId, chat.hash, index, row, mode, attempt) { mutableFloatStateOf(-1f) }
    var unavailable by remember(chat.conversationId, chat.hash, index, row, mode, attempt) { mutableStateOf(false) }
    DisposableEffect(chat.conversationId) {
        val lease = library.acquireReader(chat.conversationId)
        onDispose { lease.close() }
    }
    LaunchedEffect(chat.conversationId, chat.hash, index, row, mode, attempt) {
        try {
            val expected = checkNotNull(digest)
            val local = withContext(Dispatchers.IO) {
                check(library.acceptsTarget(chat, chat.media[index]))
                if (mode == OpenMode.PLAY) chat.localVideo(index, row) else null
            }
            check(cloud.bound === drive && (drive == null || cloud.alive()))
            if (local != null) {
                playback = Playback.Local(local)
            } else if (mode == OpenMode.PLAY) {
                val (session, remote) = checkNotNull(kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                    cloud.videoStream(chat, index, row)
                })
                check(drive === session && session === cloud.bound && remote.file.sha256 == expected &&
                    remote.kind in setOf("raw", "media") && remote.file.bytes > 0L)
                playback = Playback.Ranges(remote.file.label) { session.streamMedia(remote) }
            } else {
                // This suspend call belongs to the dialog. Back cancels the download and releases the reader.
                val verified = withContext(DownloadProgress { copied, total ->
                    if (total > 0L) progress = (copied.toFloat() / total).coerceIn(0f, 1f)
                }) { cloud.archivalFile(chat, index, row) }
                withContext(Dispatchers.IO) {
                    check(privateAttachment(context, verified) && verified.length() > 0L)
                    check(fullHash(verified) == expected)
                    check(library.acceptsTarget(chat, chat.media[index]))
                }
                check(cloud.bound === drive && (drive == null || cloud.alive()))
                if (mode == OpenMode.EXTERNAL) {
                    val leases = ShareLeases(context.applicationContext)
                    try {
                        leases.add(verified, chat.exportName(index), expected)
                        leases.launch(context, leases.intent(share = false)) {
                            check(cloud.bound === drive && (drive == null || cloud.alive()))
                        }
                        dismiss()
                    } finally {
                        leases.discardUnsent()
                    }
                } else playback = Playback.Local(verified)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable = true
        }
    }
    val metadata = remember(chat, row, index) {
        val source = row?.let { chat.messages.getOrNull(it) }
        VideoInfo(chat.exportName(index), source?.time.orEmpty(),
            source?.let { extractBodyText(it, chat.media.getOrNull(index)) }.orEmpty())
    }
    val usable = playback is Playback.Local
    VideoDialog(dismiss, metadata.copy(gallery = gallery, message = message, previous = previous, next = next),
        position, onShare, onSave, usable) { controls ->
        @Composable fun recovery() {
            PlaybackFailure(
                retry = { mode = OpenMode.PLAY; attempt++ },
                download = if (playback is Playback.Local || mode == OpenMode.EXTERNAL) null
                    else ({ mode = OpenMode.DOWNLOAD; attempt++ }),
                external = if (playback is Playback.Local) ({ mode = OpenMode.EXTERNAL }) else null
            )
        }
        val active = playback
        when {
            unavailable -> recovery()
            active != null -> PlayerSurface(active, position, poster, controls) { recovery() }
            else -> {
                if (poster != null) VideoPoster(poster, Modifier.fillMaxWidth().weight(1f, fill = false))
                if (progress >= 0f && progress < 1f) CircularProgressIndicator(progress = { progress })
                else CircularProgressIndicator()
                if (mode != OpenMode.PLAY) Text(stringResource(R.string.rc_video_loading))
            }
        }
    }
}

// Workspace publishes changes to the activity policy, including transient secure pages.
// Never force captures on. Android may have additional protection beyond our preferences.
internal val LocalVideoWindowSecure = compositionLocalOf { false }

internal fun videoWindowPolicy(secure: Boolean): SecureFlagPolicy =
    if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit

@Composable
private fun VideoDialog(
    dismiss: () -> Unit, info: VideoInfo, position: MutableLongState,
    share: (() -> Unit)? = null,
    save: (() -> Unit)? = null,
    local: Boolean = true,
    content: @Composable ColumnScope.(VideoControls) -> Unit
) {
    val controls = remember(position) { VideoControls() }
    val actions = controls.actions
    Dialog(
        onDismissRequest = { actions.back(dismiss) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            securePolicy = videoWindowPolicy(LocalVideoWindowSecure.current)
        )
    ) {
        Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                Column(Modifier.fillMaxSize().then(videoSwipe(info, controls, dismiss)),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    content(controls)
                }
                val ready = local || controls.rendered
                VideoOverlay(info, controls, position.longValue, dismiss, share.takeIf { ready }, save.takeIf { ready })
            }
        }
    }
}

@Composable
private fun PlaybackFailure(retry: () -> Unit, download: (() -> Unit)? = null, external: (() -> Unit)? = null) {
    Column(Modifier.padding(top = 64.dp).verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.cloud_play_failed))
        FilledTonalButton(onClick = retry) { Text(stringResource(R.string.chat_retry)) }
        if (download != null) FilledTonalButton(onClick = download) { Text(stringResource(R.string.f_download)) }
        if (external != null) FilledTonalButton(onClick = external) { Text(stringResource(R.string.rc_video_external)) }
    }
}

@Composable
private fun VideoPoster(data: Any, modifier: Modifier) {
    val context = LocalContext.current
    AsyncImage(remember(context, data) {
        ImageRequest.Builder(context).data(data).memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).networkCachePolicy(CachePolicy.DISABLED).build()
    }, null, modifier)
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlayerSurface(
    source: Playback,
    position: MutableLongState,
    poster: ByteArray?,
    chrome: VideoControls,
    onError: @Composable () -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var failed by remember(source) { mutableStateOf(false) }
    var active by remember(source, context) { mutableStateOf<ExoPlayer?>(null) }
    var state by remember(source) { mutableIntStateOf(Player.STATE_BUFFERING) }
    var rendered by remember(source) { mutableStateOf(false) }
    var playing by remember(source) { mutableStateOf(false) }
    var duration by remember(source) { mutableLongStateOf(0L) }
    var seekable by remember(source) { mutableStateOf(false) }

    var interaction by remember(source) { mutableIntStateOf(0) }

    if (failed) {
        onError()
        return
    }

    // Allocate only after commit. A failed load, replaced occurrence or dismissed
    // dialog disposes the exact decoder and interrupts its PartedTelegramDataSource.
    DisposableEffect(source, context, owner) {
        val resumeAt = position.longValue
        val player = ExoPlayer.Builder(context).build()
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failed = true }
            override fun onRenderedFirstFrame() { rendered = true; chrome.rendered = true }
            override fun onEvents(player: Player, events: Player.Events) {
                state = player.playbackState
                playing = player.isPlaying
                duration = player.duration.coerceAtLeast(0L)
                seekable = player.isCurrentMediaItemSeekable
                position.longValue = player.currentPosition.coerceAtLeast(0L)
                if (!playing) chrome.visible = true
            }
        }
        val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                position.longValue = player.currentPosition.coerceAtLeast(0L)
                player.pause()
            }
        }
        owner.lifecycle.addObserver(lifecycle)
        player.addListener(listener)
        try {
            player.setAudioAttributes(AudioAttributes.DEFAULT, true)
            player.setHandleAudioBecomingNoisy(true)
            val media = when (source) {
                is Playback.Ranges -> ProgressiveMediaSource.Factory { PartedTelegramDataSource(source.source) }
                    .createMediaSource(MediaItem.fromUri("w2t://stream/${source.label}"))
                is Playback.Local -> ProgressiveMediaSource.Factory(FileDataSource.Factory())
                    .createMediaSource(MediaItem.fromUri(Uri.fromFile(source.file)))
            }
            player.setMediaSource(media, resumeAt)
            player.prepare()
            // Restored clips stay paused until requested, including a seek interrupted by rotation.
            player.playWhenReady = resumeAt == 0L && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            active = player
        } catch (_: Exception) {
            failed = true
        }
        onDispose {
            owner.lifecycle.removeObserver(lifecycle)
            chrome.rendered = false
            player.removeListener(listener)
            position.longValue = player.currentPosition.coerceAtLeast(0L)
            player.release()
        }
    }
    val player = active ?: return
    LaunchedEffect(player, playing) {
        while (playing) {
            position.longValue = player.currentPosition.coerceAtLeast(0L)
            delay(250)
        }
    }
    LaunchedEffect(player, duration, seekable) {
        if (duration > 0) chrome.duration = duration
        chrome.seek = if (seekable && duration > 0) ({ value -> player.seekTo(value); interaction++ }) else null
    }
    DisposableEffect(player) {
        onDispose { chrome.seek = null; chrome.duration = 0; chrome.scrub = null; chrome.visible = true }
    }
    LaunchedEffect(chrome.visible, playing, interaction, chrome.scrub != null, chrome.actions.expanded, chrome.details) {
        if (playing && chrome.visible && chrome.scrub == null && !chrome.actions.expanded && !chrome.details) {
            delay(3_500)
            chrome.visible = false
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = {
                (LayoutInflater.from(it).inflate(R.layout.texture_player_view, null) as PlayerView).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
            update = { it.player = player },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize()
        )
        val placeholder = poster ?: (source as? Playback.Local)?.file
        if (!rendered && placeholder != null) VideoPoster(placeholder, Modifier.fillMaxSize())
        Box(Modifier.matchParentSize().clickable(onClickLabel = stringResource(R.string.viewer_controls)) {
            chrome.visible = !chrome.visible
        })
        val waiting = state == Player.STATE_BUFFERING
        // End a stalled read without imposing a total duration on a playing video.
        LaunchedEffect(player, waiting) {
            while (waiting) {
                val buffered = player.bufferedPosition
                delay(45_000)
                if (player.playbackState == Player.STATE_BUFFERING && player.bufferedPosition <= buffered) {
                    failed = true
                    break
                }
            }
        }
        if (chrome.visible) {
            TransportRow(player, playing, state == Player.STATE_ENDED, waiting,
                onInteraction = { interaction++ }, playFocusRequester = null)
        } else if (waiting) CircularProgressIndicator(color = Color.White)
    }
}
