package w2t.local

// ChatStamp displayOutputChatName, including direction marks inserted by Android shares.
private val prefix = Regex("""^(?:whatsapp\s+chat\s+with|צ[׳'’]אט\s+(?:ב[־-]?)?whatsapp\s+עם)(?:\s+|$)""", RegexOption.IGNORE_CASE)
private val marks = Regex("[\u200e\u200f\u202a-\u202e\u2066-\u2069\ufeff]")
internal fun chatTitle(source: String, transcript: String, fallback: String): String {
    val names = listOf(source, transcript).map {
        it.substringAfterLast('/').replace(marks, "").trim().replace(Regex("""(?i)\.(zip|txt)$"""), "").trim()
    }
    return (names.firstOrNull { prefix.containsMatchIn(it) && it.replace(prefix,"").isNotBlank() }
        ?: names.firstOrNull { it.isNotBlank() && !it.equals("_chat",true) }
        ?: fallback).replace(prefix,"").trim().take(200).ifBlank { fallback }
}

private val date = Regex("""^\s*\[?(\d{1,2})[./-](\d{1,2})[./-](?:\d{4}|\d{2}),?\s+\d{1,2}[:.]\d{2}""")
internal fun detectDayFirst(lines: Sequence<String>, fallback: Boolean): Boolean {
    for (line in lines.take(4096)) {
        val match = date.find(line.take(60).replace(marks,"")) ?: continue
        val left = match.groupValues[1].toInt()
        val right = match.groupValues[2].toInt()
        if (left in 13..31 && right in 1..12) return true
        if (right in 13..31 && left in 1..12) return false
    }
    return fallback
}

internal fun sentByMe(sender: String?, selected: String?): Boolean =
    if (selected != null) selected == sender else sender in setOf("You","אני","את/ה","את/ה (אני)")

internal fun Snapshot.resolvedOccurrenceDate(
    attachment: Int, message: Int, captureEpoch: (Int) -> Long? = { null }
): Long? {
    val occ = occurrence(attachment, message)
    if (occ != null && occ.outcome != w2t.save.MetadataOutcome.FAILED.name && occ.epochMillis > 0) {
        return occ.epochMillis
    }
    val attachmentOrigin = archivalOrigins.getOrNull(attachment).orEmpty()
    val attachmentTime = archivalTimes.getOrNull(attachment)?.takeIf { it > 0 }
    if (attachmentTime != null &&
        (attachmentOrigin == w2t.save.TimestampOrigin.CAPTURE.name || isCanonical(attachment, message))) {
        return attachmentTime
    }
    captureEpoch(attachment)?.takeIf { it > 0 }?.let { return it }
    return messages[message].epochMillis
}

internal fun Snapshot.downloadItems(captureEpoch: (Int) -> Long? = { null }): List<ExportItem> = buildList {
    val seen = mutableSetOf<Pair<String, Long?>>()
    for ((i, attachment) in links.linked) {
        val file = media[attachment]
        if (!file.isFile) continue
        val row = messages[i]
        // Prefer the archival decision: a preserved capture date must not be replaced by the
        // message date, while distinct message occurrences keep their own timestamps and
        // compatible final objects deduplicate.
        val date = resolvedOccurrenceDate(attachment, i, captureEpoch)
        val contentKey = sourceDigest(attachment).takeIf { it.length == 64 } ?: file.canonicalPath
        if (!seen.add(contentKey to date)) continue
        add(ExportItem(file, date, row.sender, exportName(attachment)))
    }
    for (i in links.unlinked) {
        val file = media[i]
        if (!file.isFile) continue
        val contentKey = sourceDigest(i).takeIf { it.length == 64 } ?: file.canonicalPath
        if (!seen.add(contentKey to null)) continue
        add(ExportItem(file, null, null, exportName(i)))
    }
}

internal fun importNameKey(owner: String?) = "import-self/" + owner.orEmpty()

// Compare display names only. Keep the exact source spelling for the reader.
internal fun importedSelf(preference: String?, participants: Collection<String>): String? {
    fun normalized(value: String) = java.text.Normalizer.normalize(
        value.replace(marks, "").trim(), java.text.Normalizer.Form.NFC
    ).lowercase(java.util.Locale.ROOT)
    val wanted = preference?.let(::normalized)?.takeIf { it.isNotBlank() } ?: return null
    return participants.distinct().singleOrNull { normalized(it) == wanted }
}
