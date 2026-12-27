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
import w2t.local.mediaLabel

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
    searchMatch: Boolean = false,
    modifier: Modifier = Modifier,
    mediaKind: MediaKind? = null,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shapes = MaterialTheme.shapes

    // Determine bubble colors
    val (containerColor, contentColor) = when {
        isSelected -> colors.tertiaryContainer to colors.onTertiaryContainer
        searchMatch -> colors.secondaryContainer to colors.onSecondaryContainer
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
        modifier = modifier.fillMaxWidth().then(
            if (groupPosition == GroupPosition.SINGLE || groupPosition == GroupPosition.FIRST)
                Modifier.padding(top = 8.dp) else Modifier
        ),
        contentAlignment = when {
            system -> Alignment.Center
            mine -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        }
    ) {
        // Bubble is constrained to a fraction of the available width so long
        // messages wrap instead of stretching edge-to-edge.
        val maxBubbleWidth = maxWidth * 0.82f

        if (mediaKind == MediaKind.STICKER || mediaKind == MediaKind.PHOTO || mediaKind == MediaKind.VIDEO) {
            // The tile clips its own pixels. Sender, caption and sticker time sit on
            // the conversation background, with selection outside the image bounds.
            Row(
                Modifier.semantics { selected = isSelected }
                    .combinedClickable(onClick = onClick, onLongClick = onLongClick,
                        onLongClickLabel = tr(if (isSelected) R.string.reader_deselect else R.string.reader_select)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                @Composable fun cue() {
                    Icon(if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.Search,
                        null, Modifier.padding(horizontal = 4.dp).size(24.dp), tint = colors.primary)
                }
                if (mine && (isSelected || searchMatch)) cue()
                CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                    Column(Modifier.widthIn(max = maxBubbleWidth), verticalArrangement = Arrangement.spacedBy(4.dp),
                        horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                        if (showSenderName && !mine && !system) {
                            Text(senderName, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        }
                        content()
                        if (mediaKind == MediaKind.STICKER && timestamp != null) {
                            Text("\u2066$timestamp\u2069", style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (!mine && (isSelected || searchMatch)) cue()
            }
            return@BoxWithConstraints
        }

        Surface(
            modifier = Modifier
                .widthIn(max = maxBubbleWidth)
                .semantics { selected = isSelected }
                .combinedClickable(onClick = onClick, onLongClick = onLongClick,
                    onLongClickLabel = tr(if (isSelected) R.string.reader_deselect else R.string.reader_select))
                .clip(bubbleShape)
                .then(if (isSelected) Modifier.border(4.dp, colors.primary, bubbleShape) else Modifier),
            color = containerColor,
            contentColor = contentColor,
            shape = bubbleShape
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // Sender name (for incoming messages, only on first in group or after date change)
                if (showSenderName && !mine && !system) {
                    Text(
                        senderName,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelected || searchMatch) contentColor else colors.primary
                    )
                }

                // Message content
                content()

                // Timestamp (for non-system messages)
                if (!system && timestamp != null) {
                    Text(
                        "\u2066$timestamp\u2069",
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
        topStart = 16.dp, topEnd = 16.dp,
        bottomStart = 16.dp, bottomEnd = 8.dp
    )
    GroupPosition.FIRST -> RoundedCornerShape(
        topStart = 16.dp, topEnd = 16.dp,
        bottomStart = 16.dp, bottomEnd = 8.dp
    )
    GroupPosition.MIDDLE -> RoundedCornerShape(
        topStart = 16.dp, topEnd = 8.dp,
        bottomStart = 16.dp, bottomEnd = 8.dp
    )
    GroupPosition.LAST -> RoundedCornerShape(
        topStart = 16.dp, topEnd = 8.dp,
        bottomStart = 16.dp, bottomEnd = 8.dp
    )
}

/**
 * Bubble shape for incoming (other) messages.
 * Tail at bottom-start. Grouped: FIRST/MIDDLE/LAST/SINGLE have contextual corners.
 */
private fun bubbleShapeForOther(position: GroupPosition): Shape = when (position) {
    GroupPosition.SINGLE -> RoundedCornerShape(
        topStart = 16.dp, topEnd = 16.dp,
        bottomStart = 8.dp, bottomEnd = 16.dp
    )
    GroupPosition.FIRST -> RoundedCornerShape(
        topStart = 16.dp, topEnd = 16.dp,
        bottomStart = 8.dp, bottomEnd = 16.dp
    )
    GroupPosition.MIDDLE -> RoundedCornerShape(
        topStart = 8.dp, topEnd = 16.dp,
        bottomStart = 8.dp, bottomEnd = 16.dp
    )
    GroupPosition.LAST -> RoundedCornerShape(
        topStart = 8.dp, topEnd = 16.dp,
        bottomStart = 8.dp, bottomEnd = 16.dp
    )
}

/**
 * Content for a message with media attachment.
 */
@Composable
fun MessageMediaContent(
    file: java.io.File,
    previewBytes: ByteArray?,
    videoDuration: Long?,
    bytes: Long?,
    onOpen: () -> Unit,
    selecting: Boolean = false,
    visualKinds: Set<MediaKind>,
    toggleSelection: () -> Unit,
    isPreview: Boolean = false,
    transitionKey: String = file.path,
    timestamp: String? = null,
    displayName: String = file.name
) {
    val kind = remember(displayName) { mediaKind(displayName) }
    val isVisual = kind in visualKinds
    val local = file.isFile
    if (isVisual) {
        // Photo, video, sticker, GIF
        val shared = com.drdisagree.teledrive.presentation.LocalSharedMedia.current
        val dimensions by produceState<Pair<Float, Long?>>(4f / 3f to null, file, kind, previewBytes, local) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    if (local && kind == MediaKind.VIDEO) {
                        val retriever = android.media.MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(file.path)
                            val w = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                            val h = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                            val rotation = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
                            val duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                            mediaAspect(w, h, rotation == 90 || rotation == 270) to duration
                        } finally { retriever.release() }
                    } else {
                        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        if (local) android.graphics.BitmapFactory.decodeFile(file.path, bounds)
                        else if (previewBytes != null) android.graphics.BitmapFactory.decodeByteArray(previewBytes, 0, previewBytes.size, bounds)
                        val rotation = if (local) runCatching { androidx.exifinterface.media.ExifInterface(file).rotationDegrees }.getOrDefault(0) else 0
                        mediaAspect(bounds.outWidth, bounds.outHeight, rotation == 90 || rotation == 270) to null
                    }
                }.getOrDefault(4f / 3f to null)
            }
        }
        val tileModifier = Modifier.fillMaxWidth(if (kind == MediaKind.STICKER) 0.5f else 1f).aspectRatio(dimensions.first)
        val animatedModifier = if (shared == null || kind == MediaKind.VIDEO) {
            Modifier.fillMaxSize()
        } else {
            with(shared) {
                Modifier.fillMaxSize().sharedElementWithCallerManagedVisibility(
                    rememberSharedContentState(transitionKey),
                    !isPreview
                )
            }
        }
        // Measure the preview and both time labels against the same media bounds.
        Box(tileModifier) {
            AttachmentTile(file, animatedModifier, toggleSelection, previewBytes, displayName = displayName) {
                if (mediaTap(selecting) == MediaTap.TOGGLE_SELECTION) toggleSelection() else onOpen()
            }
            if (kind == MediaKind.PHOTO || kind == MediaKind.VIDEO) {
                Row(Modifier.fillMaxSize().padding(8.dp),
                    verticalAlignment = Alignment.Bottom) {
                    if (kind == MediaKind.VIDEO) {
                        (dimensions.second ?: videoDuration)?.takeIf { it > 0 }?.let {
                            MediaTime(w2t.local.audioClock(it))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (timestamp != null) MediaTime(timestamp)
                }
            }
        }
    } else {
        // Document, audio, etc.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.heightIn(min = 48.dp).combinedClickable(
                onClick = { if (mediaTap(selecting) == MediaTap.TOGGLE_SELECTION) toggleSelection() else onOpen() },
                onLongClick = toggleSelection
            )
        ) {
            Icon(
                if (kind in listOf(MediaKind.AUDIO, MediaKind.VOICE)) Icons.Rounded.PlayCircle else iconFor(displayName),
                tr(if (kind in listOf(MediaKind.AUDIO, MediaKind.VOICE)) R.string.cloud_play else R.string.w_attachment_open),
                Modifier.size(48.dp)
            )
            Column {
                Text(mediaLabel(displayName), maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (!local) Icon(Icons.Rounded.CloudDownload, tr(R.string.common_download), Modifier.size(16.dp))
                if (bytes != null && kind == MediaKind.DOCUMENT) {
                    Text(displayName.substringAfterLast('.', "").uppercase() + " · " +
                        android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, bytes),
                        style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun MediaTime(label: String) {
    Text("\u2066$label\u2069", style = MaterialTheme.typography.labelMedium, color = Color.White,
        modifier = Modifier.background(Color.Black.copy(alpha = 0.72f), MaterialTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 4.dp))
}

private fun mediaAspect(width: Int, height: Int, rotated: Boolean): Float {
    if (width <= 0 || height <= 0) return 4f / 3
    return (if (rotated) height.toFloat() / width else width.toFloat() / height).coerceIn(0.5f, 3f)
}

/**
 * Extracts message body text, removing attachment reference lines.
 */
fun extractBodyText(message: w2t.chat.ChatMessage, file: java.io.File?): String {
    val attachment = message.attachment?.trim()?.takeIf { it.isNotEmpty() } ?: return message.text
    return message.text.lineSequence().filterNot { line ->
        val token = attachmentMarks.replace(line, "").trim()
        when {
            token.startsWith("<attached:", ignoreCase = true) && token.endsWith('>') ->
                token.substringAfter(':').dropLast(1).trim() == attachment
            attachedSuffix.containsMatchIn(token) -> token.replace(attachedSuffix, "").trim() == attachment
            else -> file != null && token.isNotEmpty() && token == attachment && message.text.trim() == line.trim()
        }
    }.joinToString("\n").trim('\n', '\r')
}

private val attachedSuffix = Regex("""\s\((?:file attached|הקובץ מצורף|מצורף קובץ)\)$""", RegexOption.IGNORE_CASE)
private val attachmentMarks = Regex("[\u200e\u200f\u202a-\u202e\u2066-\u2069\ufeff]")
