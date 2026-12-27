package w2t.local.ui

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import com.drdisagree.teledrive.R

@Composable
fun SelectionToolbar(
    selected: Set<Int>,
    visible: List<Int>,
    linkedMap: Map<Int, Int>,
    mediaOnly: Boolean,
    onClearSelection: () -> Unit,
    onToggleVisible: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onSave: () -> Unit,
) {
    val visibleSet = remember(visible) { visible.toSet() }
    val hidden = selected.count { it !in visibleSet }
    val hasFiles = selected.any { it in linkedMap }
    val hasText = selected.any { it !in linkedMap }
    ArchiveTopBar(
        navigationIcon = {
            ArchiveNavigationButton(onClick = onClearSelection) { Icon(Icons.Rounded.Close, tr(R.string.w_clear)) }
        },
        title = {
            Column {
                Text(selected.size.toString())
                if (hidden > 0) Text(tr(R.string.reader_hidden, hidden), style = MaterialTheme.typography.labelSmall)
            }
        },
        actions = {
            IconButton(onClick = onToggleVisible, enabled = visible.isNotEmpty()) {
                Icon(Icons.Rounded.SelectAll, tr(if (mediaOnly) R.string.cp_selection else R.string.w_visible))
            }
            if (hasText) IconButton(onClick = onCopy) { Icon(Icons.Rounded.ContentCopy, tr(R.string.rc_copy)) }
            if (hasFiles) IconButton(onClick = onSave) { Icon(Icons.Rounded.Download, tr(R.string.rc_save)) }
            IconButton(onClick = onShare) {
                Icon(Icons.Rounded.Share, tr(if (hasFiles) R.string.w_share_files else R.string.w_share))
            }
        }
    )
}
