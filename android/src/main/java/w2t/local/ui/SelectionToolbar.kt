package w2t.local.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.IconTooltip
import kotlinx.coroutines.CoroutineScope
import w2t.chat.ChatMessage

/**
 * Contextual selection toolbar shown when messages are selected.
 */
@Composable
fun SelectionToolbar(
    selected: Set<Int>,
    visible: List<Int>,
    messages: List<ChatMessage>,
    linkedMap: Map<Int, Int>, // row -> media index
    scope: CoroutineScope,
    onClearSelection: () -> Unit,
    onSelectAll: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val visibleSet = remember(visible) { visible.toSet() }
    val hidden = if (selected.isEmpty()) 0 else selected.count { it !in visibleSet }
    val allVisibleSelected = visible.isNotEmpty() && visible.all { it in selected }
    val hasFiles = selected.any { it in linkedMap }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Select all / Clear visible
            IconTooltip(tr(if (allVisibleSelected) R.string.w_clear else R.string.w_visible)) {
                IconButton(
                    onClick = if (allVisibleSelected) onClearSelection else onSelectAll,
                    enabled = visible.isNotEmpty()
                ) {
                    Icon(
                        if (allVisibleSelected) Icons.Rounded.Close else Icons.Rounded.SelectAll,
                        contentDescription = tr(if (allVisibleSelected) R.string.w_clear else R.string.w_visible)
                    )
                }
            }

            // Clear selection (when some selected but not all visible)
            if (selected.isNotEmpty() && !allVisibleSelected) {
                IconTooltip(tr(R.string.w_clear)) {
                    IconButton(onClick = onClearSelection) {
                        Icon(Icons.Rounded.Close, tr(R.string.w_clear))
                    }
                }
            }

            // Selected count
            if (selected.isNotEmpty()) {
                Text(
                    selected.size.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
            }

            // Share
            if (selected.isNotEmpty()) {
                val shareLabel = tr(if (hasFiles) R.string.w_share_files else R.string.w_share)
                IconTooltip(shareLabel) {
                    IconButton(onClick = onShare) {
                        Icon(Icons.Rounded.Share, shareLabel)
                    }
                }
            }

            // Hidden count indicator
            if (hidden > 0) {
                Text(
                    tr(R.string.reader_hidden, hidden),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 12.dp)
                )
            }
        }
    }
}

/**
 * Media grid selection toolbar.
 */
@Composable
fun MediaGridSelectionToolbar(
    selected: Set<Int>,
    visible: List<Int>,
    linkedMap: Map<Int, Int>, // row -> media index
    scope: CoroutineScope,
    onClearSelection: () -> Unit,
    onSelectAll: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val visibleSet = remember(visible) { visible.toSet() }
    val hidden = if (selected.isEmpty()) 0 else selected.count { it !in visibleSet }
    val allVisibleSelected = visible.isNotEmpty() && visible.all { it in selected }
    val hasFiles = selected.any { it in linkedMap }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Select all / Clear visible
        IconTooltip(tr(if (allVisibleSelected) R.string.w_clear else R.string.cp_selection)) {
            IconButton(
                onClick = if (allVisibleSelected) onClearSelection else onSelectAll,
                enabled = visible.isNotEmpty()
            ) {
                Icon(
                    if (allVisibleSelected) Icons.Rounded.Close else Icons.Rounded.SelectAll,
                    contentDescription = tr(if (allVisibleSelected) R.string.w_clear else R.string.cp_selection)
                )
            }
        }

        // Clear selection
        if (selected.isNotEmpty() && !allVisibleSelected) {
            IconTooltip(tr(R.string.w_clear)) {
                IconButton(onClick = onClearSelection) {
                    Icon(Icons.Rounded.Close, tr(R.string.w_clear))
                }
            }
        }

        // Selected count
        if (selected.isNotEmpty()) {
            Text(
                selected.size.toString(),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
        }

        // Share
        if (selected.isNotEmpty()) {
            val shareLabel = tr(if (hasFiles) R.string.w_share_files else R.string.w_share)
            IconTooltip(shareLabel) {
                IconButton(onClick = onShare) {
                    Icon(Icons.Rounded.Share, shareLabel)
                }
            }
        }

        // Hidden count
        if (hidden > 0) {
            Text(
                tr(R.string.reader_hidden, hidden),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = 12.dp)
            )
        }
    }
}