package w2t.cloud

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import w2t.local.audioClock
import w2t.local.ui.ViewerActions
import kotlin.math.abs

internal data class VideoInfo(
    val name: String, val date: String = "", val caption: String = "",
    val gallery: (() -> Unit)? = null, val message: (() -> Unit)? = null,
    val previous: (() -> Unit)? = null, val next: (() -> Unit)? = null
)

internal class VideoControls {
    val actions = ViewerActions()
    var rendered by mutableStateOf(false)
    var visible by mutableStateOf(true)
    var scrub by mutableStateOf<Float?>(null)
    var duration by mutableLongStateOf(0)
    var seek by mutableStateOf<((Long) -> Unit)?>(null)
    var details by mutableStateOf(false)
}

@Composable
internal fun videoSwipe(info: VideoInfo, controls: VideoControls, close: () -> Unit): Modifier {
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latest by rememberUpdatedState(info)
    val dismiss by rememberUpdatedState(close)
    val blocked = controls.actions.expanded || controls.scrub != null || controls.details
    return Modifier.pointerInput(info.name, blocked, rtl) {
        if (blocked) return@pointerInput
        var delta = Offset.Zero
        detectDragGestures(onDragStart = { delta = Offset.Zero }, onDragEnd = {
            if (delta.y < -100.dp.toPx() && abs(delta.y) > abs(delta.x)) {
                feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureEnd)
                controls.actions.back(dismiss)
            }
            else if (abs(delta.x) > 72.dp.toPx() && abs(delta.x) > abs(delta.y)) {
                (if ((delta.x < 0) != rtl) latest.next else latest.previous)?.invoke()
            }
        }) { _, change -> delta += change }
    }
}

@Composable
internal fun BoxScope.VideoOverlay(
    info: VideoInfo, controls: VideoControls, position: Long, dismiss: () -> Unit,
    share: (() -> Unit)?, save: (() -> Unit)?
) {
    val actions = controls.actions
    val direction = LocalLayoutDirection.current
    if (controls.details) AlertDialog(onDismissRequest = { controls.details = false },
        title = { Text(tr(R.string.v5_info)) }, text = { Text(info.name + "\n" + info.date) },
        confirmButton = { TextButton({ controls.details = false }) { Text(tr(R.string.w_done)) } })
    if (!controls.visible && !actions.expanded) return
    val backdrop = Color.Black.copy(alpha = .72f)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(backdrop).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton({ actions.back(dismiss) }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
            }
            Column(Modifier.weight(1f)) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Text(tr(R.string.v5_video), style = MaterialTheme.typography.titleMedium)
                    if (info.date.isNotBlank()) Text(info.date, style = MaterialTheme.typography.labelMedium)
                }
            }
            IconButton({ share?.invoke() }, enabled = share != null,
                colors = IconButtonDefaults.iconButtonColors(disabledContentColor = Color.White.copy(alpha = .38f))) {
                Icon(Icons.Rounded.Share, tr(R.string.w_attachment_share))
            }
            Box {
                IconButton({ actions.expanded = true }) { Icon(Icons.Rounded.MoreVert, tr(R.string.cp_more)) }
                GlassDropdownMenu(actions.expanded, { actions.expanded = false }) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        @Composable fun option(label: Int, action: (() -> Unit)?) {
                            val icon = when (label) {
                                R.string.rc_save -> Icons.Rounded.Download
                                R.string.v5_gallery -> Icons.Rounded.Collections
                                R.string.f_jump_to_message -> Icons.Rounded.ChatBubbleOutline
                                R.string.w_attachment_share -> Icons.Rounded.Share
                                else -> Icons.Rounded.Info
                            }
                            DropdownMenuItem(text = { Text(tr(label)) }, enabled = action != null,
                                leadingIcon = { Icon(icon, null) },
                                onClick = { actions.expanded = false; action?.invoke() })
                        }
                        option(R.string.rc_save, save)
                        if (info.gallery != null) option(R.string.v5_gallery, info.gallery)
                        if (info.message != null) option(R.string.f_jump_to_message, info.message)
                        option(R.string.w_attachment_share, share)
                        option(R.string.v5_info) { controls.details = true }
                    }
                }
            }
        }
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(backdrop).padding(horizontal = 16.dp)) {
        if (info.caption.isNotBlank()) Text(info.caption, Modifier.fillMaxWidth(), maxLines = 3,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val duration = controls.duration
            val elapsed = controls.scrub?.toLong() ?: position
            val times = audioClock(elapsed) + " / " + if (duration > 0) audioClock(duration) else "–:–"
            val seek = tr(R.string.reader_seek)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (controls.seek != null && duration > 0) {
                    Slider(value = elapsed.toFloat().coerceIn(0f, duration.toFloat()),
                        onValueChange = { controls.scrub = it }, valueRange = 0f..duration.toFloat(),
                        onValueChangeFinished = {
                            controls.scrub?.let { controls.seek?.invoke(it.toLong()) }
                            controls.scrub = null
                        }, modifier = Modifier.weight(1f).semantics { contentDescription = seek; stateDescription = times })
                } else Box(Modifier.weight(1f).height(3.dp).background(Color.White.copy(alpha = .4f)))
                Text(times, style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
        }
    }
}
