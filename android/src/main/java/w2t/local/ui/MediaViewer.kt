package w2t.local.ui

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.LocalPageVisibility
import com.drdisagree.teledrive.presentation.LocalSharedMedia
import com.drdisagree.teledrive.presentation.SlidePage
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.*
import w2t.cloud.LocalVideoPlayer
import w2t.local.LocalPlayback
import w2t.local.mediaLabel
import w2t.local.sendCopies

@Composable
fun MediaViewer(
    file: File,
    displayName: String,
    onClose: () -> Unit,
    onShare: () -> Unit,
    onSave: (() -> Unit)?,
    scope: CoroutineScope,
    mimeType: String = "",
    transitionKey: String = file.path,
    previousPhoto: (() -> Unit)? = null,
    nextPhoto: (() -> Unit)? = null,
    previewBytes: ByteArray? = null,
    resolveImage: (suspend () -> File)? = null
) {
    val context = LocalContext.current
    val actions = remember(transitionKey) { ViewerActions() }
    val back: () -> Unit = { actions.back(onClose) }
    when {
        mimeType.startsWith("image/") -> {
            // Resolution belongs to the caller, not the page that is still fading out after Back.
            var retry by remember(transitionKey) { mutableIntStateOf(0) }
            var full by remember(transitionKey) { mutableStateOf(file.takeIf { resolveImage == null }) }
            var unavailable by remember(transitionKey) { mutableStateOf(false) }
            LaunchedEffect(transitionKey, retry) {
                val resolver = resolveImage ?: return@LaunchedEffect
                try {
                    val copy = resolver()
                    ensureActive()
                    full = copy
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { unavailable = true }
            }
            SlidePage(back, slide = false, transparent = true) {
                key(transitionKey) {
                    PhotoSurface(transitionKey, displayName, full ?: previewBytes, retry, full == null,
                        unavailable, actions, previousPhoto, nextPhoto, onClose, onShare, onSave,
                        onError = { unavailable = true; full = null },
                        onRetry = {
                            unavailable = false
                            full = file.takeIf { resolveImage == null }
                            retry++
                        })
                }
            }
        }
        mimeType.startsWith("video/") -> LocalVideoPlayer(file, onClose, onShare, onSave)
        mimeType.startsWith("audio/") -> {
            var failed by remember(transitionKey) { mutableStateOf(false) }
            if (failed) {
                LaunchedEffect(Unit) {
                    Toast.makeText(context, R.string.w_attachment_failed, Toast.LENGTH_SHORT).show()
                    onClose()
                }
                return
            }
            SlidePage(back, slide = false) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    ViewerToolbar(actions, onClose, onShare, onSave)
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Text(mediaLabel(displayName), style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(16.dp))
                        LocalPlayback(file, inline = true, failed = { failed = true })
                    }
                }
            }
        }
        else -> LaunchedEffect(transitionKey) {
            scope.launch {
                try {
                    sendCopies(context, listOf(file), mimeType, share = false, displayName = displayName)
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

@Composable
internal fun PhotoSurface(
    transitionKey: String,
    displayName: String,
    source: Any?,
    retry: Int,
    loading: Boolean,
    unavailable: Boolean,
    actions: ViewerActions,
    previousPhoto: (() -> Unit)?,
    nextPhoto: (() -> Unit)?,
    close: () -> Unit,
    share: () -> Unit,
    save: (() -> Unit)?,
    onError: () -> Unit,
    onRetry: () -> Unit
) {
    val context = LocalContext.current
    val shared = LocalSharedMedia.current
    val visibility = LocalPageVisibility.current
    val image = if (shared != null && visibility != null) with(shared) {
        Modifier.sharedElement(rememberSharedContentState(transitionKey), visibility)
    } else Modifier
    var zoom by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val previous by rememberUpdatedState(previousPhoto)
    val next by rememberUpdatedState(nextPhoto)
    val dismiss by rememberUpdatedState(close)
    var drag by remember { mutableStateOf<Float?>(null) }
    val translation by animateFloatAsState(drag ?: 0f, if (drag == null) spring() else snap())
    val gestures = rememberTransformableState { zoomChange, panChange, _ ->
        zoom = (zoom * zoomChange).coerceIn(1f, 6f)
        offset = if (zoom == 1f) Offset.Zero else offset + panChange
    }
    // Only claim a single-finger gesture that started at base zoom. Once a second
    // pointer appears, the entire gesture belongs to transformable until all fingers lift.
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    val swipe = Modifier.pointerInput(transitionKey, rtl, actions.expanded) {
        if (actions.expanded) return@pointerInput
        try {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (zoom != 1f || actions.closed) return@awaitEachGesture
                val velocity = VelocityTracker()
                velocity.addPosition(down.uptimeMillis, down.position)
                var axis: DragAxis? = null
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: return@awaitEachGesture
                        if (change.id != down.id || change.isConsumed || zoom != 1f) return@awaitEachGesture
                        val delta = change.position - down.position
                        velocity.addPosition(change.uptimeMillis, change.position)
                        if (!change.pressed) {
                            val distance = if (axis == DragAxis.VERTICAL) delta.y else delta.x
                            when (finishDrag(axis, distance / density, velocity.calculateVelocity().y / density, rtl)) {
                                ViewerMotion.DISMISS -> {
                                    feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureEnd)
                                    actions.back(dismiss)
                                }
                                ViewerMotion.NEXT -> next?.invoke()
                                ViewerMotion.PREVIOUS -> previous?.invoke()
                                ViewerMotion.RETURN -> Unit
                            }
                            break
                        }
                        if (axis == null) axis = dragAxis(delta.x, delta.y, viewConfiguration.touchSlop)
                        if (axis != null) change.consume()
                        if (axis == DragAxis.VERTICAL) drag = delta.y
                    }
                } finally { drag = null }
            }
        } finally { drag = null }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().graphicsLayer {
            alpha = 1f - (abs(drag ?: translation) / (size.height * 0.55f)).coerceIn(0f, 0.95f)
        }.background(MaterialTheme.colorScheme.inverseSurface))
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Box(image.fillMaxSize().then(swipe)
                .transformable(state = gestures, canPan = { zoom > 1f }), contentAlignment = Alignment.Center) {
                if (source != null) AsyncImage(
                    model = remember(context, source, retry) {
                        ImageRequest.Builder(context).data(source)
                            .memoryCachePolicy(CachePolicy.DISABLED)
                            .diskCachePolicy(CachePolicy.DISABLED)
                            .networkCachePolicy(CachePolicy.DISABLED).build()
                    },
                    contentDescription = displayName,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        val dx = size.width * (zoom - 1f) / 2f
                        val dy = size.height * (zoom - 1f) / 2f
                        translationX = offset.x.coerceIn(-dx, dx)
                        translationY = offset.y.coerceIn(-dy, dy) + (drag ?: translation)
                    },
                    onError = { if (source is File) onError() }
                )
            }
            if (unavailable) {
                Surface(shape = MaterialTheme.shapes.large) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(tr(R.string.w_attachment_failed))
                        TextButton(onClick = onRetry) { Text(tr(R.string.chat_retry)) }
                    }
                }
            } else if (loading) {
                CircularProgressIndicator(Modifier.align(Alignment.BottomCenter).padding(24.dp), color = MaterialTheme.colorScheme.inverseOnSurface)
            }
            ViewerToolbar(actions, close, share, save, Modifier.align(Alignment.TopCenter))
            if (zoom > 1f) {
                Surface(Modifier.align(Alignment.BottomCenter).padding(16.dp), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface) {
                    Text("${(zoom * 100).toInt()}%", Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
