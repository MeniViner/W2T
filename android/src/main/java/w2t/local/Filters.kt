package w2t.local

import android.app.DatePickerDialog
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import w2t.chat.*

private const val FILTER_PREFS = "w2t.filters"

internal fun readChatFilter(context: Context, conversationId: String, legacyTitle: String = ""): ChatFilter {
    if (conversationId.isBlank() && legacyTitle.isBlank()) return ChatFilter()
    val prefs = context.getSharedPreferences(FILTER_PREFS, Context.MODE_PRIVATE)
    fun read(prefix: String): String? = prefs.getString("$prefix:$conversationId", null)
        ?: legacyTitle.takeIf { it.isNotBlank() }?.let { prefs.getString("$prefix:$it", null) }
    val first = read("from")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val sort = read("sort")
    return ChatFilter(from = first, sort = ChatSort.entries.firstOrNull { it.name == sort } ?: ChatSort.SOURCE)
}

private fun <T> Set<T>.toggle(value: T) = if (value in this) this - value else this + value

@Composable
private fun FilterRow(
    label: Int,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit
) {
    Text(stringResource(label), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary)
    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun Choice(label: String, active: Boolean, choose: () -> Unit) {
    com.drdisagree.teledrive.presentation.search.components.SearchFilterChip(
        selected = active, onClick = choose, label = label,
        leadingIcon = if (active) Icons.Rounded.Check else null
    )
}

@Composable
internal fun FilterControls(
    messages: List<ChatMessage>,
    zone: String,
    conversationId: String,
    legacyTitle: String,
    filter: ChatFilter,
    change: (ChatFilter) -> Unit
) {
    val context = LocalContext.current
    val zoneId = remember(zone) { ZoneId.of(zone) }
    val prefs = remember(context) { context.getSharedPreferences(FILTER_PREFS, Context.MODE_PRIVATE) }
    val key = conversationId.ifBlank { legacyTitle }
    val latest = prefs.getLong("export:$key", 0L).takeIf { it > 0L }
        ?.let { Instant.ofEpochMilli(it).atZone(zoneId).toLocalDate() }
        ?: legacyTitle.takeIf { it.isNotBlank() && it != key }
            ?.let { prefs.getLong("export:$it", 0L).takeIf { v -> v > 0L } }
            ?.let { Instant.ofEpochMilli(it).atZone(zoneId).toLocalDate() }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val options by produceState(emptyList<String>() to emptyList<MediaKind>()) {
        value = withContext(Dispatchers.IO) {
            val names = linkedSetOf<String>()
            val types = linkedSetOf<MediaKind>()
            messages.forEach { row ->
                row.sender?.let { names.add(it) }
                row.attachment?.let { types.add(mediaKind(it)) }
            }
            names.toList() to types.toList()
        }
    }
    val (participants,kinds) = options

    fun update(next: ChatFilter) {
        if (key.isNotBlank() && (next.from != filter.from || next.sort != filter.sort || next == ChatFilter())) {
            prefs.edit().putString("from:$key", next.from?.toString())
                .putString("sort:$key", next.sort.name).apply()
        }
        change(next)
    }

    fun pickDate(start: Boolean) {
        val selected = (if (start) filter.from else filter.untilInclusive) ?: LocalDate.now(zoneId)
        DatePickerDialog(context, { _, y, m, d ->
            val date = LocalDate.of(y, m + 1, d)
            update(if (start) filter.copy(from = date, untilInclusive = filter.untilInclusive?.takeIf { it >= date })
                else filter.copy(from = filter.from?.takeIf { it <= date }, untilInclusive = date))
        }, selected.year, selected.monthValue - 1, selected.dayOfMonth).show()
    }

    if (participants.isNotEmpty()) FilterRow(R.string.cf_senders) {
        items(participants, key = { it }) { name ->
            Choice("\u2068$name\u2069", name in filter.senders) {
                update(filter.copy(senders = filter.senders.toggle(name)))
            }
        }
    }
    if (kinds.isNotEmpty()) FilterRow(R.string.cf_type) {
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
            Choice(stringResource(label), type in filter.types) {
                update(filter.copy(types = filter.types.toggle(type)))
            }
        }
    }
    FilterRow(R.string.cf_calendar) {
        items(DatePreset.entries.filter { it != DatePreset.RESET && (it != DatePreset.LAST_EXPORT || latest != null) }) { preset ->
            val label = when (preset) {
                DatePreset.TODAY -> R.string.cf_today
                DatePreset.WEEK -> R.string.cf_week
                DatePreset.MONTH -> R.string.cf_month
                DatePreset.LAST_EXPORT -> R.string.cf_export
                DatePreset.RESET -> R.string.cf_reset
            }
            TextButton(onClick = {
                val day = FilterMemory(lastExportDay = latest).preset(preset, LocalDate.now(zoneId)).from
                update(filter.copy(from = day, untilInclusive = null))
            }) { Text(stringResource(label)) }
        }
    }
    TextButton(onClick = { pickDate(true) }) {
        Text(stringResource(R.string.cf_since, filter.from?.format(dateFormat) ?: stringResource(R.string.cf_any)))
    }
    TextButton(onClick = { pickDate(false) }) {
        Text(stringResource(R.string.cf_until, filter.untilInclusive?.format(dateFormat) ?: stringResource(R.string.cf_any)))
    }
    FilterRow(R.string.cf_order) {
        items(ChatSort.entries) { sort ->
            val label = when (sort) {
                ChatSort.SENDER -> R.string.cf_senders
                ChatSort.TYPE -> R.string.cf_type
                ChatSort.SOURCE -> R.string.cf_source
                ChatSort.NEWEST -> R.string.cf_newest
                ChatSort.OLDEST -> R.string.cf_oldest
            }
            Choice(stringResource(label), sort == filter.sort) { update(filter.copy(sort = sort)) }
        }
    }
    TextButton(onClick = { update(ChatFilter(query=filter.query)) }) { Text(stringResource(R.string.cf_reset)) }
}
