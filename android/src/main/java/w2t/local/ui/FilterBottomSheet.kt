package w2t.local.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassModalBottomSheet
import com.drdisagree.teledrive.presentation.search.components.SearchFilterChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import w2t.chat.ChatFilter
import w2t.chat.ChatSort
import w2t.chat.DatePreset
import w2t.chat.FilterMemory
import w2t.chat.MediaKind
import w2t.chat.mediaKind

/**
 * Enhanced filter bottom sheet using GlassModalBottomSheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilterBottomSheet(
    messages: List<w2t.chat.ChatMessage>,
    zone: String,
    conversationId: String,
    legacyTitle: String,
    filter: ChatFilter,
    visibleCount: Int,
    onFilterChange: (ChatFilter) -> Unit,
    onDismiss: () -> Unit,
    onFromDateClick: (() -> Unit)? = null,
    onUntilDateClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val zoneId = remember(zone) { java.time.ZoneId.of(zone) }
    val locale = context.resources.configuration.locales[0]
    val dateFormat = remember(locale) {
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale)
    }

    // Compute participants and media kinds
    val options by androidx.compose.runtime.produceState(emptyList<String>() to emptyList<MediaKind>()) {
        value = withContext(Dispatchers.IO) {
            val names = java.util.LinkedHashSet<String>()
            val types = java.util.LinkedHashSet<MediaKind>()
            messages.forEach { row ->
                row.sender?.let { names.add(it) }
                row.attachment?.let { types.add(mediaKind(it)) }
            }
            names.toList() to types.toList()
        }
    }
    val (participants, kinds) = options

    // Get last export date for "Since last export" preset
    val prefs = remember(context) { context.getSharedPreferences("w2t.filters", 0) }
    val key = conversationId.ifBlank { legacyTitle }
    val latest = prefs.getLong("export:$key", 0L).takeIf { it > 0L }
        ?.let { java.time.Instant.ofEpochMilli(it).atZone(zoneId).toLocalDate() }
        ?: legacyTitle.takeIf { it.isNotBlank() && it != key }
            ?.let { prefs.getLong("export:$it", 0L).takeIf { v -> v > 0L } }
            ?.let { java.time.Instant.ofEpochMilli(it).atZone(zoneId).toLocalDate() }

    fun update(next: ChatFilter) {
        if (key.isNotBlank() && (next.from != filter.from || next.sort != filter.sort || next == ChatFilter())) {
            prefs.edit().putString("from:$key", next.from?.toString())
                .putString("sort:$key", next.sort.name).apply()
        }
        onFilterChange(next)
    }

    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.w_filters_sort),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge
                )
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.w_done))
                }
            }

            // Results count
            Text(
                stringResource(R.string.cp_results, visibleCount),
                style = MaterialTheme.typography.labelLarge
            )

            androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))

            // Senders
            if (participants.isNotEmpty()) {
                FilterSectionHeader(stringResource(R.string.cf_senders))
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(participants, key = { it }) { name ->
                        FilterChipOption(
                            label = "\u2068$name\u2069",
                            selected = name in filter.senders,
                            onClick = { update(filter.copy(senders = filter.senders.toggle(name))) }
                        )
                    }
                }
                androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
            }

            // Media types
            if (kinds.isNotEmpty()) {
                FilterSectionHeader(stringResource(R.string.cf_type))
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(kinds) { type ->
                        val label = when (type) {
                            MediaKind.PHOTO -> R.string.cf_photo
                            MediaKind.VIDEO -> R.string.cf_video
                            MediaKind.VOICE -> R.string.cf_voice
                            MediaKind.STICKER -> R.string.cf_sticker
                            MediaKind.AUDIO -> R.string.cf_audio
                            MediaKind.GIF -> R.string.cf_gif
                            MediaKind.DOCUMENT -> R.string.cf_document
                            MediaKind.UNKNOWN -> R.string.cf_unknown
                        }
                        FilterChipOption(
                            label = stringResource(label),
                            selected = type in filter.types,
                            onClick = { update(filter.copy(types = filter.types.toggle(type))) }
                        )
                    }
                }
                androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
            }

            // Date presets
            FilterSectionHeader(stringResource(R.string.cf_calendar))
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(DatePreset.entries.filter { it != DatePreset.RESET && (it != DatePreset.LAST_EXPORT || latest != null) }) { preset ->
                    val label = when (preset) {
                        DatePreset.TODAY -> R.string.cf_today
                        DatePreset.WEEK -> R.string.cf_week
                        DatePreset.MONTH -> R.string.cf_month
                        DatePreset.LAST_EXPORT -> R.string.cf_export
                        DatePreset.RESET -> R.string.cf_reset
                    }
                    FilterChipOption(
                        label = stringResource(label),
                        selected = false, // Presets are actions, not toggles
                        onClick = {
                            val memory = FilterMemory(lastExportDay = latest)
                            val day = memory.preset(preset, java.time.LocalDate.now(zoneId)).from
                            update(filter.copy(from = day, untilInclusive = null))
                        }
                    )
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))

            // Custom date range
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(onClick = { onFromDateClick?.invoke() }) {
                    Text(
                        stringResource(
                            R.string.cf_since,
                            filter.from?.format(dateFormat) ?: stringResource(R.string.cf_any)
                        )
                    )
                }
                TextButton(onClick = { onUntilDateClick?.invoke() }) {
                    Text(
                        stringResource(
                            R.string.cf_until,
                            filter.untilInclusive?.format(dateFormat) ?: stringResource(R.string.cf_any)
                        )
                    )
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))

            // Sort order
            FilterSectionHeader(stringResource(R.string.cf_order))
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(ChatSort.entries) { sort ->
                    val label = when (sort) {
                        ChatSort.SENDER -> R.string.cf_senders
                        ChatSort.TYPE -> R.string.cf_type
                        ChatSort.SOURCE -> R.string.cf_source
                        ChatSort.NEWEST -> R.string.cf_newest
                        ChatSort.OLDEST -> R.string.cf_oldest
                    }
                    FilterChipOption(
                        label = stringResource(label),
                        selected = sort == filter.sort,
                        onClick = { update(filter.copy(sort = sort)) }
                    )
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))

            // Reset
            TextButton(onClick = { update(ChatFilter(query = filter.query)) }) {
                Text(stringResource(R.string.cf_reset))
            }

            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        }
    }
}

/** Section header for filter groups. */
@Composable
private fun FilterSectionHeader(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary
    )
}

/** Filter chip option using SearchFilterChip style. */
@Composable
private fun FilterChipOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    SearchFilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        leadingIcon = if (selected) Icons.Rounded.Check else null
    )
}

/** Extension for Set toggle. */
private fun <T> Set<T>.toggle(value: T): Set<T> =
    if (value in this) this - value else this + value