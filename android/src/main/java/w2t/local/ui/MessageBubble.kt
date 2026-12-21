package w2t.local.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.iconFor
import w2t.chat.MediaKind
import w2t.chat.mediaKind
import w2t.local.AttachmentTile
import w2t.local.MediaTap
import w2t.local.mediaTap

/**
 * Position of a message within a consecutive group from the same sender.
 */
enum class GroupPosition {
    SINGLE,      // Only message in group
    FIRST,       // First message in group
    MIDDLE,      // Middle message in group
    LAST,        // Last message in group
}

/**
 * Polished message bubble with contextual corner geometry based on group position.
 */
@Composable
fun MessageBubble(
    mine: Boolean,
    system: Boolean,
    groupPosition: GroupPosition,
    showSenderName: Boolean,
    senderName: String,
    timestamp: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    isSelected: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shapes = MaterialTheme.shapes

    // Determine bubble colors
    val (containerColor, contentColor) = when {
        isSelected -> colors.tertiaryContainer to colors.onTertiaryContainer
        system -> colors.surfaceContainerLow to colors.onSurface
        mine -> colors.primaryContainer to colors.onPrimaryContainer
        else -> colors.surfaceContainerHigh to colors.onSurface
    }

    // Determine bubble shape based on group position and direction
    val bubbleShape = when {
        system -> shapes.extraLarge
        mine -> bubbleShapeForMine(groupPosition)
        else -> bubbleShapeForOther(groupPosition)
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = when {
            system -> Alignment.Center
            mine -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        }
    ) {
        // Bubble is constrained to a fraction of the available width so long
        // messages wrap instead of stretching edge-to-edge.
        val maxBubbleWidth = maxWidth * 0.82f

        Surface(
            modifier = Modifier
                .widthIn(max = maxBubbleWidth)
                .semantics { selected = isSelected }
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .clip(bubbleShape)
                .border(if (isSelected) 2.dp else 0.dp, if (isSelected) colors.primary else Color.Transparent, bubbleShape),
            color = containerColor,
            contentColor = contentColor,
            shape = bubbleShape
        ) {
            // No padding here - content provides its own padding
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                // Sender name (for incoming messages, only on first in group or after date change)
                if (showSenderName && !mine && !system) {
                    Text(
                        senderName,
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.primary
                    )
                }

                // Message content
                content()

                // Timestamp (for non-system messages)
                if (!system && timestamp != null) {
                    Text(
                        timestamp,
                        modifier = Modifier.align(Alignment.End),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.78f)
                    )
                }
            }
        }
    }
}

/**
 * Bubble shape for outgoing (mine) messages.
 * Tail at bottom-end. Grouped: FIRST/MIDDLE/LAST/SINGLE have contextual corners.
 */
private fun bubbleShapeForMine(position: GroupPosition): Shape = when (position) {
    GroupPosition.SINGLE -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 18.dp,
        bottomStart = 18.dp, bottomEnd = 4.dp
    )
    GroupPosition.FIRST -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 18.dp,
        bottomStart = 18.dp, bottomEnd = 4.dp
    )
    GroupPosition.MIDDLE -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 4.dp,
        bottomStart = 18.dp, bottomEnd = 4.dp
    )
    GroupPosition.LAST -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 4.dp,
        bottomStart = 18.dp, bottomEnd = 4.dp
    )
}

/**
 * Bubble shape for incoming (other) messages.
 * Tail at bottom-start. Grouped: FIRST/MIDDLE/LAST/SINGLE have contextual corners.
 */
private fun bubbleShapeForOther(position: GroupPosition): Shape = when (position) {
    GroupPosition.SINGLE -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 18.dp,
        bottomStart = 4.dp, bottomEnd = 18.dp
    )
    GroupPosition.FIRST -> RoundedCornerShape(
        topStart = 18.dp, topEnd = 18.dp,
        bottomStart = 4.dp, bottomEnd = 18.dp
    )
    GroupPosition.MIDDLE -> RoundedCornerShape(
        topStart = 4.dp, topEnd = 18.dp,
        bottomStart = 4.dp, bottomEnd = 18.dp
    )
    GroupPosition.LAST -> RoundedCornerShape(
        topStart = 4.dp, topEnd = 18.dp,
        bottomStart = 4.dp, bottomEnd = 18.dp
    )
}

/**
 * Content for a message with media attachment.
 */
@Composable
fun MessageMediaContent(
    file: java.io.File,
    message: w2t.chat.ChatMessage,
    playing: java.io.File?,
    onError: () -> Unit,
    onOpen: () -> Unit,
    selected: Boolean,
    selecting: Boolean = false,
    visualKinds: Set<MediaKind>,
    toggleSelection: () -> Unit,
    isPreview: Boolean = false,
) {
    val kind = remember(file) { mediaKind(file.name) }
    val isVisual = kind in visualKinds
    val isVoice = kind == MediaKind.VOICE

    if (!file.isFile) {
        // Cloud file - show download button
        TextButton(onClick = { if (mediaTap(selecting) == MediaTap.TOGGLE_SELECTION) toggleSelection() else onOpen() }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.CloudDownload, null, Modifier.size(20.dp))
                Text(
                    if (isVoice) tr(R.string.w_voice) else file.name,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
        }
    } else if (playing == file) {
        // Playing voice message inline
        w2t.local.LocalPlayback(file, inline = true) {
            onError()
        }
    } else if (isVisual) {
        // Photo, video, sticker, GIF
        val shared = com.drdisagree.teledrive.presentation.LocalSharedMedia.current
        val tileModifier = Modifier.width(244.dp).height(186.dp)
        val animatedModifier = if (shared == null || kind == MediaKind.VIDEO) {
            tileModifier
        } else {
            with(shared) {
                tileModifier.sharedElementWithCallerManagedVisibility(
                    rememberSharedContentState(file.path),
                    !isPreview
                )
            }
        }
        AttachmentTile(file, animatedModifier, toggleSelection) {
            // Selection mode is about any selected row, not only this one:
            // tapping unselected media while selecting must add it, not open it.
            if (mediaTap(selecting) == MediaTap.TOGGLE_SELECTION) toggleSelection() else onOpen()
        }
    } else {
        // Document, audio, etc.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.clickable {
                if (mediaTap(selecting) == MediaTap.TOGGLE_SELECTION) toggleSelection() else onOpen()
            }
        ) {
            Icon(
                if (kind in listOf(MediaKind.AUDIO, MediaKind.VOICE)) Icons.Rounded.PlayCircle else iconFor(file.name),
                tr(if (kind in listOf(MediaKind.AUDIO, MediaKind.VOICE)) R.string.cloud_play else R.string.w_attachment_open),
                Modifier.size(36.dp)
            )
            Text(
                if (isVoice) tr(R.string.w_voice) else file.name,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Extracts message body text, removing attachment reference lines.
 */
fun extractBodyText(message: w2t.chat.ChatMessage, file: java.io.File?): String {
    if (file == null || message.attachment.isNullOrBlank()) return message.text
    return message.text.lineSequence().filterNot { line ->
        line.contains(message.attachment.orEmpty()) &&
        (mediaKind(file.name) == MediaKind.VOICE || line.endsWith(")")) || line.startsWith("<attached:", true)
    }.joinToString("\n").trim()
}