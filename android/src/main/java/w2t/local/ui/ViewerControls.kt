package w2t.local.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import kotlin.math.abs

internal enum class ViewerMotion { PREVIOUS, NEXT, DISMISS, RETURN }
internal enum class DragAxis { HORIZONTAL, VERTICAL }

internal fun dragAxis(x: Float, y: Float, slop: Float): DragAxis? = when {
    x * x + y * y <= slop * slop -> null
    abs(x) > abs(y) -> DragAxis.HORIZONTAL
    abs(y) > abs(x) -> DragAxis.VERTICAL
    else -> null
}

/** Distances in dp. A reversal or a high-velocity tap should never fling the page away. */
internal fun finishDrag(axis: DragAxis?, distance: Float, speed: Float, rtl: Boolean): ViewerMotion = when {
    axis == DragAxis.VERTICAL && (abs(distance) >= 100f ||
        abs(distance) >= 28f && abs(speed) >= 950f && speed * distance > 0f) -> ViewerMotion.DISMISS
    axis != DragAxis.HORIZONTAL || abs(distance) < 72f -> ViewerMotion.RETURN
    (distance < 0) != rtl -> ViewerMotion.NEXT
    else -> ViewerMotion.PREVIOUS
}

internal class ViewerActions {
    var expanded by mutableStateOf(false)
    var closed by mutableStateOf(false)
        private set

    fun back(close: () -> Unit) {
        if (expanded) expanded = false
        else if (!closed) {
            closed = true
            close()
        }
    }
}

/** A popup positions itself against its immediate layout parent. Only the button defines that box. */
@Composable
internal fun ViewerToolbar(
    actions: ViewerActions,
    close: () -> Unit,
    share: (() -> Unit)?,
    save: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Row(modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        FilledTonalIconButton(onClick = { actions.back(close) }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
        }
        if (share != null || save != null) {
            Box(Modifier.wrapContentSize()) {
                FilledTonalIconButton(onClick = { actions.expanded = true }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.MoreVert, tr(R.string.cp_more))
                }
                GlassDropdownMenu(actions.expanded, { actions.expanded = false }) {
                    if (share != null) DropdownMenuItem(
                        text = { Text(tr(R.string.w_attachment_share)) },
                        leadingIcon = { Icon(Icons.Rounded.Share, null) },
                        onClick = { actions.expanded = false; share() }
                    )
                    if (save != null) DropdownMenuItem(
                        text = { Text(tr(R.string.rc_save)) },
                        leadingIcon = { Icon(Icons.Rounded.Download, null) },
                        onClick = { actions.expanded = false; save() }
                    )
                }
            }
        }
    }
}
