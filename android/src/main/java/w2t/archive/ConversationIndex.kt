package w2t.archive

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments

internal val archiveDigest = Regex("[a-f0-9]{64}")
internal val archiveConversationId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
internal fun safeArchivePath(path: String): Boolean = path.isNotBlank() && path.split('/').none {
    it.isBlank() || it.startsWith('.') || it.any { character -> character == '\\' || character.isISOControl() }
}
internal fun digestArchiveBytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

/** Immutable index generations. Keep a session cache of validated, content-addressed documents. */
internal class ConversationIndex(private val documents: CloudDocuments, private val scratch: File) {
    data class Entry(
        val conversationId: String,
        val history: List<String>,
        val deleted: Boolean,
        val generation: Long,
        val trashAt: Long? = null,
        val keepMedia: Boolean = false
    )

    /** Entries contains only safe heads. An unscoped failure may hide any conversation's tombstone. */
    data class Catalog(
        val entries: Map<String, Entry>,
        val objects: Map<String, CloudDocument>,
        val conflicts: Set<String>,
        val unknownDamage: Boolean,
        private val generations: Map<String, Map<Long, Entry>>
    ) {
        fun blocked(id: String) = unknownDamage || id in conflicts

        /** Only follow contiguous, overlapping immutable generations beyond the ten-label window. */
        fun ancestry(entry: Entry): List<String> {
            val labels = entry.history.toMutableList()
            val prior = generations[entry.conversationId].orEmpty()
            var current = entry
            while (current.generation > 1 && current.history.size == 10) {
                val previous = prior[current.generation - 1] ?: break
                if (previous.history != current.history) {
                    if (previous.deleted || previous.history.take(9) != current.history.drop(1)) break
                    previous.history.getOrNull(9)?.let(labels::add)
                }
                current = previous
            }
            return labels
        }
    }

    private val lock = Mutex()
    private val parsed = mutableMapOf<String, Entry?>()

    suspend fun catalog(): Catalog = withContext(Dispatchers.IO) { lock.withLock { readCatalog() } }

    // A legacy caption has no type. A locally computed transcript digest is still authoritative
    // for its type even when that upload's readback was interrupted or corrupt.
    suspend fun noteTranscript(label: String) = lock.withLock { parsed[label] = null }

    suspend fun register(
        conversationId: String, archiveLabel: String, isCurrent: suspend () -> Boolean = { true },
        acceptsPrevious: (String?) -> Boolean = { true }
    ): Boolean = withContext(Dispatchers.IO) {
        require(conversationId.isNotBlank()) { "conversationId must not be blank" }
        require(archiveConversationId.matches(conversationId)) { "Invalid conversationId" }
        require(archiveDigest.matches(archiveLabel)) { "Invalid archive label" }
        lock.withLock {
            if (!isCurrent()) return@withLock false
            val catalog = readCatalog()
            if (catalog.blocked(conversationId)) return@withLock false
            val existing = catalog.entries[conversationId]
            if (existing?.deleted == true || !isCurrent()) return@withLock false
            if (existing?.history?.firstOrNull() == archiveLabel) {
                // An accepted send can have lost its acknowledgement. A parsed caption and
                // cached catalog alone cannot finish a pending publication.
                val label = parsed.entries.singleOrNull { it.value == existing }?.key ?: return@withLock false
                val temp = File(scratch, "index-retry-${UUID.randomUUID()}")
                try {
                    documents.readBack(label, temp)
                    return@withLock temp.length() in 1..MAX_BYTES && digestArchiveBytes(temp.readBytes()) == label &&
                        isCurrent() && readCatalog().entries[conversationId] == existing
                } finally {
                    temp.delete()
                }
            }
            if (!acceptsPrevious(existing?.history?.firstOrNull()) || archiveLabel in existing?.history.orEmpty()) return@withLock false
            val entry = Entry(conversationId, (listOf(archiveLabel) + existing?.history.orEmpty()).take(10),
                false, Math.addExact(existing?.generation ?: 0, 1), existing?.trashAt)
            write(entry, isCurrent)
        }
    }

    suspend fun getLatest(conversationId: String): String? =
        catalog().entries[conversationId]?.takeUnless { it.deleted }?.history?.firstOrNull()

    suspend fun getAll(conversationId: String): List<String> = catalog().entries[conversationId]?.history.orEmpty()

    suspend fun isDeleted(conversationId: String): Boolean = catalog().entries[conversationId]?.deleted == true

    suspend fun listConversations(): List<String> = catalog().entries.keys.toList()

    suspend fun exists(): Boolean = catalog().entries.isNotEmpty()

    suspend fun markDeleted(conversationId: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = readCatalog().entries[conversationId] ?: return@withLock false
            current.deleted || write(current.copy(deleted = true, trashAt = null, keepMedia = false, generation = Math.addExact(current.generation, 1))) { true }
        }
    }

    /** An undo can only undo the exact dated tombstone. Undated legacy deletions stay fenced. */
    suspend fun changeTrash(id: String, change: w2t.local.TrashChange, isCurrent: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!isCurrent() || change.at <= 0) return@withLock false
                val catalog = readCatalog()
                val current = catalog.entries[id] ?: return@withLock false
                if (current.history.first() != change.label || change.label !in catalog.objects) return@withLock false
                if (change.deleted) {
                    if (current.deleted) return@withLock current.trashAt == change.at && current.keepMedia == change.retain
                    if ((current.trashAt ?: 0) >= change.at) return@withLock false
                } else {
                    if (!current.deleted) return@withLock true // cancelled locally before publication
                    if (current.trashAt != change.at) return@withLock false
                }
                write(current.copy(generation = Math.addExact(current.generation, 1), deleted = change.deleted,
                    trashAt = change.at, keepMedia = change.deleted && change.retain)) { isCurrent() }
            }
        }

    private suspend fun write(entry: Entry, isCurrent: suspend () -> Boolean): Boolean {
        val bytes = JSONObject().put("magic", MAGIC).put("conversationId", entry.conversationId)
            .put("currentArchiveLabel", entry.history.first().takeUnless { entry.deleted })
            .put("deleted", entry.deleted).put("generation", entry.generation)
            .apply { entry.trashAt?.let { put("trashAt", it).put("keepMedia", entry.keepMedia) } }
            .put("history", JSONArray(entry.history)).toString().toByteArray()
        val label = digestArchiveBytes(bytes)
        if (!isCurrent()) return false
        documents.writeAndVerify(label, bytes, scratch, index = true)
        parsed[label] = entry
        return isCurrent() && readCatalog().entries[entry.conversationId] == entry
    }

    private suspend fun readCatalog(): Catalog {
        check(scratch.isDirectory || scratch.mkdirs())
        // Listing failures, cancellation and Telegram waits propagate to the retry scheduler.
        val listing = documents.snapshot()
        val objects = listing.filter { archiveDigest.matches(it.label) }.associateBy { it.label }
        val conflicts = mutableSetOf<String>()
        var unknown = listing.any { it.kind.startsWith("index") && !archiveDigest.matches(it.label) }
        val generations = mutableMapOf<String, MutableMap<Long, Entry>>()
        for ((label, cached) in parsed) {
            if (cached != null && label !in objects) conflicts += cached.conversationId
        }
        for ((label, document) in objects) {
            if (document.kind == "transcript-v1" || document.kind == "transcript-v2") continue
            if (document.kind !in setOf("", "index-v1")) {
                unknown = true
                continue
            }
            if (document.bytes != null && document.bytes !in 1..MAX_BYTES) {
                if (document.kind.isNotEmpty()) unknown = true
                continue
            }
            val entry = if (parsed[label] != null || document.kind.isEmpty() && parsed.containsKey(label)) parsed[label] else try {
                readIndex(document).also { parsed[label] = it }
            } catch (e: InvalidIndex) {
                // Never cache a failed download. A healthy rescan can release this scope.
                if (e.owner == null) unknown = true else conflicts += e.owner
                continue
            }
            if (entry == null) continue
            val history = generations.getOrPut(entry.conversationId) { mutableMapOf() }
            val other = history.putIfAbsent(entry.generation, entry)
            if (other != null && other != entry) conflicts += entry.conversationId
        }
        // Immutable generations must prove a continuous chain. A higher generation cannot
        // silently replace a parent or resurrect a tombstone from a partially listed branch.
        for ((id, all) in generations) {
            val ordered = all.values.sortedBy { it.generation }
            if (ordered.first().generation != 1L || ordered.first().history.size != 1 ||
                ordered.first().trashAt != null || ordered.zipWithNext().any { (parent, child) ->
                    val gap = child.generation - parent.generation
                    when {
                        // A fresh client may only see part of a long history. Prove the overlap,
                        // but never follow ancestry across a gap or infer an intervening restore.
                        gap > 1 -> parent.deleted || child.deleted || parent.trashAt != child.trashAt ||
                            gap >= child.history.size ||
                            child.history.drop(gap.toInt()) != parent.history.take(10 - gap.toInt())
                        parent.deleted -> child.deleted || parent.trashAt == null ||
                            child.trashAt != parent.trashAt || child.history != parent.history
                        child.deleted -> child.history != parent.history ||
                            (child.trashAt != null && child.trashAt <= (parent.trashAt ?: 0))
                        else -> child.history.drop(1) != parent.history.take(9) ||
                            child.history.first() in parent.history || child.trashAt != parent.trashAt
                    }
                }) conflicts += id
        }
        val heads = if (unknown) emptyMap() else generations.filterKeys { it !in conflicts }
            .mapValues { (_, all) -> all.values.maxBy { it.generation } }
        return Catalog(heads, objects, conflicts, unknown, generations)
    }

    private class InvalidIndex(val owner: String? = null) : Exception()

    private suspend fun readIndex(document: CloudDocument): Entry? {
        val temp = File(scratch, "index-${UUID.randomUUID()}")
        try {
            try {
                document.download(temp)
            } catch (e: java.security.GeneralSecurityException) {
                throw InvalidIndex()
            } catch (e: java.io.EOFException) {
                throw InvalidIndex()
            } catch (e: IllegalArgumentException) {
                throw InvalidIndex()
            } catch (e: IllegalStateException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw InvalidIndex()
            }
            if (temp.length() !in 1..MAX_BYTES) {
                if (document.kind.isEmpty()) return null
                throw InvalidIndex()
            }
            val bytes = temp.readBytes()
            if (digestArchiveBytes(bytes) != document.label) throw InvalidIndex()
            val json = try {
                JSONObject(bytes.toString(Charsets.UTF_8))
            } catch (_: JSONException) { throw InvalidIndex() }
            if (json.optString("magic") != MAGIC) {
                if (document.kind.isEmpty() && json.optString("magic") == "W2T-TRANSCRIPT-V1") return null
                throw InvalidIndex()
            }
            // Scope damage only after authenticating the complete content and recognizing its schema.
            val id = (json.opt("conversationId") as? String)?.takeIf(archiveConversationId::matches)
                ?: throw InvalidIndex()
            return parse(json, id) ?: throw InvalidIndex(id)
        } finally {
            temp.delete()
        }
    }

    private fun parse(json: JSONObject, id: String): Entry? {
        try {
            val generation = json.getLong("generation")
            require(json.get("generation").let { it is Int || it is Long })
            val deleted = json.get("deleted") as? Boolean ?: return null
            val history = json.getJSONArray("history")
            require(generation > 0 && history.length() in 1..10)
            val labels = List(history.length()) { history.getString(it) }
            require(labels.distinct().size == labels.size && labels.all(archiveDigest::matches))
            require(if (deleted) json.isNull("currentArchiveLabel") else json.getString("currentArchiveLabel") == labels.first())
            val at = if (json.has("trashAt")) {
                require(json.get("trashAt").let { it is Long || it is Int })
                json.getLong("trashAt").also { require(it > 0) }
            } else null
            val keep = if (at != null) json.get("keepMedia") as? Boolean ?: return null else false
            require(!keep || deleted)
            return Entry(id, labels, deleted, generation, at, keep)
        } catch (_: JSONException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
    }

    private companion object {
        const val MAGIC = "W2T-INDEX-V1"
        const val MAX_BYTES = 100L * 1024
    }
}
