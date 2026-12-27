package w2t.local.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.ui.semantics.*
import com.drdisagree.teledrive.presentation.components.GroupedList
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Sort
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
    applied: ChatFilter,
    draft: ChatFilter?,
    onDraftChange: (ChatFilter) -> Unit,
    acceptRow: (Int) -> Boolean,
    onFilterChange: (ChatFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val zoneId = remember(zone) { java.time.ZoneId.of(zone) }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) {
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale)
    }

    // Compute participants and media kinds
    val options by androidx.compose.runtime.produceState(emptyList<String>() to emptyList<MediaKind>(), messages) {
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

    val filter = draft ?: applied
    var dateField by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val invalidRange = filter.from?.let { from -> filter.untilInclusive?.isBefore(from) } == true
    val visibleCount by produceState<Int?>(null, filter, messages) {
        value = null
        value = withContext(Dispatchers.Default) {
            filter.copy(sort = ChatSort.SOURCE).apply(messages, zone).visible.count(acceptRow)
        }
    }
    fun update(next: ChatFilter) = onDraftChange(next)
    val tick = w2t.local.rememberFilterTick()
    fun applyChanges() {
        val next = filter
        if (key.isNotBlank() && (next.from != applied.from || next.sort != applied.sort || next == ChatFilter())) {
            prefs.edit().putString("from:$key", next.from?.toString())
                .putString("sort:$key", next.sort.name).apply()
        }
        tick(next != applied)
        onFilterChange(next)
        onDismiss()
    }
    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.w_filters_sort), style = MaterialTheme.typography.titleLarge)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(12.dp))
                GroupedList(horizontalPadding = 0.dp) {
                    add {
                        Box {
                            var expanded by remember { mutableStateOf(false) }
                            SettingsClickRow(
                                title = stringResource(R.string.cf_order),
                                subtitle = stringResource(sortLabel(filter.sort)),
                                onClick = { expanded = true },
                                trailing = { Icon(Icons.Rounded.ArrowDropDown, null) }
                            )
                            GlassDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                ChatSort.entries.forEach { order ->
                                    val active = filter.sort == order
                                    DropdownMenuItem(leadingIcon = { Icon(Icons.Rounded.Sort, null) },
                                        text = { Text(stringResource(sortLabel(order))) },
                                        modifier = Modifier.semantics { selected = active },
                                        trailingIcon = if (active) { { Icon(Icons.Rounded.Check, null) } } else null,
                                        onClick = { expanded = false; update(filter.copy(sort = order)) }
                                    )
                                }
                            }
                        }
                    }
                }
                if (participants.isNotEmpty()) {
                    FilterSectionHeader(stringResource(R.string.cf_senders))
                    FilterChoices {
                        participants.forEach { name ->
                            FilterChipOption("\u2068$name\u2069", name in filter.senders) {
                                update(filter.copy(senders = filter.senders.toggle(name)))
                            }
                        }
                    }
                }
                if (kinds.isNotEmpty()) {
                    FilterSectionHeader(stringResource(R.string.cf_type))
                    FilterChoices {
                        kinds.forEach { type ->
                            FilterChipOption(stringResource(when (type) {
                                MediaKind.PHOTO -> R.string.cf_photo
                                MediaKind.VIDEO -> R.string.cf_video
                                MediaKind.VOICE -> R.string.cf_voice
                                MediaKind.STICKER -> R.string.cf_sticker
                                MediaKind.AUDIO -> R.string.cf_audio
                                MediaKind.GIF -> R.string.cf_gif
                                MediaKind.DOCUMENT -> R.string.cf_document
                                MediaKind.UNKNOWN -> R.string.cf_unknown
                            }), type in filter.types) {
                                update(filter.copy(types = filter.types.toggle(type)))
                            }
                        }
                    }
                }
                FilterSectionHeader(stringResource(R.string.cf_calendar))
                val today = java.time.LocalDate.now(zoneId)
                FilterChoices {
                    DatePreset.entries.filter { it != DatePreset.RESET && (it != DatePreset.LAST_EXPORT || latest != null) }
                        .forEach { preset ->
                            val day = FilterMemory(lastExportDay = latest).preset(preset, today).from
                            val end = today.takeUnless { preset == DatePreset.LAST_EXPORT }
                            val active = day == filter.from && end == filter.untilInclusive
                            FilterChipOption(stringResource(when (preset) {
                                DatePreset.TODAY -> R.string.cf_today
                                DatePreset.WEEK -> R.string.cf_week
                                DatePreset.MONTH -> R.string.cf_month
                                DatePreset.LAST_EXPORT -> R.string.cf_export
                                DatePreset.RESET -> R.string.cf_reset
                            }), active) {
                                update(filter.copy(from = day.takeUnless { active }, untilInclusive = end.takeUnless { active }))
                            }
                        }
                }
                GroupedList(Modifier.padding(vertical = 8.dp), horizontalPadding = 0.dp) {
                    add {
                        SettingsClickRow(stringResource(R.string.cf_since,
                            filter.from?.format(dateFormat)?.let { "\u2068$it\u2069" } ?: stringResource(R.string.cf_any)),
                            { dateField = "from" })
                    }
                    add {
                        SettingsClickRow(stringResource(R.string.cf_until,
                            filter.untilInclusive?.format(dateFormat)?.let { "\u2068$it\u2069" } ?: stringResource(R.string.cf_any)),
                            { dateField = "until" })
                    }
                }
            }
            if (invalidRange) Text(stringResource(R.string.reader_range), color = MaterialTheme.colorScheme.error)
            else Text(visibleCount?.let { stringResource(R.string.cp_results, it) } ?: "…",
                Modifier.padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ update(ChatFilter(query = filter.query)) }, Modifier.weight(1f)) {
                    Text(stringResource(R.string.cf_reset))
                }
                Button(::applyChanges, enabled = !invalidRange && visibleCount != null) {
                    Text(stringResource(R.string.reader_apply))
                }
            }
        }
    }
    dateField?.let { field ->
        val start = field == "from"
        val date = if (start) filter.from else filter.untilInclusive
        val picker = rememberDatePickerState(initialSelectedDateMillis = date?.toEpochDay()?.times(86_400_000L))
        fun choose(day: java.time.LocalDate?) {
            update(if (start) filter.copy(from = day) else filter.copy(untilInclusive = day))
            dateField = null
        }
        DatePickerDialog(onDismissRequest = { dateField = null }, confirmButton = {
            TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                choose(pickerDay(checkNotNull(picker.selectedDateMillis)))
            }) { Text(stringResource(R.string.w_done)) }
        }, dismissButton = {
            TextButton(onClick = { choose(null) }) { Text(stringResource(R.string.cf_any)) }
        }) { DatePicker(picker) }
    }

}

private fun sortLabel(sort: ChatSort) = when (sort) {
    ChatSort.SENDER -> R.string.cf_senders
    ChatSort.TYPE -> R.string.cf_type
    ChatSort.SOURCE -> R.string.cf_source
    ChatSort.NEWEST -> R.string.cf_newest
    ChatSort.OLDEST -> R.string.cf_oldest
}

@Composable
private fun FilterChoices(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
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
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
        SearchFilterChip(
            selected = selected,
            onClick = onClick,
            label = label,
            leadingIcon = if (selected) Icons.Rounded.Check else null
        )
    }
}

/** Extension for Set toggle. */
private fun <T> Set<T>.toggle(value: T): Set<T> =
    if (value in this) this - value else this + value
