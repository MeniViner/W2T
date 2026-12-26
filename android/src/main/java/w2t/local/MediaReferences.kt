package w2t.local

import org.json.JSONArray
import java.io.File
import w2t.cloud.BackupObject

/** Derived only from a parsed local transcript. Remote metadata cannot set jump targets. */
internal fun Snapshot.fileLinks(): JSONArray = JSONArray().also { result ->
    for ((row, index) in links.linked) {
        val message = messages[row]
        result.put(JSONArray().put(positions.getOrElse(index) { index }).put(row)
            .put(message.epochMillis ?: 0).put(messageKey(message)))
    }
}

private data class Link(val slot: Int, val row: Int, val time: Long, val key: String)
private fun JSONArray.links() = List(length()) { i ->
    val link = getJSONArray(i)
    Link(link.getInt(0), link.getInt(1), link.getLong(2), link.getString(3))
}.groupBy { it.slot }

/** An older import can move the previously first message down the transcript. */
internal fun matchesSlotDecision(origin: String, selected: Long, message: Long?): Boolean =
    origin != "MESSAGE" || selected <= 0L || selected == message

/** One visible choice = one occurrence. Only the attachment's first occurrence may
 * inherit a legacy slot correction. Unlinked files have no invented message date. */
internal fun Record.occurrenceRows(
    attachments: List<Pair<Int, File>>, inventory: Map<String, BackupObject>,
    exposeLinks: Boolean, fallback: () -> JSONArray
): List<MediaRow> = buildList {
    val links = if (exposeLinks && attachments.isNotEmpty())
        (meta.optJSONArray("fileLinks") ?: fallback()).links() else emptyMap()
    val decisions = parseOccurrences(meta).associateBy { it.attachment to it.key }
    val archive = archival()
    val sources = digests()
    val paths = meta.getJSONArray("paths")
    for ((slot, target) in attachments) {
        val source = sources.getOrNull(slot)
        val name = paths.optString(slot).substringAfterLast('/').ifBlank { target.name }
        val canonical = archive.getOrNull(slot)?.takeIf { it.length == 64 } ?: source
        val slotDate = meta.optJSONArray("archivalTimes")?.optLong(slot) ?: 0L
        val origin = meta.optJSONArray("archivalOrigins")?.optString(slot).orEmpty()
        val occurrences = links[slot].orEmpty()
        // Only reused slots with different dates need a physical identity check.
        // An intact source can still be prepared for any of its own occurrences.
        val onDisk by lazy { if (target.isFile) runCatching { w2t.cloud.fullHash(target) }.getOrNull() else null }
        val visible: List<Link?> = occurrences.ifEmpty { listOf(null) }
        for ((index, link) in visible.withIndex()) {
            val decision = decisions[slot to link?.key.orEmpty()]
            val exact = decision?.takeIf { it.verified && it.archival.length == 64 }
            val inheritsSlot = origin == "CAPTURE" || index == 0 &&
                (link == null || matchesSlotDecision(origin, slotDate, link.time))
            val digest = exact?.archival ?: if (inheritsSlot) canonical else source
            val backup = digest?.let(inventory::get)
            val date = decision?.epochMillis?.takeIf { it > 0 && decision.outcome != "FAILED" }
                ?: slotDate.takeIf { it > 0 && inheritsSlot }
                ?: link?.time ?: meta.optJSONArray("mediaTimes")?.optLong(slot) ?: 0L
            val durable = exact?.let { offlineOccurrence(dir, it.archival) }?.takeIf { it.isFile }
            val chosen = durable ?: target
            val local = chosen.isFile && (durable != null || occurrences.size <= 1 ||
                (onDisk != null && (onDisk == source || onDisk == digest)))
            val bytes = backup?.file?.bytes ?: exact?.bytes?.takeIf { it >= 0 }
                ?: if (local) chosen.length() else meta.optJSONArray("sourceBytes")?.optLong(slot)?.coerceAtLeast(0) ?: 0L
            val identity = "chat/$conversationId/${meta.getString("hash")}/$slot" + (link?.let { "/${it.row}/${it.key}" } ?: "")
            add(MediaRow(identity, name, title, chosen, local, bytes, date, backup, this@occurrenceRows, slot,
                occurrenceKey = link?.key, message = link?.row, decision = decision, occurrenceDigest = digest))
        }
    }
}

/** Reject a stale list tap after a merge instead of silently selecting the first message. */
internal fun MediaRow.messageIndex(snapshot: Snapshot): Int? {
    val record = requireNotNull(chat)
    check(record.conversationId == snapshot.conversationId && record.meta.getString("hash") == snapshot.hash)
    val index = if (snapshot.positions.isEmpty()) position else snapshot.positions.indexOf(position)
    check(index in snapshot.media.indices)
    if (message == null) {
        check(snapshot.occurrences[index].orEmpty().size <= 1)
        return snapshot.messageByAttachment[index]
    }
    check(snapshot.links.linked[message] == index && messageKey(snapshot.messages[message]) == occurrenceKey)
    return message
}

/** Count logical references separately from unique filesystem locations. */
internal class MediaReferences(records: List<Record>) {
    private val owners = mutableMapOf<String, Pair<String, Int>>()
    private val shared = mutableSetOf<String>()
    private val variants = mutableMapOf<Pair<String, Int>, MutableSet<String>>()
    private fun remember(slot: Pair<String, Int>, digest: String?) {
        if (digest == null || digest.length != 64) return
        if (owners.getOrPut(digest) { slot } != slot) shared += digest
    }
    init {
        for (record in records) {
            val id = record.conversationId
            val archival = record.archival()
            record.digests().forEachIndexed { i, source ->
                remember(id to i, source)
                remember(id to i, archival.getOrNull(i))
            }
            for (occurrence in parseOccurrences(record.meta)) {
                val slot = id to occurrence.attachment
                remember(slot, occurrence.source)
                remember(slot, occurrence.archival)
                variants.getOrPut(slot) { mutableSetOf() }.add(occurrence.archival)
            }
        }
    }
    fun shared(digest: String) = digest in shared

    fun exclusive(id: String, slot: Int, digests: Collection<String>, remote: String): Boolean {
        val key = id to slot
        return digests.isNotEmpty() && digests.all { it !in shared && owners[it] == key } &&
            variants[key].orEmpty().all { it == remote }
    }
}

/** Count cached, staged, prepared and TDLib-managed files only once, even when
 * a restored occurrence is already counted by a media tile. No user saves. */
internal fun additionalDeviceBytes(app: android.content.Context, rows: List<MediaRow>): Long =
    extraBytes(
        listOf(app.cacheDir, File(app.noBackupFilesDir, "archive-media"),
            File(app.noBackupFilesDir, "staging"), File(app.noBackupFilesDir, "transcript-archive"),
            File(app.filesDir, "tdlib")) + rows.mapNotNull { it.chat?.dir }.distinct().map { File(it, ".offline") },
        rows.filter { it.local }.map { it.target }
    )

internal fun extraBytes(roots: List<File>, counted: List<File>): Long {
    val seen = counted.mapTo(hashSetOf()) { it.canonicalPath }
    return roots.distinct().sumOf { root ->
        root.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && seen.add(it.canonicalPath) }
            .sumOf { it.length() }
    }
}

/** Confirmation scope for a logical move. A shared object is retained, never reclaimed. */
internal data class RemovalScope(val chats: Int, val messages: Int, val copies: Int, val shared: Int)

internal fun Library.removalImpact(id: String): RemovalScope {
    val records = allRecords()
    val target = records.single { it.conversationId == id && isVisible(it) }
    val references = references(records) ?: error("Incomplete library")
    val rows = target.occurrenceRows(attachments(target), emptyMap(), true) { open(target).fileLinks() }
    val sources = target.digests()
    val archived = target.archival()
    val shared = rows.mapNotNull { row ->
        val source = sources.getOrNull(row.position) ?: return@mapNotNull null
        val digest = row.decision?.archival?.takeIf { it.length == 64 }
            ?: archived.getOrNull(row.position)?.takeIf { it.length == 64 } ?: source
        digest.takeIf { references.shared(source) || references.shared(it) }
    }.distinct().size
    return RemovalScope(1, rows.count { it.message != null },
        rows.filter { it.local }.distinctBy { it.target.path }.size, shared)
}
