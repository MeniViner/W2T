package w2t.local

import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import com.drdisagree.teledrive.R
import java.io.File
import kotlinx.coroutines.*

internal fun audioClock(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    return "%d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun LocalPlayback(
    file: File, inline: Boolean = false, startAt: Long = 0L, autoStart: Boolean = true,
    rememberPosition: (Long) -> Unit = {}, failed: () -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val player = remember(file, context) {
        ExoPlayer.Builder(context).build().apply { setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true) }
    }
    val onPosition by rememberUpdatedState(rememberPosition)
    var playing by remember(player) { mutableStateOf(false) }
    var duration by remember(player) { mutableLongStateOf(0L) }
    var position by remember(player) { mutableLongStateOf(startAt) }
    fun update() {
        duration = player.duration.coerceAtLeast(0L)
        position = player.currentPosition.coerceAtLeast(0L)
        onPosition(position)
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = failed()
            override fun onEvents(player: Player, events: Player.Events) {
                playing = player.isPlaying
                if (inline) update()
            }
        }
        player.addListener(listener)
        // Explicit file-only data source, no manifest handling or remote fallback.
        player.setMediaSource(ProgressiveMediaSource.Factory(FileDataSource.Factory())
            .createMediaSource(MediaItem.fromUri(Uri.fromFile(file))))
        player.setHandleAudioBecomingNoisy(true)
        if (startAt > 0L) player.seekTo(startAt)
        player.prepare()
        player.playWhenReady = autoStart && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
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
        LaunchedEffect(playing, player) {
            while (playing) {
                update()
                delay(250)
            }
        }
        var scrub by remember(player) { mutableStateOf<Float?>(null) }
        val elapsed = scrub?.toLong() ?: position
        val seek = tr(R.string.reader_seek)
        val times = "\u2066${audioClock(elapsed)} / ${if (duration > 0L) audioClock(duration) else "–:–"}\u2069"
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                if (playing) player.pause() else {
                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                    player.play()
                }
            }) {
                Icon(if (playing) Icons.Rounded.PauseCircle else Icons.Rounded.PlayCircle,
                    tr(if (playing) R.string.share_pause else R.string.cloud_play), Modifier.size(24.dp))
            }
            Column(Modifier.weight(1f)) {
                rememberVoice(file)?.peaks?.let { peaks ->
                    VoiceWaveform(peaks, elapsed.toFloat() / duration.coerceAtLeast(1L))
                }
                // Material Slider handles logical start, gestures and accessibility in both directions.
                Slider(value = elapsed.toFloat().coerceIn(0f, duration.toFloat()),
                    onValueChange = { scrub = it }, valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                    enabled = duration > 0L,
                    onValueChangeFinished = {
                        scrub?.let {
                            player.seekTo(it.toLong())
                            update()
                        }
                        scrub = null
                    }, modifier = Modifier.semantics {
                        contentDescription = seek
                        stateDescription = times
                    })
                Text(times, style = MaterialTheme.typography.labelMedium)
            }
        }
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
    file: File, displayName: String, close: () -> Unit, onShare: (() -> Unit)? = null, onSave: (() -> Unit)? = null,
    resolve: suspend () -> File = { file }
) {
    val context = LocalContext.current
    val available by produceState<Boolean?>(null, file) {
        value = withContext(Dispatchers.IO) { runCatching { privateAttachment(context, file) }.getOrDefault(false) }
    }
    val mime = remember(displayName) {
        when (val ext = displayName.substringAfterLast('.', "").lowercase()) {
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
    val scope = rememberCoroutineScope()
    val share: () -> Unit = onShare ?: {
        scope.launch {
            try { sendCopies(context, listOf(resolve()), mime, displayName = displayName) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                android.widget.Toast.makeText(context, R.string.w_attachment_error, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")) {
        w2t.local.ui.MediaViewer(file, displayName, close, share, onSave, scope, mime)
    } else {
        LaunchedEffect(file) {
            try { sendCopies(context, listOf(resolve()), mime, false, displayName); close() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
}
