package w2t.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import w2t.chat.ChatMessage
import w2t.cloud.ShareItem
import w2t.save.MediaSaver
import w2t.save.SaveOptions

/** Keep binder payloads bounded. Never truncate a selection or include raw attachment tokens. */
internal fun selectedText(
    rows: Set<Int>, messages: List<ChatMessage>, linked: Map<Int, Int>, includeAttribution: Boolean
): String? {
    val text = StringBuilder()
    for (id in rows.sorted()) {
        if (id in linked) continue
        val row = messages.getOrNull(id) ?: return null
        val prefix = if (includeAttribution) listOfNotNull(row.time, row.sender).joinToString(" ", postfix = " ") else ""
        if (text.length + prefix.length + row.text.length + 1 > 60_000) return null
        text.append(prefix).appendLine(row.text)
    }
    return text.toString()
}

internal suspend fun ChatSession.saveSelection(snapshot: Snapshot, items: List<ShareItem>) {
    val drive = cloud.bound
    withContext(Dispatchers.IO) {
        library.acquireReader(snapshot.conversationId).use {
            val record = library.mediaRecords().single { it.conversationId == snapshot.conversationId }
            check(record.meta.getString("hash") == snapshot.hash)
            val prefs = app.getSharedPreferences("chat.import", 0)
            val group = prefs.getBoolean("type", true)
            val combined = prefs.getBoolean("combineVisuals", true)
            for ((index, row) in items) {
                currentCoroutineContext().ensureActive()
                check(drive === cloud.bound && library.readable(record))
                if (row == null) check(snapshot.occurrences[index].orEmpty().size <= 1)
                else check(snapshot.links.linked[row] == index)
                val file = cloud.archivalFile(snapshot, index, row)
                val occurrence = snapshot.occurrence(index, row)
                val date = snapshot.occurrenceRow(index, row)?.let { snapshot.resolvedOccurrenceDate(index, it) }
                    ?: occurrence?.epochMillis?.takeIf { it > 0L && occurrence.outcome != "FAILED" }
                check(drive === cloud.bound && library.acceptsTarget(snapshot, snapshot.media[index]))
                val result = MediaSaver.save(app, file, date, null, SaveOptions(
                    folder = snapshot.title, groupByType = group,
                    zoneId = occurrence?.zone?.takeIf(String::isNotBlank) ?: snapshot.zone,
                    displayName = snapshot.exportName(index), conversationId = snapshot.conversationId,
                    combineVisuals = combined))
                check(result.bytesVerified && result.status in setOf("SAVED", "SKIPPED", "REPLACED"))
            }
        }
    }
}

internal suspend fun ChatSession.saveRows(rows: List<MediaRow>) {
    val chosen = rows.toList()
    check(chosen.isNotEmpty())
    for ((_, group) in chosen.groupBy { checkNotNull(it.chat).conversationId }) {
        val (snapshot, items) = withContext(Dispatchers.IO) {
            val chat = library.open(checkNotNull(group.first().chat))
            chat to group.map { it.itemIn(chat) }
        }
        saveSelection(snapshot, items)
    }
}
