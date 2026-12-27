package w2t.chat

import java.text.Normalizer

private val phone = Regex("""\+[0-9 ()-]{7,24}""")
private val separators = Regex("""[ ()-]""")

private fun senderKey(name: String): String {
    val clean = Normalizer.normalize(name.trim(), Normalizer.Form.NFC)
    return if (phone.matches(clean)) clean.replace(separators, "") else clean
}

private data class TextKey(val sender: String?, val body: String, val instant: Long?, val wall: String?)

/**
 * Second pass for text exports of a known peer. A full match keeps the existing raw blocks.
 * Partial matches are proposals only. Neither a title nor matching date ranges pair messages.
 */
fun textOverlap(old: List<ChatMessage>, fresh: List<ChatMessage>, sameClock: Boolean): MergeResult? {
    if (old.isEmpty() || fresh.isEmpty()) return null
    fun keys(rows: List<ChatMessage>) = rows.map { row ->
        val instant = row.epochMillis.takeIf { sameClock }
        TextKey(row.sender?.let(::senderKey), Normalizer.normalize(row.text.trimEnd(), Normalizer.Form.NFC),
            instant, row.time.takeIf { instant == null })
    }
    if (old.any { it.attachment != null } || fresh.any { it.attachment != null }) return null
    val a = keys(old)
    val b = keys(fresh)
    if (a == b) return MergeResult(old.mapIndexed { i, row -> MergedEntry(row, i, i, false) },
        old.size, 0, 0, 0)
    // Do not reinterpret an incoming date under a different clock or reorder either source.
    fun ordered(rows: List<TextKey>): Boolean {
        var last = Long.MIN_VALUE
        for (row in rows) {
            val time = row.instant ?: return false
            if (time < last) return false
            last = time
        }
        return true
    }
    if (!sameClock || !ordered(a) || !ordered(b)) return null
    val counts = a.groupingBy { it }.eachCount()
    val common = b.groupingBy { it }.eachCount().filterKeys { it in counts }
    if (common.any { (key, n) -> counts[key] != n }) return null
    if (common.keys.count { it.sender != null && it.body.isNotBlank() } < 2) return null
    val entries = ArrayList<MergedEntry>()
    var i = 0
    var j = 0
    var matched = 0
    while (i < a.size || j < b.size) {
        val left = a.getOrNull(i)
        val right = b.getOrNull(j)
        when {
            left == right -> {
                entries += MergedEntry(old[i], i, j, false)
                i++
                j++
                matched++
            }
            left in common && right in common -> return null // crossed anchors
            right == null || (left != null && left !in common &&
                (right in common || checkNotNull(left.instant) <= checkNotNull(right.instant))) -> {
                entries += MergedEntry(old[i], i, null, false)
                i++
            }
            else -> {
                entries += MergedEntry(fresh[j], null, j, true)
                j++
            }
        }
    }
    return MergeResult(entries, matched, fresh.size - matched, old.size - matched, 0)
}

fun sameTextParticipants(old: Set<String>, fresh: Set<String>): Boolean =
    old.size == fresh.size && old.map(::senderKey).toSet() == fresh.map(::senderKey).toSet()
