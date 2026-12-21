package w2t.local.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.LocalPageVisibility
import com.drdisagree.teledrive.presentation.LocalSharedMedia
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import com.drdisagree.teledrive.presentation.SlidePage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import w2t.local.sendCopies
import java.io.File

/**
 * Full-screen media viewer with zoom/pan for images,
 * and inline controls for video/audio.
 */
@Composable
fun MediaViewer(
    file: java.io.File,
    displayName: String,
    onClose: () -> Unit,
    onShare: () -> Unit,
    scope: CoroutineScope,
    mimeType: String = "",
) {
    val context = LocalContext.current
    val isImage = mimeType.startsWith("image/")
    val isVideo = mimeType.startsWith("video/")
    val isAudio = mimeType.startsWith("audio/")

    var failed by remember(file) { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    if (isImage) {
        // Image viewer with zoom/pan and shared element transition
        val shared = LocalSharedMedia.current
        val visibility = LocalPageVisibility.current
        var zoom by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }

        val gestures = rememberTransformableState { zoomChange, panChange, _ ->
            zoom = (zoom * zoomChange).coerceIn(1f, 6f)
            if (zoom == 1f) {
                offset = Offset.Zero
            } else {
                offset = offset + panChange
            }
        }

        // Shared element modifier for transition
        val imageModifier = if (shared != null && visibility != null) with(shared) {
            Modifier.sharedElement(rememberSharedContentState(file.path), visibility)
        } else Modifier

        com.drdisagree.teledrive.presentation.SlidePage(onClose, slide = false) {
            Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    contentAlignment = Alignment.Center
                ) {
                    AsyncImage(
                        model = remember(context, file) {
                            ImageRequest.Builder(context).data(file)
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .networkCachePolicy(CachePolicy.DISABLED).build()
                        },
                        contentDescription = displayName,
                        modifier = imageModifier
                            .fillMaxSize()
                            .transformable(state = gestures)
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                val dx = size.width * (zoom - 1f) / 2f
                                val dy = size.height * (zoom - 1f) / 2f
                                translationX = offset.x.coerceIn(-dx, dx)
                                translationY = offset.y.coerceIn(-dy, dy)
                            },
                        onError = { failed = true }
                    )
                }

                // Top toolbar
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentAlignment = Alignment.TopStart
                ) {
                    FilledTonalIconButton(onClick = onClose) {
                        Icon(Icons.Rounded.ArrowBack, tr(R.string.w_back))
                    }
                }

                // Top end menu
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentAlignment = Alignment.TopEnd
                ) {
                    FilledTonalIconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, tr(R.string.cp_more))
                    }
                    GlassDropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(tr(R.string.w_attachment_share)) },
                            leadingIcon = { Icon(Icons.Rounded.Share, null) },
                            onClick = {
                                menuExpanded = false
                                scope.launch { onShare() }
                            }
                        )
                    }
                }

                // Zoom indicator
                if (zoom > 1f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = Color.Black.copy(alpha = 0.7f),
                            contentColor = Color.White
                        ) {
                            Text(
                                "${(zoom * 100).toInt()}%",
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }
    } else if (isVideo) {
        // Video player
        com.drdisagree.teledrive.presentation.SlidePage(onClose, slide = false) {
            Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                w2t.local.LocalPlayback(file, failed = { })
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentAlignment = Alignment.TopStart
                ) {
                    FilledTonalIconButton(onClick = onClose) {
                        Icon(Icons.Rounded.ArrowBack, tr(R.string.w_back))
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentAlignment = Alignment.TopEnd
                ) {
                    FilledTonalIconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, tr(R.string.cp_more))
                    }
                    GlassDropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(tr(R.string.w_attachment_share)) },
                            leadingIcon = { Icon(Icons.Rounded.Share, null) },
                            onClick = {
                                menuExpanded = false
                                scope.launch { onShare() }
                            }
                        )
                    }
                }
            }
        }
    } else if (isAudio) {
        // Audio player with waveform-style controls
        com.drdisagree.teledrive.presentation.SlidePage(onClose, slide = false) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    // Album art placeholder
                    Box(
                        modifier = Modifier
                            .size(200.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
                    ) {
                        Icon(
                            Icons.Rounded.MusicNote,
                            null,
                            modifier = Modifier.align(Alignment.Center).size(64.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp))
                    Text(
                        displayName,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                    Text(
                        tr(R.string.w_voice),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.height(32.dp))
                    // Playback controls
                    w2t.local.LocalPlayback(file, inline = true, failed = { })
                    androidx.compose.foundation.layout.Spacer(Modifier.height(32.dp))
                    // Share button
                    FilledTonalButton(onClick = { scope.launch { onShare() } }) {
                        Icon(Icons.Rounded.Share, null, Modifier.padding(end = 8.dp))
                        Text(tr(R.string.w_attachment_share))
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentAlignment = Alignment.TopStart
                ) {
                    FilledTonalIconButton(onClick = onClose) {
                        Icon(Icons.Rounded.ArrowBack, tr(R.string.w_back))
                    }
                }
            }
        }
    } else {
        // Document/other - open with system viewer via copied temp file (not auto-share)
        val context = LocalContext.current
        androidx.compose.runtime.LaunchedEffect(file) {
            scope.launch {
                try {
                    // Copy to outgoing cache and open with ACTION_VIEW (not share)
                    // sendCopies with share=false handles this correctly
                    w2t.local.sendCopies(context, listOf(file), mimeType, share = false, displayName = displayName)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    Toast.makeText(context, R.string.w_attachment_error, Toast.LENGTH_SHORT).show()
                } finally {
                    onClose()
                }
            }
        }
    }
}