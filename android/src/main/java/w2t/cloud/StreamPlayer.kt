package w2t.cloud

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.media.PartedTelegramDataSource

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun StreamPlayer(drive: BoundDrive, item: CloudFile, dismiss: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var failed by remember { mutableStateOf(false) }
    val player = remember(drive, item) { ExoPlayer.Builder(context).build() }
    DisposableEffect(player, owner) {
        val lifecycle = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player.pause() }
        owner.lifecycle.addObserver(lifecycle)
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failed = true }
        })
        val factory = ProgressiveMediaSource.Factory { PartedTelegramDataSource(drive.stream(item)) }
        player.setMediaSource(factory.createMediaSource(MediaItem.fromUri("w2t://stream/${item.label}")))
        player.prepare()
        player.playWhenReady = true
        onDispose {
            owner.lifecycle.removeObserver(lifecycle)
            player.release()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            if (failed) Text(stringResource(R.string.cloud_play_failed))
            else AndroidView(
                factory = { PlayerView(it).apply { controllerShowTimeoutMs = 0 } },
                update = { it.player = player },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxWidth().height(230.dp)
            )
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) } }
    )
}
