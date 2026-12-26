package w2t.local

import java.io.File
import org.json.JSONObject
import w2t.archive.archiveDigest
import w2t.archive.archiveScope
import w2t.archive.requiredObjects

internal enum class DetailsTab(val groups: List<Group>) {
    MEDIA(listOf(Group.PICTURES, Group.VIDEOS)),
    FILES(listOf(Group.DOCUMENTS, Group.STICKERS, Group.GIFS, Group.OTHER)),
    LINKS(emptyList()),
    AUDIO(listOf(Group.VOICE, Group.AUDIO))
}

internal data class ConversationContent(
    val rows: List<MediaRow>, val localBytes: Long, val verifiedBytes: Long?
)

internal data class VerifiedUsage(val bytes: Long?, val kinds: Map<String, String> = emptyMap())

/** Only the current binding's locally recorded, exact per-object readback proofs count.
 * A protected representation and a plain one never share proof. No TDLib inventory request. */
internal fun verifiedUsage(
    meta: JSONObject, missing: Set<String>, protected: Boolean, proof: (String) -> String?
): VerifiedUsage {
    val digests = requiredObjects(meta)
    if (digests.isEmpty() && meta.optJSONArray("media")?.length() != 0) return VerifiedUsage(null)
    val published = meta.optJSONObject("archiveObjects")
    val remote = mutableSetOf<Pair<String, Long>>()
    val kinds = mutableMapOf<String, String>()
    var total = 0L
    var unknown = false
    for (digest in digests) {
        if (!archiveDigest.matches(digest)) { unknown = true; continue }
        if (digest in missing) continue
        val receipt = proof(digest)
        val parts = receipt?.split('/')
        if (parts == null || parts.size != 4 || parts[0] !in setOf("raw", "media") ||
            (protected && parts[0] != "media") || !archiveDigest.matches(parts[3]) ||
            (published != null && published.optString(digest) != receipt)) {
            unknown = true
            continue
        }
        val message = parts[1].toLongOrNull()
        val bytes = parts[2].toLongOrNull()
        if (message == null || message <= 0 || bytes == null || bytes < 0 || bytes > Long.MAX_VALUE - total) {
            unknown = true
            continue
        }
        if (remote.add(parts[0] to message)) total += bytes
        kinds[digest] = parts[0]
    }
    return VerifiedUsage(total.takeUnless { unknown }, kinds)
}

internal fun localUsage(files: Collection<File>): Long =
    files.asSequence().filter(File::isFile).distinctBy { it.canonicalPath }.sumOf { it.length() }

/** Read only the active record, its own declared attachment paths and any durable occurrence
 * copies. Do not call the all-library catalog, evict files, or download media to calculate totals. */
internal fun ChatSession.conversationContent(chat: Snapshot, record: Record): ConversationContent {
    val id = chat.conversationId
    check(record.conversationId == id && record.meta.getString("hash") == chat.hash && library.isVisible(record))
    val drive = cloud.bound
    val scope = drive?.let { archiveScope(it.drive) }
    val prefs = app.getSharedPreferences("media-sync", 0)
    val usage = if (scope != null && library.owner(record) == scope && cloud.alive() &&
        prefs.getString("binding", null) == scope && !Library.archiveBlocked(prefs, scope, id)) {
        verifiedUsage(record.meta, prefs.getStringSet("missing/$scope/$id", null).orEmpty(),
            prefs.getBoolean("protect/$scope", false)) { prefs.getString("readback/$scope/$it", null) }
    } else VerifiedUsage(null)
    val files = library.attachments(record)
    val rows = record.occurrenceRows(files, emptyMap(), true) { chat.fileLinks() }.map { row ->
        val digest = row.occurrenceDigest
        if (digest != null && digest in usage.kinds) row.copy(verifiedKind = usage.kinds[digest]) else row
    }.sortedByDescending { it.date }
    val total = localUsage(files.map { it.second } + rows.map { it.target })
    check(cloud.bound === drive && library.isVisible(record))
    return ConversationContent(rows, total, usage.bytes)
}
