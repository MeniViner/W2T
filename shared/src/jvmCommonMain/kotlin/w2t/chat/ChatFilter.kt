package w2t.chat

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class MediaKind { PHOTO, VIDEO, VOICE, STICKER, AUDIO, GIF, DOCUMENT, UNKNOWN }

// The same WebP container also carries ordinary images. Match only the export
// token in the leaf, never a "Stickers" folder or an arbitrary transparent file.
private val stickerLeaf = Regex(
    """(?:STK-[0-9]{8}-WA[0-9]{4,}|[0-9]+-STICKER-[0-9]{4}(?:-[0-9]{2}){5})\.webp""",
    RegexOption.IGNORE_CASE
)

fun mediaKind(name: String): MediaKind = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg", "png", "heic" -> MediaKind.PHOTO
    "mp4", "mov", "m4v", "3gp" -> MediaKind.VIDEO
    "opus" -> MediaKind.VOICE
    "webp" -> if (stickerLeaf.matches(name.substringAfterLast('/').substringAfterLast('\\')))
        MediaKind.STICKER else MediaKind.PHOTO
    "gif" -> MediaKind.GIF
    "ogg", "m4a", "mp3", "aac" -> MediaKind.AUDIO
    "pdf", "doc", "docx", "vcf", "txt", "xls", "xlsx", "ppt", "pptx", "zip" -> MediaKind.DOCUMENT
    else -> MediaKind.UNKNOWN
}

data class FilterResult(val visible: List<Int>, val visibleSelected: Int, val hiddenSelected: Int)
enum class ChatSort { SOURCE, NEWEST, OLDEST, SENDER, TYPE }
enum class DatePreset { TODAY, WEEK, MONTH, LAST_EXPORT, RESET }

data class ChatFilter(
    val from: LocalDate? = null,
    val untilInclusive: LocalDate? = null,
    val senders: Set<String> = emptySet(),
    val types: Set<MediaKind> = emptySet(),
    val query: String = "",
    val sort: ChatSort = ChatSort.SOURCE
) {
    fun apply(rows: List<ChatMessage>, zoneId: String, selected: Set<Int> = emptySet()): FilterResult {
        val zone = ZoneId.of(zoneId)
        val needle = query.trim()
        val visible = rows.indices.filter { i ->
            val row = rows[i]
            if (senders.isNotEmpty() && row.sender !in senders) return@filter false
            if (types.isNotEmpty() && row.attachment?.let(::mediaKind) !in types) return@filter false
            if (needle.isNotEmpty() && !row.text.contains(needle, true) && row.sender?.contains(needle, true) != true) return@filter false
            if (from == null && untilInclusive == null) return@filter true
            val date = row.epochMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: return@filter false
            (from == null || date >= from) && (untilInclusive == null || date <= untilInclusive)
        }
        val count = visible.count { it in selected }
        val sorted = when (sort) {
            ChatSort.SENDER -> visible.sortedBy { rows[it].sender.orEmpty().lowercase() }
            ChatSort.TYPE -> visible.sortedBy { rows[it].attachment?.let(::mediaKind)?.ordinal ?: Int.MAX_VALUE }
            ChatSort.SOURCE -> visible
            ChatSort.NEWEST -> visible.sortedByDescending { rows[it].epochMillis }
            ChatSort.OLDEST -> visible.sortedBy { rows[it].epochMillis ?: Long.MAX_VALUE }
        }
        return FilterResult(sorted, count, selected.count { it in rows.indices } - count)
    }
}

/** Persist this per confirmed conversation. Reset keeps the last successful export day. */
data class FilterMemory(
    val from: LocalDate? = null,
    val sort: ChatSort = ChatSort.NEWEST,
    val lastExportDay: LocalDate? = null
) {
    fun preset(preset: DatePreset, today: LocalDate) = copy(from = when (preset) {
        DatePreset.TODAY -> today
        DatePreset.WEEK -> today.minusDays(6)
        DatePreset.MONTH -> today.minusDays(29)
        DatePreset.LAST_EXPORT -> lastExportDay
        DatePreset.RESET -> null
    })

    fun recorded(confirmed: Iterable<ChatMessage>, zoneId: String): FilterMemory {
        val zone = ZoneId.of(zoneId)
        val day = confirmed.mapNotNull { row ->
            row.epochMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        }.maxOrNull() ?: return this
        return copy(lastExportDay = maxOf(lastExportDay ?: day, day))
    }
}
