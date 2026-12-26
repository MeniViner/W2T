package w2t.local

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import w2t.cloud.ShareItem

internal enum class FileProtection { ALL, ORDINARY, PROTECTED }

internal fun MediaRow.originalDay(): LocalDate? {
    if (date <= 0L) return null
    val zone = sequenceOf(decision?.zone, chat?.meta?.optString("zone"))
        .filterNotNull().filter(String::isNotBlank)
        .mapNotNull { runCatching { ZoneId.of(it) }.getOrNull() }.firstOrNull() ?: return null
    return Instant.ofEpochMilli(date).atZone(zone).toLocalDate()
}

/** The visible ordering is also the order frozen by Share and Save. No implicit slot expansion. */
internal fun List<MediaRow>.visibleFiles(
    query: String, group: Group, location: Location, order: Ordering, protection: FileProtection
): List<MediaRow> = filtered(query, group, location, order).filter { row ->
    (group != Group.AUDIO || row.group == Group.AUDIO) && when (protection) {
        FileProtection.ALL -> true
        FileProtection.ORDINARY -> row.backup?.kind == "raw"
        FileProtection.PROTECTED -> row.backup?.kind == "media"
    }
}

internal data class FileSection(val date: LocalDate?, val rows: List<MediaRow>)

internal fun List<MediaRow>.gallerySections(oldest: Boolean): List<FileSection> {
    val groups = groupBy { it.originalDay() }
    val days = groups.keys.filterNotNull().sorted().let { if (oldest) it else it.asReversed() }
    return buildList {
        for (day in days) add(FileSection(day, groups.getValue(day)))
        groups[null]?.let { add(FileSection(null, it)) }
    }
}

/** Count visible occurrences, sum only distinct archival objects or physical slots. */
internal fun List<MediaRow>.storageSize(): Long? {
    val seen = HashSet<String>()
    var bytes = 0L
    for (row in this) {
        val key = row.backup?.let { "object/${it.messageId}" }
            ?: row.decision?.archival?.takeIf { it.length == 64 }?.let { "digest/$it" }
            ?: "slot/${row.chat?.conversationId}/${row.position}/${row.target.path}"
        if (!seen.add(key)) continue
        if (row.bytes <= 0L) return null
        bytes += row.bytes
    }
    return bytes
}

internal fun List<MediaRow>.eligibleCopies(): List<MediaRow> =
    filter { it.local && it.backup != null && it.reclaimableBytes > 0L }.distinctBy { it.target.path }

internal fun MediaRow.itemIn(snapshot: Snapshot): ShareItem {
    val row = messageIndex(snapshot)
    val index = if (snapshot.positions.isEmpty()) position else snapshot.positions.indexOf(position)
    require(index in snapshot.media.indices)
    return ShareItem(index, row)
}

internal fun MediaRow.referenceIn(snapshot: Snapshot): ShareRef {
    val item = itemIn(snapshot)
    return ShareRef(snapshot.conversationId, snapshot.hash, position, item.message, bytes)
}

internal fun ShareRef.itemIn(snapshot: Snapshot): ShareItem {
    check(snapshot.conversationId == chat && snapshot.hash == revision)
    val index = if (snapshot.positions.isEmpty()) slot else snapshot.positions.indexOf(slot)
    require(index in snapshot.media.indices)
    if (row != null) check(snapshot.links.linked[row] == index)
    else check(snapshot.occurrences[index].orEmpty().size <= 1)
    return ShareItem(index, row)
}

/** Keep selection through filter changes, but never send a hidden or stale occurrence. */
internal fun List<MediaRow>.visibleSelection(ids: Set<String>): List<MediaRow> =
    if (ids.isEmpty()) emptyList() else filter { it.id in ids }

// Keep oversized selections across rotation without sending thousands of full occurrence
// IDs through Binder. Only the matching retained screen can resolve its opaque token.
// Small sets remain recoverable after process death as before.
internal class FileSelectionMemory {
    private var retained: Pair<String, Set<String>>? = null
    val saver = androidx.compose.runtime.saveable.Saver<Set<String>, Any>(
        save = { ids ->
            if (ids.sumOf { it.length.toLong() } <= 85_000L) {
                retained = null
                ArrayList(ids)
            } else {
                retained?.takeIf { it.second === ids }?.first
                    ?: java.util.UUID.randomUUID().toString().also { retained = it to ids }
            }
        },
        restore = { saved ->
            when (saved) {
                is String -> retained?.takeIf { it.first == saved }?.second
                is List<*> -> saved.filterIsInstance<String>().toSet()
                else -> null
            }
        }
    )
}

/** The selector and each day header occupy a full grid line. Count actual items,
 * not rows or columns, so a layout change still resolves the same occurrence. */
internal fun List<FileSection>.tileIndex(id: String, gallery: Boolean): Int? {
    var index = 1
    for (section in this) {
        if (gallery) index++
        val item = section.rows.indexOfFirst { it.id == id }
        if (item >= 0) return index + item
        index += section.rows.size
    }
    return null
}
