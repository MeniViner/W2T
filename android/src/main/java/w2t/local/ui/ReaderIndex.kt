package w2t.local.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import w2t.chat.ChatFilter
import w2t.chat.ChatMessage
import w2t.chat.MediaKind
import w2t.chat.mediaKind
import w2t.local.latestVisiblePosition

/** One sequential pass over the paged transcript. Sort comparisons never fault message pages.
 * The fingerprint is only a scroll hint, never a key for actions, playback or selection. */
internal class ReaderIndex private constructor(
    val metadata: List<ChatMessage>,
    val participants: Set<String>,
    private val fingerprints: IntArray
) {
    companion object {
        suspend fun read(messages: List<ChatMessage>): ReaderIndex {
            val names = mutableMapOf<String, String>()
            val hashes = IntArray(messages.size)
            val rows = ArrayList<ChatMessage>(messages.size)
            val context = currentCoroutineContext()
            for (i in messages.indices) {
                if (i % 128 == 0) context.ensureActive()
                val row = messages[i]
                hashes[i] = row.hashCode()
                val sender = row.sender?.let { names.getOrPut(it) { it } }
                rows.add(row.copy(sender = sender, text = "", time = ""))
            }
            return ReaderIndex(rows, names.keys, hashes)
        }
    }

    fun relocated(old: ReaderIndex, row: Int): Int? {
        if (this === old) return row
        val hash = old.fingerprints.getOrNull(row) ?: return null
        val hint = old.metadata[row]
        var preceding = 0
        for (i in 0 until row) if (old.fingerprints[i] == hash && old.metadata[i] == hint) preceding++
        return fingerprints.indices.firstOrNull { fingerprints[it] == hash && metadata[it] == hint && preceding-- == 0 }
    }

    fun prepare(filter: ChatFilter, zone: ZoneId, linked: Map<Int, Int>, accept: (Int) -> Boolean): ReaderRows {
        val visible = filter.copy(query = "").apply(metadata, zone.id).visible.filter(accept)
        val groups = MutableList(visible.size) { GroupPosition.SINGLE }
        val days = mutableMapOf<LocalDate, Int>()
        val visualMedia = setOf(MediaKind.PHOTO, MediaKind.VIDEO)
        val photos = mutableListOf<Int>()
        var previousDay: LocalDate? = null
        for ((position, row) in visible.withIndex()) {
            val message = metadata[row]
            if (row in linked && message.attachment?.let(::mediaKind) in visualMedia) photos.add(row)
            val instant = message.epochMillis
            val day = instant?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            if (day != null) days.putIfAbsent(day, position)
            if (instant != null && day == previousDay && message.sender != null && position > 0) {
                val previousRow = visible[position - 1]
                val previous = metadata[previousRow]
                if (kotlin.math.abs(row - previousRow) == 1 && previous.sender == message.sender &&
                    previous.epochMillis?.let { kotlin.math.abs(it - instant) <= 300_000L } == true) {
                    groups[position - 1] = if (groups[position - 1] == GroupPosition.SINGLE) GroupPosition.FIRST else GroupPosition.MIDDLE
                    groups[position] = GroupPosition.LAST
                }
            }
            previousDay = day
        }
        return ReaderRows(this, visible, latestVisiblePosition(visible, metadata), groups, days, photos)
    }
}

internal class ReaderRows(
    val index: ReaderIndex,
    val visible: List<Int>,
    val latest: Int,
    val groups: List<GroupPosition>,
    val days: Map<LocalDate, Int>,
    val photos: List<Int>
) {
    /** Walk pages in file order even when the displayed order is by sender or by type. */
    suspend fun matches(messages: List<ChatMessage>, query: String): List<Int> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val wanted = java.util.BitSet(messages.size)
        visible.forEach(wanted::set)
        val context = currentCoroutineContext()
        var row = wanted.nextSetBit(0)
        while (row >= 0) {
            context.ensureActive()
            val message = messages[row]
            if (!message.text.contains(needle, true) && message.sender?.contains(needle, true) != true) wanted.clear(row)
            row = wanted.nextSetBit(row + 1)
        }
        return visible.indices.filter { wanted[visible[it]] }
    }
}
