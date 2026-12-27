package w2t.local

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import w2t.archive.receipt
import w2t.chat.ChatMessage
import w2t.chat.Transcript
import w2t.chat.chooseTitle
import w2t.chat.identityEvidence
import w2t.chat.legacyNameClaimable
import w2t.chat.resolveSelfName
import w2t.chat.StoredName
import w2t.ingest.ChatImport
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.*

internal data class Snapshot(
    val dir: File, val title: String, val zone: String, val dayFirst: Boolean,
    val transcript: File, val media: List<File>, val hash: String, val created: Long,
    val messages: List<ChatMessage>, val previous: Int = 0,
    val paths: List<String>, val skipped: List<String>, val uncertain: Boolean = false,
    val digests: List<String> = emptyList(),
    val conversationId: String = dir.name,
    val aliases: List<String> = listOf(title),
    val hashes: List<String> = emptyList(),
    /** Digest of the export transcript this staged import selected. Empty for stored records. */
    val transcriptDigest: String = "",
    /** Export transcript digests already accepted for this conversation. */
    val exports: List<String> = emptyList(),
    /** Final archival plaintext digests, parallel to [media]. Empty means "same as source". */
    val archival: List<String> = emptyList(),
    /** Selected archival timestamp per attachment, parallel to [media]. */
    val archivalTimes: List<Long> = emptyList(),
    /** Provenance label per attachment: capture, message or unknown. */
    val archivalOrigins: List<String> = emptyList(),
    /** Original record.media slot per attachment. Empty means one-to-one. */
    val positions: List<Int> = emptyList(),
    /** Preparation result per message-to-media occurrence, keyed by a stable message identity. */
    val archivalOccurrences: List<ArchivalOccurrence> = emptyList(),
    /** Staging only. Never exported into the portable transcript archive. */
    val importBinding: String? = null,
    val importGoogle: String? = null
) {
    val links = Transcript.match(messages, paths, skipped)
    /** Every message that explicitly references each attachment, in transcript order. */
    val occurrences: Map<Int, List<Int>> = buildMap<Int, MutableList<Int>> {
        for ((message, attachment) in links.linked) getOrPut(attachment) { mutableListOf() }.add(message)
    }
    /** First message that references each attachment, the canonical date and media decision. */
    val messageByAttachment: Map<Int, Int> = occurrences.mapValues { it.value.first() }
    val saved get() = dir.parentFile?.name == "library"
    fun metadata() = JSONObject().apply {
        val last = messages.lastOrNull()
        put("last", last?.epochMillis ?: created)
        put("snippetAttachment", last?.attachment != null)
        put("snippet", last?.let { (it.attachment ?: it.text).take(120) }.orEmpty())
        put("uncertain", uncertain); put("title", title); put("zone", zone); put("dayFirst", dayFirst)
        put("transcript", transcript.relativeTo(dir).path)
        put("hash", hash); put("created", created); put("previous", previous)
        put("paths", org.json.JSONArray(paths)); put("skipped", org.json.JSONArray(skipped))
        put("digests",org.json.JSONArray(digests))
        put("conversationId", conversationId)
        put("aliases", org.json.JSONArray(aliases))
        put("participants", org.json.JSONArray(participantsOf(messages)))
        put("hashes", org.json.JSONArray(hashes.ifEmpty { listOf(hash) }.distinct()))
        put("exports", org.json.JSONArray(exports.distinct()))
        put("archival", org.json.JSONArray(archival))
        put("archivalTimes", org.json.JSONArray(archivalTimes))
        put("archivalOrigins", org.json.JSONArray(archivalOrigins))
        put("archiveOccurrences", occurrencesJson(archivalOccurrences))
        val dates = LongArray(media.size)
        for ((row,attachment) in links.linked) {
            if (dates[attachment] == 0L) dates[attachment] = messages[row].epochMillis ?: 0L
        }
        put("mediaTimes",org.json.JSONArray(dates.toList()))
        put("fileLinks", fileLinks())
        put("sourceBytes", org.json.JSONArray(media.map { if (it.isFile) it.length() else -1L }))
        put("media", org.json.JSONArray(media.map { it.relativeTo(dir).path }))
    }

    fun sourceDigest(index: Int): String = digests.getOrNull(index).orEmpty()

    /**
     * The remote object identity. Legacy records have no separate archival digest, so the source
     * digest remains the object id until preparation records a corrected copy.
     */
    fun archivalDigest(index: Int): String =
        archival.getOrNull(index)?.takeIf { it.length == 64 && compatibleSlot(index) } ?: sourceDigest(index)

    /** Copy bytes may be the untouched import or a prepared archival artifact. */
    fun acceptableDigests(index: Int): List<String> =
        listOfNotNull(sourceDigest(index).takeIf { it.length == 64 },
            archivalDigest(index).takeIf { it.length == 64 }).distinct()
}

internal data class Record(val dir: File, val meta: JSONObject) {
    val title get() = meta.getString("title")
    val created get() = meta.getLong("created")
    /** Stable opaque identity. Legacy records without one are addressed by their directory. */
    val conversationId get() = meta.optString("conversationId").takeIf { it.isNotBlank() } ?: dir.name
    fun aliases(): List<String> = meta.optJSONArray("aliases")?.let { array ->
        List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }?.takeIf { it.isNotEmpty() } ?: listOf(title)
    fun participants(): List<String> = meta.optJSONArray("participants")?.let { array ->
        List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    } ?: emptyList()
    fun exportHashes(): List<String> {
        val stored = meta.optJSONArray("hashes")?.let { array ->
            List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
        }.orEmpty()
        return (stored + listOfNotNull(meta.optString("hash").takeIf { it.isNotBlank() })).distinct()
    }

    /** Digests of export transcripts already committed for this conversation. */
    fun exports(): List<String> = meta.optJSONArray("exports")?.let { array ->
        List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }.orEmpty()

    fun digests(): List<String> = meta.optJSONArray("digests")?.let { array ->
        List(array.length()) { array.optString(it) }
    }.orEmpty()

    fun archival(): List<String> = meta.optJSONArray("archival")?.let { array ->
        List(array.length()) { array.optString(it) }
    }.orEmpty()

    fun zone() = meta.optString("zone")

    /**
     * Whether this record was built from the same export transcript. A multi-transcript archive
     * reuses one archive hash, so the archive hash alone must never resolve an identity.
     */
    fun acceptsTranscript(s: Snapshot): Boolean {
        if (zone() != s.zone || meta.optBoolean("dayFirst") != s.dayFirst) return false
        if (s.transcriptDigest.isBlank()) return false
        val stored = exports()
        if (stored.isNotEmpty()) return s.transcriptDigest in stored
        val name = meta.optString("transcript").takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            val file = File(dir, name).canonicalFile
            file.path.startsWith(dir.canonicalPath + File.separator) && file.isFile &&
                w2t.cloud.fullHash(file) == s.transcriptDigest
        }.getOrDefault(false)
    }
}

/** One existing conversation considered during identity resolution. */
internal data class IdentityCandidate(
    val record: Record,
    val alignment: w2t.chat.MergeResult?,
    val participants: List<String>,
    val firstEpoch: Long?, val lastEpoch: Long?,
    val firstText: String, val lastText: String,
    val messageCount: Int, val mediaCount: Int,
    val reviewedText: Boolean = false,
    val differentClock: Boolean = false,
    val mediaConflict: Boolean = false
)

/** A staged merge no longer matches the committed conversation; the caller must replan. */
internal class StaleMergeException(message: String) : IllegalStateException(message)

/**
 * Archival preparation outcome persisted with the conversation record. [failure] is a stable
 * reason code, never raw exception text. [epochMillis] is 0 when no timestamp was selected.
 * [slot] is the physical media slot; [canonical] marks the attachment-level occurrence whose
 * object is also published in the compatibility arrays.
 */
internal data class ArchivalRecord(
    val sha256: String,
    val epochMillis: Long,
    val origin: String,
    val sourceDigest: String = "",
    val precision: String = "",
    val zone: String = "",
    val embeddedMillis: Long? = null,
    val outcome: String = "",
    val verified: Boolean = true,
    val failure: String? = null,
    val messageKey: String = "",
    val policy: Int = 0,
    val offsetPresent: Boolean = false,
    val slot: Int = -1,
    val canonical: Boolean = false,
    val durationMs: Long = 0L, val width: Int = 0, val height: Int = 0, val bytes: Long = -1L
)

/** One persisted occurrence: which message referenced which physical media, and its decision. */
internal data class ArchivalOccurrence(
    val key: String,
    val attachment: Int,
    val source: String,
    val archival: String,
    val epochMillis: Long,
    val origin: String,
    val precision: String,
    val zone: String,
    val embedded: Long?,
    val outcome: String,
    val verified: Boolean,
    val failure: String?,
    val policy: Int,
    val offsetPresent: Boolean = false,
    val durationMs: Long = 0L, val width: Int = 0, val height: Int = 0, val bytes: Long = -1L
)

private fun occurrencesJson(records: List<ArchivalOccurrence>): org.json.JSONArray {
    val array = org.json.JSONArray()
    for (record in records) {
        array.put(JSONObject()
            .put("key", record.key).put("attachment", record.attachment)
            .put("source", record.source).put("archival", record.archival)
            .put("epoch", record.epochMillis).put("origin", record.origin)
            .put("precision", record.precision).put("zone", record.zone)
            .put("embedded", record.embedded ?: 0L).put("outcome", record.outcome)
            .put("verified", record.verified).put("failure", record.failure.orEmpty())
            .put("policy", record.policy).put("offset", record.offsetPresent)
            .put("durationMs", record.durationMs).put("width", record.width)
            .put("height", record.height).put("bytes", record.bytes))
    }
    return array
}

internal fun parseOccurrences(meta: JSONObject): List<ArchivalOccurrence> =
    meta.optJSONArray("archiveOccurrences")?.let { array ->
        (0 until array.length()).mapNotNull { i ->
            runCatching {
                val row = array.getJSONObject(i)
                ArchivalOccurrence(
                    row.getString("key"), row.getInt("attachment"),
                    row.optString("source"), row.optString("archival"),
                    row.optLong("epoch"), row.optString("origin"), row.optString("precision"),
                    row.optString("zone"), row.optLong("embedded").takeIf { it > 0 },
                    row.optString("outcome"), row.optBoolean("verified"),
                    row.optString("failure").takeIf { it.isNotBlank() }, row.optInt("policy"),
                    row.optBoolean("offset"), row.optLong("durationMs"), row.optInt("width"),
                    row.optInt("height"), row.optLong("bytes", -1L)
                )
            }.getOrNull()
        }
    }.orEmpty()

internal fun participantsOf(messages: List<ChatMessage>): List<String> =
    messages.mapNotNullTo(linkedSetOf<String>()) { message ->
        message.sender?.trim()?.takeIf { it.isNotEmpty() }
    }.toList()

/** Identity resolution outcome for one staged import. Review never mutates the library. */
internal sealed interface ImportPlan {
    data object Trashed : ImportPlan
    data class Identical(val record: Record) : ImportPlan
    data class Merge(val record: Record, val alignment: w2t.chat.MergeResult) : ImportPlan
    data class Review(val candidates: List<IdentityCandidate>) : ImportPlan
    data object New : ImportPlan
}

private val stagingId = Regex("[a-f0-9-]{36}")
private const val REVIEW = ".review.json"

internal class Library(
    private val storage: ArchiveStorage,
    private val context: Context? = null,
    private val now: () -> Long = System::currentTimeMillis
) {
    constructor(app: Context, now: () -> Long = System::currentTimeMillis) : this(ArchiveStorage(app), app, now)

    private val root = File(storage.noBackupFilesDir, "library").canonicalFile.apply { mkdirs() }
    private val staging = File(storage.noBackupFilesDir, "staging").canonicalFile.apply { mkdirs() }
    private val abandoned = staging.listFiles().orEmpty()

    /**
     * Remove abandoned staging directories. A staged import that is waiting for the user's
     * identity decision is protected until that decision is made or cancelled.
     */
    fun cleanInterruptedImports(protected: Collection<File> = emptyList()) {
        val active = Exports.active.value
        val keep = protected.map { it.canonicalFile }
        abandoned.filter { it.isDirectory && (it.name.matches(stagingId) || it.name.startsWith("cloud-restore-")) }.forEach { folder ->
            if (folder.canonicalFile in keep) return@forEach
            if (File(folder, REVIEW).isFile) return@forEach
            if (active?.items?.any { it.file.startsWith(folder) } == true) return@forEach
            folder.deleteRecursively()
        }
    }

    fun waiting(record: Record) = record.meta.optBoolean("waitForCloud") &&
        !mediaState.getBoolean("published/${record.conversationId}",false)

    fun records(): List<Record> = allRecords().filter(::isVisible)

    fun owner(record: Record): String? = record.meta.optString("backupScope").takeIf { it.isNotBlank() }
        ?: mediaState.getString("owner/${record.conversationId}", null)
        ?: mediaState.getString("verified/${record.conversationId}", null)

    fun textOwner(id: String) = mediaState.getString("google-owner/$id", null)
    private fun currentGoogle() = mediaState.getString(w2t.firebase.GOOGLE_OWNER, null)

    private fun inActiveScope(record: Record): Boolean {
        val google = textOwner(record.conversationId)
        // Text ownership remains independent of whichever Telegram account is active.
        if (google != null) return google == currentGoogle()
        val active = importBinding().ifBlank { null }
        owner(record)?.let { return it == active }
        // An unbound import remains readable offline. Do not expose it to a newly
        // connected account until activation or an explicit transfer of ownership.
        val proposed = record.meta.optString("proposedScope")
        return if (active == null) proposed.isBlank() || mediaState.getString("signed-out-scope", null) == proposed
        else !mediaState.getBoolean("configured", false) && proposed.isBlank()
    }

    fun unassignedImports(scope: String): List<Record> {
        if (scope.isBlank() || importBinding() != scope) return emptyList()
        val unclaimed = allRecords().filter { owner(it) == null && textOwner(it.conversationId) == null && !locallyTrashed(it) }
        return if (importBinding() == scope) unclaimed else emptyList()
    }

    /** Called only after explicit consent for this specific local import and account. */
    fun adoptImport(id: String, scope: String): Boolean = synchronized(recordLock) {
        val record = readRecord(id) ?: return@synchronized false
        if (scope.isBlank() || importBinding() != scope || owner(record) != null || textOwner(id) != null ||
            locallyTrashed(record) || archiveBlocked(mediaState, scope, id)) return@synchronized false
        val key = "pending/$scope/$id"
        val pair = mediaState.getString("google-pair/$scope", null)
        if (pair != null && currentGoogle() != pair) return@synchronized false
        mediaState.edit().putString("owner/$id", scope).putString("google-owner/$id", pair).remove("before-setup/$id")
            .putBoolean(key, true).putString("attempt-version/$key", UUID.randomUUID().toString()).commit()
    }

    private fun claimable(record: Record, scope: String, firstBinding: Boolean): Boolean {
        val proposed = record.meta.optString("proposedScope")
        val google = textOwner(record.conversationId)
        if (google != null) return google == currentGoogle() &&
            mediaState.getString("google-pair/$scope", null) == google && owner(record) == null
        if (mediaState.contains("google-pair/$scope")) return false
        return owner(record) == null && (if (proposed.isBlank()) firstBinding else proposed == scope)
    }

    private fun remotelyDeleted(record: Record): Boolean =
        owner(record)?.let { scope ->
            mediaState.getBoolean("tombstone/$scope/${record.conversationId}", false) &&
                !mediaState.getBoolean("recovered-local/$scope/${record.conversationId}", false)
        } == true

    private fun recoverableEdit(record: Record): Boolean =
        owner(record)?.let { mediaState.contains("local-edit/$it/${record.conversationId}") } == true

    private fun locallyTrashed(record: Record): Boolean = mediaState.contains("trash/${record.conversationId}")

    fun isVisible(record: Record): Boolean = inActiveScope(record) && !remotelyDeleted(record) && !locallyTrashed(record)

    fun isInVisibleTrash(record: Record): Boolean =
        inActiveScope(record) && (!remotelyDeleted(record) || recoverableEdit(record)) && locallyTrashed(record)

    fun showInTrash(record: Record) = isInVisibleTrash(record) &&
        (!storage.preferences("chat.import").getBoolean("hideExpired", true) || canRestore(record))

    fun trashedRecords(): List<Record> = allRecords().filter(::isInVisibleTrash)

    fun isRetained(id: String) = mediaState.getBoolean("retained/$id", false)
    fun retainedRecords() = trashedRecords().filter { isRetained(it.conversationId) }
    fun trashExpiresAt(id: String): Long? = if (mediaState.contains("trash/$id"))
        trashDeadline(mediaState.getLong("trash/$id", 0)) else null

    private fun queueTrash(changes: android.content.SharedPreferences.Editor, scope: String, id: String,
                           action: TrashChange) {
        val entry = "pending/$scope/$id"
        changes.putString("trash-op/$scope/$id", action.encode()).putBoolean(entry, true)
            .putString("attempt-version/$entry", UUID.randomUUID().toString())
            .remove("retry-at/$entry").remove("retry-count/$entry").remove("limited/$entry")
    }

    fun trashConversation(id: String, keepMedia: Boolean = false): Boolean = synchronized(recordLock) {
        val record = readRecord(id)?.takeIf(::isVisible) ?: return@synchronized false
        val scope = owner(record)
        val prior = mediaState.getLong("trash-clock/$scope/$id", 0)
        if (prior >= Long.MAX_VALUE - TRASH_WINDOW) return@synchronized false
        val at = maxOf(1L, now(), prior + 1)
        val changes = mediaState.edit().putLong("trash/$id", at).putBoolean("retained/$id", keepMedia)
            .putLong("trash-clock/$scope/$id", at)
        val label = remoteLabel(id)
        if (textOwner(id) != null && label != null)
            changes.putString("google-trash/$id", TrashChange(label, at, true, keepMedia).encode())
        if (scope != null && !recoverableEdit(record)) {
            if (label != null && isArchiveVerified(record, scope)) {
                queueTrash(changes, scope, id, TrashChange(label, at, true, keepMedia))
            } else {
                // A local-only revision has no verified remote parent to delete.
                changes.remove("pending/$scope/$id").remove("attempt-version/pending/$scope/$id")
            }
        }
        changes.commit()
    }

    fun restoreTrash(id: String): Boolean = synchronized(recordLock) {
        val record = readRecord(id)?.takeIf(::isInVisibleTrash) ?: return@synchronized false
        val at = mediaState.getLong("trash/$id", 0)
        if (!recoverableEdit(record) && now() >= trashDeadline(at)) return@synchronized false
        val changes = mediaState.edit().remove("trash/$id").remove("retained/$id")
        val scope = owner(record)
        val label = remoteLabel(id)
        if (textOwner(id) != null && label != null)
            changes.putString("google-trash/$id", TrashChange(label, at, false, false).encode())
        if (recoverableEdit(record)) changes.putBoolean("recovered-local/$scope/$id", true)
        else if (scope != null) {
            if (label != null && isArchiveVerified(record, scope)) {
                queueTrash(changes, scope, id, TrashChange(label, at, false, false))
            } else if (!isArchiveVerified(record, scope)) {
                changes.putBoolean("pending/$scope/$id", true)
                    .putString("attempt-version/pending/$scope/$id", UUID.randomUUID().toString())
            }
        }
        changes.commit()
    }

    fun pendingTrash(scope: String, id: String): TrashChange? =
        mediaState.getString("trash-op/$scope/$id", null)?.let { TrashChange.decode(it) }

    fun finishTrash(scope: String, id: String, change: TrashChange): Boolean = synchronized(recordLock) {
        val record = readRecord(id) ?: return@synchronized false
        if (!inActiveScope(record) || owner(record) != scope || pendingTrash(scope, id) != change ||
            change.label != remoteLabel(id)) return@synchronized false
        val entry = "pending/$scope/$id"
        val changes = mediaState.edit().remove("trash-op/$scope/$id").remove("google-trash/$id").remove("retry-at/$entry")
            .remove("retry-count/$entry").remove("attempt-version/$entry")
        if (isArchiveVerified(record, scope)) changes.remove(entry).remove("secure/$entry")
        changes.commit()
    }

    fun reconcileTrash(scope: String, entry: w2t.archive.ConversationIndex.Entry,
                       isCurrent: () -> Boolean): Boolean = synchronized(recordLock) {
        val at = entry.trashAt ?: return@synchronized true
        val id = entry.conversationId
        val record = readRecord(id) ?: return@synchronized false
        if (!isCurrent() || owner(record) != scope || remoteLabel(id) != entry.history.first()) return@synchronized false
        val op = pendingTrash(scope, id)
        if (op != null) return@synchronized op.label == entry.history.first() && (!entry.deleted || at == op.at)
        val clock = "trash-clock/$scope/$id"
        // Undo and deletion share the deletion timestamp. A previously observed undo
        // wins over a delayed copy of that deletion, including after a restart.
        val seen = mediaState.getLong(clock, 0)
        if (seen > at || (seen == at && entry.deleted && !locallyTrashed(record))) return@synchronized false
        val edits = mediaState.edit().putLong(clock, at)
        if (entry.deleted) {
            if (!isArchiveVerified(record, scope) || mediaState.contains("pending/$scope/$id")) {
                applyRemoteDeletion(id, scope, isCurrent)
                return@synchronized false
            }
            edits.putLong("trash/$id", at).putBoolean("retained/$id", entry.keepMedia)
        } else if (locallyTrashed(record)) {
            if (mediaState.getLong("trash/$id", 0) != at || recoverableEdit(record)) return@synchronized false
            edits.remove("trash/$id").remove("retained/$id")
        }
        isCurrent() && edits.commit()
    }

    fun allRecords(): List<Record> {
        migrateOnce()
        return root.listFiles().orEmpty().mapNotNull { dir ->
            runCatching { Record(dir, JSONObject(File(dir,"record.json").readText())) }.getOrNull()
        }.sortedByDescending { it.created }
    }

    private val identityState = storage.preferences("w2t.identity")
    private val selfStore = storage.preferences("w2t.self")

    /**
     * One-time, idempotent upgrade of legacy snapshot directories: assign a durable
     * conversation identity (the existing directory name, so every cloud reference keyed by
     * directory stays valid), aliases, participants and accepted export hashes. Existing
     * directories, transcripts, media and preferences are preserved; nothing is merged here.
     * Interrupted merge leftovers that no record references are removed.
     */
    fun migrateOnce() {
        runCatching {
            for (dir in root.listFiles().orEmpty()) {
                if (!dir.isDirectory) continue
                val pending = synchronized(migratedDirs) { dir.path !in migratedDirs }
                if (!pending) continue
                // A failed upgrade is retried on the next call instead of being skipped forever.
                // Migration rewrites record.json, so it shares the record lock with archival writes.
                if (runCatching { synchronized(recordLock) { migrateRecord(dir) } }.isSuccess) {
                    synchronized(migratedDirs) { migratedDirs += dir.path }
                }
            }
        }
    }

    private fun migrateRecord(dir: File) {
        val file = File(dir, "record.json")
        if (!file.isFile) return
        val meta = JSONObject(file.readText())
        var changed = false
        val conversationId = meta.optString("conversationId").takeIf { it.isNotBlank() } ?: dir.name.also {
            meta.put("conversationId", it); changed = true
        }
        if (meta.optJSONArray("aliases") == null) {
            meta.put("aliases", org.json.JSONArray(listOf(meta.optString("title")))); changed = true
        }
        if (meta.optJSONArray("hashes") == null) {
            meta.put("hashes", org.json.JSONArray(listOf(meta.optString("hash")).filter { it.isNotBlank() })); changed = true
        }
        if (meta.optJSONArray("participants") == null) {
            val names = runCatching {
                val transcript = File(dir, meta.getString("transcript")).canonicalFile
                require(transcript.path.startsWith(dir.canonicalPath + File.separator))
                participantsOf(parse(transcript, meta.getString("zone"), meta.getBoolean("dayFirst"), dir))
            }.getOrDefault(emptyList())
            meta.put("participants", org.json.JSONArray(names)); changed = true
        }
        if (changed) {
            val temp = File(dir, ".record-${UUID.randomUUID()}.tmp")
            temp.outputStream().use { it.write(meta.toString().toByteArray()); it.fd.sync() }
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                check(temp.renameTo(file))
            }
        }
        if (conversationId != dir.name) remapStateKeys(dir.name, conversationId)
        val known = Record(dir, meta)
        if (owner(known) == null) {
            val owners = mediaState.all.keys.mapNotNull { key ->
                if (key.startsWith("pending/") && key.endsWith("/$conversationId"))
                    key.removePrefix("pending/").substringBefore('/') else null
            }.filter(String::isNotBlank).distinct()
            if (owners.isNotEmpty()) {
                // Conflicting legacy ownership must never be adopted by whichever account signs in first.
                check(mediaState.edit().putString("owner/$conversationId", owners.singleOrNull() ?: "!conflict").commit())
            }
        }
        if (mediaState.contains("archive-ready/$conversationId")) {
            val revision = publicationRevision(Record(dir, meta))
            if (mediaState.getString("revision/$conversationId", null) != revision) {
                check(mediaState.edit().putString("revision/$conversationId", revision).commit())
            }
        }
        // Anything not referenced by record.json is debris from an interrupted merge.
        val expected = mutableSetOf("record.json")
        meta.optString("transcript").takeIf { it.isNotBlank() }?.let { expected += it }
        meta.optJSONArray("media")?.let { array -> for (i in 0 until array.length()) expected += array.optString(i) }
        val pages = File(dir, ".w2t-pages")
        dir.walkTopDown().onEnter { it.name != ".w2t-pages" && it.name != ".offline" }.onFail { _, _ -> }
            .filter { it.isFile && it.parentFile != pages }
            .forEach { candidate ->
                if (candidate.relativeTo(dir).path !in expected) candidate.delete()
            }
        dir.walkTopDown().onEnter { it.name != ".w2t-pages" && it.name != ".offline" }.onFail { _, _ -> }
            .filter { it.isDirectory && it != dir }
            .sortedByDescending { it.path.length }
            .forEach { candidate -> if (candidate.listFiles().isNullOrEmpty()) candidate.delete() }
    }

    private fun remapStateKeys(from: String, to: String) {
        val edits = mediaState.edit().putString("record-dir/$to", from)
        for (key in mediaState.all.keys.toList()) {
            val renamed = when {
                key.substringBefore('/') in setOf("trash", "retained", "pinned", "pinning", "revision") &&
                    key.substringAfter('/') == from -> key.substringBefore('/') + "/" + to
                key == "verified/$from" -> "verified/$to"
                key == "archive-ready/$from" -> "archive-ready/$to"
                key == "owner/$from" -> "owner/$to"
                key == "archive-label/$from" -> "archive-label/$to"
                key == "published/$from" -> "published/$to"
                key == "before-setup/$from" -> "before-setup/$to"
                key.startsWith("local-removed/$from/") -> "local-removed/$to/" + key.substringAfterLast('/')
                key.endsWith("/$from") && (key.startsWith("pending/") || "/pending/" in key ||
                    key.substringBefore('/') in setOf("tombstone", "local-edit", "recovered-local",
                        "trash-clock", "trash-op")) -> key.dropLast(from.length) + to
                else -> null
            } ?: continue
            if (!mediaState.all.containsKey(renamed)) {
                when (val value = mediaState.all[key]) {
                    is Boolean -> edits.putBoolean(renamed, value)
                    is String -> edits.putString(renamed, value)
                    is Long -> edits.putLong(renamed, value)
                    is Int -> edits.putInt(renamed, value)
                    else -> continue
                }
            }
            edits.remove(key)
        }
        check(edits.commit())
    }

    private fun parse(file: File, zone: String, dayFirst: Boolean, dir: File) =
        pageMessages(file, zone, dayFirst, File(dir,".w2t-pages"))

    suspend fun stage(uris: List<Uri>, title: String, zone: String, dayFirst: Boolean,
                      index: Int?, expected: String?, progress: (Long) -> Unit): Snapshot {
        val app = requireNotNull(context)
        return stage(title, zone, dayFirst, app.getString(com.drdisagree.teledrive.R.string.chat_untitled)) { dir ->
            ChatImport.read(app, uris, dir, index, expected, progress)
        }
    }

    suspend fun stage(title: String, zone: String, dayFirst: Boolean, fallbackTitle: String,
                      read: suspend (File) -> w2t.ingest.ImportResult): Snapshot {
        val binding = importBinding()
        val google = currentGoogle().orEmpty()
        val dir = File(staging, UUID.randomUUID().toString()).canonicalFile
        try {
            val raw = read(dir)
            val inferred = title.ifBlank {
                chatTitle(raw.sourceName, raw.paths.getValue(raw.transcript), fallbackTitle)
            }
            val order = if (title.isBlank()) raw.transcript.bufferedReader().use {
                detectDayFirst(it.lineSequence(), dayFirst)
            } else dayFirst
            val messages = runInterruptible { parse(raw.transcript, zone, order, dir) }
            currentCoroutineContext().ensureActive()
            return Snapshot(dir, inferred, zone, order, raw.transcript, raw.media, raw.hash,
                System.currentTimeMillis(), messages, paths = raw.media.map { raw.paths.getValue(it) }, skipped = raw.skipped.map { it.path },
                digests = raw.media.map { raw.digests.getValue(it) },
                transcriptDigest = w2t.cloud.fullHash(raw.transcript), importBinding = binding,
                importGoogle = google).also(::checkImport)
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    private val mediaState = storage.preferences("media-sync")
    private fun importBinding() = mediaState.getString("binding", null)
        ?.takeIf { mediaState.getString("google-pair/$it", currentGoogle()) == currentGoogle() }.orEmpty()
    private fun checkImport(s: Snapshot) {
        if (s.importBinding != null && s.importBinding != importBinding() ||
            s.importGoogle != null && s.importGoogle != currentGoogle().orEmpty())
            throw StaleMergeException("Import account changed")
    }

    private fun cacheRoot(dir: File) = File(storage.cacheDir,"chat-media/${dir.name}").canonicalFile

    /**
     * Deletes only disposable cache copies. Cache entries are verified copies or restored
     * downloads, never the only copy of pending or unverified media. Verification markers
     * describe the cloud copy and therefore survive a device-cache clear; they are dropped
     * only together with a removed conversation directory.
     */
    fun clearCache(dir: File) = synchronized(recordLock) {
        if (dir.isDirectory && allRecords().singleOrNull { it.dir == dir }?.let(::disposable) != true)
            return@synchronized
        val cache = cacheRoot(dir)
        if (cache.isDirectory) cache.deleteRecursively()
        if (!dir.isDirectory) {
            mediaState.edit().remove("verified/${dir.name}").remove("archive-ready/${dir.name}")
                .remove("published/${dir.name}").apply()
        }
    }

    companion object {
        fun archiveBlocked(prefs: android.content.SharedPreferences, scope: String, id: String): Boolean {
            val unavailable = prefs.getStringSet("unavailable/$scope", null).orEmpty()
            return "*" in unavailable || id in unavailable || prefs.contains("tombstone/$scope/$id")
        }

        /** Read-only fast path for Compose. Every writer invalidates the receipt before replacing the record. */
        /** Text readiness is scoped separately from permission to evict Telegram media. */
        fun googleReceipt(prefs: android.content.SharedPreferences, id: String): String? {
            val user = prefs.getString(w2t.firebase.GOOGLE_OWNER, null) ?: return null
            if (prefs.getString("google-owner/$id", null) != user || prefs.contains("trash/$id")) return null
            return prefs.getString("google-receipt/$id", null)
        }

        fun hasCurrentReceipt(prefs: android.content.SharedPreferences, scope: String, id: String): Boolean {
            val revision = prefs.getString("revision/$id", null) ?: return false
            return prefs.getString("binding", null) == scope && !archiveBlocked(prefs, scope, id) &&
                !prefs.contains("pending/$scope/$id") && !prefs.contains("trash/$id") &&
                prefs.getString("verified/$id", null) == scope &&
                prefs.getString("archive-ready/$id", null) == "$scope/$revision"
        }

        private val receiptPattern = Regex("(raw|media)/[1-9][0-9]*/[0-9]+/[a-f0-9]{64}")
        private val migratedDirs = mutableSetOf<String>()
        /** Serializes record writes so a stale archival update cannot clobber a newer merge. */
        private val recordLock = Any()
        internal fun withQueueLock(action: () -> Unit) = synchronized(recordLock, action)
        // Fence off-lock reference scans against concurrent imports, restores and merges.
        private val libraryEpoch = java.util.concurrent.atomic.AtomicLong()
    }

    /** No concurrent import or queued operation may be silently retargeted. */
    fun emptyForRecovery(): Boolean = synchronized(recordLock) {
        root.listFiles()?.isEmpty() == true && staging.listFiles()?.isEmpty() == true &&
            mediaState.all.keys.none { it.startsWith("pending/") || it.startsWith("before-setup/") ||
                it.startsWith("publishing/") || it.startsWith("trash-op/") }
    }

    fun selectRecovery(account: Long, old: String?, selected: String, current: () -> Boolean) =
        synchronized(mediaState) {
            synchronized(recordLock) {
                check(emptyForRecovery() && current() && selected != old)
                check(mediaState.getString("binding", null) == old &&
                    mediaState.getString("account-binding/$account", null) == old && current())
                // This commit is the switch. The device key and recoverable old destination
                // remain private. A restart opens the verified new pointer, never the old key.
                check(mediaState.edit().remove("binding").putString("account-binding/$account", selected)
                    .putString("recovery-slot/$account", selected).putLong("activating", account)
                    .putBoolean("configured", true).commit())
            }
        }

    fun acceptsTarget(chat: Snapshot, target: File): Boolean =
        target in chat.media && acceptsExport(chat, target)

    fun acceptsExport(chat: Snapshot, target: File): Boolean {
        if (!chat.saved || chat.dir.canonicalFile.parentFile != root ||
            !chat.dir.isDirectory || (target != chat.transcript && target !in chat.media)) return false
        val record = readRecord(chat.conversationId) ?: return false
        if (record.meta.optString("hash") != chat.hash ||
            File(record.dir, record.meta.getString("transcript")).canonicalFile != chat.transcript.canonicalFile) return false
        if (!isVisible(record) && !(isInVisibleTrash(record) && isRetained(record.conversationId))) return false
        val path = target.canonicalFile.toPath()
        return path.startsWith(chat.dir.canonicalFile.toPath()) || path.startsWith(cacheRoot(chat.dir).toPath())
    }

    /** Keep an existing local copy durable when its cloud backup is being removed. */
    fun preserveLocal(record: Record, digest: String) {
        for ((i,file) in attachments(record)) {
            if (digest !in acceptable(record, i) || !file.isFile || !file.startsWith(cacheRoot(record.dir))) continue
            val target = File(record.dir,record.meta.getJSONArray("media").getString(i)).canonicalFile
            require(target.toPath().startsWith(record.dir.canonicalFile.toPath()))
            check(!target.exists() && (target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()))
            val temp = File.createTempFile("restore-",".part",target.parentFile)
            try {
                file.copyTo(temp,overwrite=true)
                check(w2t.cloud.fullHash(temp) in acceptable(record, i) && temp.renameTo(target))
                file.delete()
            } finally { temp.delete() }
        }
    }

    private fun acceptable(record: Record, index: Int): List<String> {
        val source = record.meta.optJSONArray("digests")?.optString(index).orEmpty()
        val archival = record.meta.optJSONArray("archival")?.optString(index).orEmpty()
        return listOf(source, archival).filter { it.length == 64 }.distinct()
    }

    // Lease acquisition runs on Compose's main thread. Never wait for large IO on recordLock.
    fun acquireReader(id: String) = ReadLeases.acquire(id)

    fun isPinned(id: String) = mediaState.getBoolean("pinned/$id", false)

    fun pinStatus(id: String) = PinStatus.read(mediaState.getString("pin-progress/$id", null),
        mediaState.getString("pinning/$id", null))

    fun unpinOffline(id: String): Boolean = synchronized(recordLock) {
        val record = readRecord(id) ?: return@synchronized false
        inActiveScope(record) && mediaState.edit().remove("pinned/$id").remove("pinning/$id")
            .remove("pin-keep/$id").remove("pin-progress/$id").commit()
    }

    fun mediaRecords() = allRecords().filter(::readable)

    fun canRestore(record: Record) = isInVisibleTrash(record) &&
        (recoverableEdit(record) || now() < (trashExpiresAt(record.conversationId) ?: 0L))

    fun readable(record: Record) = isVisible(record) ||
        (isInVisibleTrash(record) && isRetained(record.conversationId))

    suspend fun pinOffline(id: String, resolve: suspend (Snapshot, Int) -> File): Boolean =
        pinOccurrences(id) { snapshot, index, _ -> resolve(snapshot, index) }

    private fun pinPlan(record: Record, chat: Snapshot): List<PinFile> {
        val paths = record.meta.getJSONArray("media")
        val scope = owner(record)
        val sizes = record.meta.optJSONArray("sourceBytes")
        val sizesByDigest = chat.archivalOccurrences.filter { it.verified && it.bytes >= 0L }
            .associate { it.archival to it.bytes }
        require(chat.media.size == paths.length())
        fun estimate(slot: Int, digest: String): Long {
            sizesByDigest[digest]?.let { return it }
            val remote = mediaState.getLong("bytes/$scope/$digest", -1L)
            if (remote >= 0L) return remote
            if (record.meta.getJSONArray("digests").optString(slot) != digest) return -1L
            return sizes?.optLong(slot, -1L) ?: -1L
        }
        val plan = mutableListOf<PinFile>()
        val occurrences = chat.archivalOccurrences.groupBy { it.attachment }
        for ((i, media) in chat.media.withIndex()) {
            val slot = chat.positions[i]
            val target = File(record.dir, paths.getString(slot)).canonicalFile
            require(target.toPath().startsWith(record.dir.canonicalFile.toPath()))
            plan += PinFile(i, null, target, media.takeIf { it.isFile },
                chat.acceptableDigests(i), estimate(slot, chat.archivalDigest(i)))
            // A cold restored copy can be the March artifact. Keep August separately so
            // offline sharing never needs to reinterpret March's embedded correction.
            for (occurrence in occurrences[slot].orEmpty().distinctBy { it.archival }) {
                val digest = occurrence.archival
                if (!occurrence.verified || digest in chat.acceptableDigests(i)) continue
                val row = chat.occurrences[i].orEmpty().firstOrNull {
                    messageKey(chat.messages[it]) == occurrence.key
                } ?: error("Stale occurrence")
                val durable = chat.pinnedOccurrence(digest)
                val existing = w2t.archive.occurrenceStageFile(storage.cacheDir, chat, digest, chat.exportName(i))
                    .takeIf { it.isFile }
                plan += PinFile(i, row, durable, existing, listOf(digest), estimate(slot, digest))
            }
        }
        return plan.distinctBy { it.target }
    }

    /** Commit an intent first. Partial copies are durable and hash-checked on resume. */
    suspend fun pinOccurrences(id: String, resolve: suspend (Snapshot, Int, Int?) -> File): Boolean =
        withContext(Dispatchers.IO) {
            val token = UUID.randomUUID().toString()
            val record = synchronized(recordLock) {
                val current = readRecord(id)?.takeIf(::readable) ?: return@withContext false
                if (pinStatus(id).active) return@withContext false
                activePins.add(token)
                if (!mediaState.edit().putString("pinning/$id", token).remove("pin-progress/$id").commit()) {
                    activePins.remove(token)
                    return@withContext false
                }
                current
            }
            fun active() = mediaState.getString("pinning/$id", null) == token && readable(record)
            try {
                val revision = publicationRevision(record)
                val snapshot = open(record)
                val plan = pinPlan(record, snapshot)
                val needed = pinSpace(plan)
                fun progress(done: Int) = synchronized(recordLock) {
                    if (active()) mediaState.edit().putString("pin-progress/$id",
                        PinStatus(done, plan.size, needed).encode()).apply()
                }
                progress(0)
                if (!canStore(record.dir.usableSpace, needed)) return@withContext false
                for ((index, part) in plan.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val slot = snapshot.positions[part.attachment]
                    if (!active() || mediaState.getBoolean("local-removed/$id/$slot", false)) return@withContext false
                    val source = if (part.target.isFile) part.target else part.existing
                        ?: resolve(snapshot, part.attachment, part.message)
                    currentCoroutineContext().ensureActive()
                    // No global lock during transfer, fsync or SHA-256. Never replace a winner.
                    if (!active() || !copyDurably(source, part.target, part.accepted)) return@withContext false
                    progress(index + 1)
                }
                currentCoroutineContext().ensureActive()
                synchronized(recordLock) {
                    active() && readRecord(id)?.takeIf(::readable)?.let(::publicationRevision) == revision &&
                        mediaState.edit().remove("pinning/$id").remove("pin-keep/$id")
                            .putBoolean("pinned/$id", true).commit()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                synchronized(recordLock) {
                    activePins.remove(token)
                    if (mediaState.getString("pinning/$id", null) == token)
                        mediaState.edit().putString("pinning/$id", "incomplete").commit()
                }
            }
        }

    private fun unleased(record: Record, scope: String): Boolean {
        val id = record.conversationId
        return isVisible(record) && hasCurrentReceipt(mediaState, scope, id) &&
            !isPinned(id) && !mediaState.getBoolean("pin-keep/$id", false) &&
            !mediaState.contains("pinning/$id") && !ReadLeases.held(id) &&
            Exports.active.value == null && !File(storage.noBackupFilesDir, "share-$scope.pending").exists() &&
            !File(storage.noBackupFilesDir, "share-local.pending").exists()
    }

    // A published legacy transcript may predate per-object readback. Opening the
    // reader is itself an eviction path because Android may clear its cache.
    private fun proven(record: Record, scope: String, digest: String): Boolean {
        val proof = mediaState.getString("readback/$scope/$digest", null) ?: return false
        if (mediaState.getBoolean("protect/$scope", false) && !proof.startsWith("media/")) return false
        val published = record.meta.optJSONObject("archiveObjects")
        return (published == null || published.optString(digest) == proof) && receiptPattern.matches(proof)
    }

    internal fun disposable(record: Record): Boolean {
        val scope = owner(record) ?: return false
        return unleased(record, scope) && isArchiveVerified(record, scope) &&
            parseOccurrences(record.meta).none { !it.verified || it.outcome == "FAILED" } &&
            runCatching { w2t.archive.requiredObjects(record.meta).all { proven(record, scope, it) } }.getOrDefault(false)
    }

    /** A corrupt or absent record could conceal a shared reference. Fail closed. */
    fun references(records: List<Record>): MediaReferences? {
        val folders = root.listFiles()?.filter { it.isDirectory } ?: return null
        if (records.size != folders.size || records.any {
                it.meta.optJSONArray("media")?.length() != it.meta.optJSONArray("digests")?.length()
            }) return null
        return MediaReferences(records)
    }

    /** Caller establishes the record's disposable state once per catalog pass. */
    fun eligibleBytes(row: MediaRow, record: Record, refs: MediaReferences): Long {
        val backup = row.backup ?: return 0
        val id = record.conversationId
        val scope = owner(record) ?: return 0
        val slot = row.position
        val digests = acceptable(record, slot)
        val digest = backup.file.sha256
        val expected = record.meta.optJSONArray("archival")?.optString(slot)?.takeIf { it.length == 64 }
            ?: record.meta.optJSONArray("digests")?.optString(slot)
        if (digest != expected || !row.local || !row.target.isFile ||
            backup.kind !in setOf("raw", "media") || backup.file.bytes < 0 ||
            mediaState.getBoolean("protect/$scope", false) && !backup.encrypted ||
            mediaState.getBoolean("removed/$scope/$digest", false) ||
            mediaState.getBoolean("local-removed/$id/$slot", false) ||
            !refs.exclusive(id, slot, digests, digest)) return 0
        val receipt = mediaState.getString("readback/$scope/$digest", null) ?: return 0
        if (runCatching { backup.receipt() }.getOrNull() != receipt) return 0
        return row.target.length()
    }

    /** Called only after independent remote readback. The potentially expensive scan
     * and content hashes are outside recordLock. A concurrent write invalidates the scan. */
    fun evictVerified(row: MediaRow): Boolean {
        val previous = row.chat ?: return false
        val id = previous.conversationId
        val generation = synchronized(recordLock) { libraryEpoch.get() }
        val records = allRecords()
        val record = records.singleOrNull { it.conversationId == id } ?: return false
        val refs = references(records) ?: return false
        val slot = row.position
        val target = row.target.canonicalFile
        if (!disposable(record) || eligibleBytes(row, record, refs) == 0L ||
            publicationRevision(previous) != publicationRevision(record) ||
            attachments(record).singleOrNull { it.first == slot }?.second != target) return false
        val digests = acceptable(record, slot)
        val cache = cacheRoot(record.dir)
        val duplicate = if (target.startsWith(cache)) null else
            File(cache, target.relativeTo(record.dir).path).canonicalFile.takeIf { it.exists() }
        val files = listOfNotNull(duplicate, target)
        if (duplicate != null && !duplicate.startsWith(cache)) return false
        val stamps = files.map { it.length() to it.lastModified() }
        if (files.any { !it.isFile || w2t.cloud.fullHash(it) !in digests }) return false
        return synchronized(recordLock) {
            if (generation != libraryEpoch.get() || !disposable(record) ||
                eligibleBytes(row, record, refs) == 0L || files.map { it.length() to it.lastModified() } != stamps)
                return@synchronized false
            files.all { ReadLeases.deleteIfIdle(id, it) }
        }
    }

    fun openForReading(record: Record): Snapshot {
        val current = readRecord(record.conversationId)?.takeIf(::readable)
            ?: throw StaleMergeException("Conversation is no longer available")
        if (current.dir != record.dir || current.meta.optString("hash") != record.meta.optString("hash"))
            throw StaleMergeException("Conversation changed")
        // Paging and hashing must not hold the global writer lock. Reject a superseded
        // snapshot after work has finished rather than silently reading a stale generation.
        val result = open(current, disposable(current))
        val latest = readRecord(current.conversationId)?.takeIf(::readable)
        if (latest == null || latest.meta.optString("transcript") != current.meta.optString("transcript") ||
            latest.meta.optString("hash") != result.hash) throw StaleMergeException("Conversation changed")
        return result
    }

    fun attachments(record: Record, cacheVerified: Boolean = false): List<Pair<Int, File>> = with(record.meta) {
        fun resolve(path: String) = File(record.dir, path).canonicalFile.also {
            require(it.path.startsWith(record.dir.canonicalPath + File.separator))
        }
        val paths = getJSONArray("media")
        val hashes = optJSONArray("digests")
        val index = (0 until paths.length()).filter { resolve(paths.getString(it)).isFile ||
            hashes?.optString(it)?.matches(Regex("[a-f0-9]{64}")) == true }
        val cache = cacheRoot(record.dir)
        val generation = libraryEpoch.get()
        val refs = if (cacheVerified && index.isNotEmpty()) references(allRecords()) else null
        val revision = if (refs != null) publicationRevision(record) else null
        val scope = owner(record)
        val id = record.conversationId
        val files = index.map { i ->
            val original = resolve(paths.getString(i))
            val allowed = acceptable(record, i)
            if (record.dir.canonicalFile.parentFile != root) return@map original
            val cached = File(cache,original.relativeTo(record.dir.canonicalFile).path).canonicalFile
            require(cached.toPath().startsWith(cache.toPath()))
            val remote = optJSONArray("archival")?.optString(i)?.takeIf { it.length == 64 }
                ?: hashes?.optString(i).orEmpty()
            if (refs != null && scope != null && original.isFile && !cached.exists() &&
                refs.exclusive(id, i, allowed, remote) &&
                !mediaState.getBoolean("removed/$scope/$remote", false) &&
                !mediaState.getBoolean("local-removed/$id/$i", false) &&
                cached.parentFile!!.let { it.isDirectory || it.mkdirs() }) {
                val modified = original.lastModified()
                val size = original.length()
                val digest = w2t.cloud.fullHash(original)
                fun current() = libraryEpoch.get() == generation && original.lastModified() == modified &&
                    original.length() == size && unleased(record, scope) && proven(record, scope, remote) &&
                    mediaState.getString("revision/$id", null) == revision
                if (digest in allowed) {
                    val copy = synchronized(recordLock) {
                        current() && !cached.exists() && !ReadLeases.moveIfIdle(id, original, cached)
                    }
                    // Different Android storage quotas can reject a rename. Verify the
                    // fallback copy off-lock and check the lease again before unlinking.
                    if (copy && runCatching { copyDurably(original, cached, listOf(digest)) }.getOrDefault(false)) {
                        synchronized(recordLock) {
                            if (cached.isFile && cached.length() == size && current())
                                ReadLeases.deleteIfIdle(id, original)
                        }
                    }
                }
            }
            if (original.isFile || !cached.isFile && !cacheVerified) original else cached
        }
        return index.zip(files)
    }

    fun open(record: Record, cacheVerified: Boolean = false): Snapshot = with(record.meta) {
        val f = File(record.dir,getString("transcript")).canonicalFile
        require(f.path.startsWith(record.dir.canonicalPath + File.separator))
        val zone = getString("zone")
        val day = getBoolean("dayFirst")
        val hashes = optJSONArray("digests")
        val archived = optJSONArray("archival")
        val times = optJSONArray("archivalTimes")
        val origins = optJSONArray("archivalOrigins")
        val (index,files) = attachments(record,cacheVerified).unzip()
        val excluded = getJSONArray("skipped")
        Snapshot(record.dir, record.title, zone, day, f,
            files,
            getString("hash"), record.created, parse(f, zone, day, record.dir), optInt("previous"),
            index.map { getJSONArray("paths").getString(it) }, List(excluded.length()) { excluded.getString(it) }, optBoolean("uncertain"),
            index.map { hashes?.optString(it).orEmpty() },
            conversationId = record.conversationId, aliases = record.aliases(), hashes = record.exportHashes(),
            exports = record.exports(),
            archival = index.map { archived?.optString(it).orEmpty() },
            // Legacy mediaTimes are message dates, never evidence of corrected embedded metadata.
            archivalTimes = index.map { slot ->
                times?.optLong(slot)?.takeIf { it > 0 } ?: if (archived?.optString(slot).isNullOrBlank())
                    optJSONArray("mediaTimes")?.optLong(slot) ?: 0L else 0L
            },
            archivalOrigins = index.map { origins?.optString(it).orEmpty() },
            positions = index,
            archivalOccurrences = parseOccurrences(record.meta))
    }

    /**
     * Decide what a staged import is.
     *
     * A previously accepted export resolves directly only when the selected transcript itself
     * was accepted, the record is unique and its date interpretation is compatible. Everything
     * else needs independent, ordered evidence; a name, a participant or one identical line is
     * never sufficient, and several plausible candidates require the user's decision.
     */
    fun plan(s: Snapshot): ImportPlan {
        checkImport(s)
        migrateOnce()
        val scoped = allRecords().filter(::inActiveScope)
        if (scoped.any { record ->
                (locallyTrashed(record) || remotelyDeleted(record)) &&
                    ((s.hash in record.exportHashes() && record.acceptsTranscript(s)) || evaluate(record, s)?.second == true)
            }) return ImportPlan.Trashed
        val all = scoped.filter(::isVisible)
        val identical = all.filter { s.hash in it.exportHashes() && it.acceptsTranscript(s) }
        if (identical.size == 1) return ImportPlan.Identical(identical.single())
        val evaluated = all.mapNotNull { evaluate(it, s) }
        val automatic = evaluated.filter { it.second }
        val plausible = evaluated.filter { !it.second }.map { it.first }
        return when {
            automatic.size == 1 -> {
                val match = automatic.single().first
                if (match.reviewedText) ImportPlan.Identical(match.record)
                else ImportPlan.Merge(match.record, requireNotNull(match.alignment))
            }
            automatic.isNotEmpty() -> ImportPlan.Review(evaluated.map { it.first })
            plausible.isNotEmpty() -> ImportPlan.Review(plausible)
            else -> ImportPlan.New
        }
    }

    private fun evaluate(record: Record, s: Snapshot): Pair<IdentityCandidate, Boolean>? {
        val fingerprint = fingerprintOf(s)
        if (separates(record.conversationId, s.hash, fingerprint)) return null
        val incoming = participantsOf(s.messages).toSet()
        val titleMatch = w2t.chat.meaningfulTitle(s.title) && normalizeTitle(s.title) in (record.aliases() + record.title).map(::normalizeTitle)
        val known = record.participants().toSet()
        // Distinct two-person conversations sometimes contain the same outgoing
        // broadcast. Do not align them on the author alone, even with matching times.
        if (!titleMatch && known.size == 2 && incoming.size == 2 && known != incoming) return null
        val senderHit = known.isEmpty() || known.any { it in incoming }
        if (!titleMatch && !senderHit) return null
        val existing = runCatching { open(record) }.getOrNull() ?: return null
        val zoneCompatible = existing.zone == s.zone && existing.dayFirst == s.dayFirst
        val original = if (zoneCompatible) runCatching {
            Transcript.merge(existing.messages, s.messages)
        }.getOrNull() else null
        val existingSenders = participantsOf(existing.messages).toSet()
        val textMatch = if (original == null && titleMatch && existing.media.isEmpty() && s.media.isEmpty() &&
            existing.skipped.isEmpty() && s.skipped.isEmpty() && existingSenders.isNotEmpty() &&
            w2t.chat.sameTextParticipants(existingSenders, incoming)) {
            w2t.chat.textOverlap(existing.messages, s.messages, zoneCompatible)
        } else null
        val alignment = original ?: textMatch
        // Same timestamp and filename can represent different bytes in unrelated exports.
        // Combining them would make both original links ambiguous. Keep them separate.
        val conflict = alignment?.entries?.any { match ->
            val old = match.previousIndex?.let(existing.links.linked::get) ?: return@any false
            val new = match.incomingIndex?.let(s.links.linked::get) ?: return@any false
            existing.sourceDigest(old).isNotBlank() && s.sourceDigest(new).isNotBlank() &&
                s.sourceDigest(new) !in existing.acceptableDigests(old)
        } == true
        val evidence = alignment?.let { identityEvidence(existing.messages, s.messages, it) }
        // New text on either side of a recovered alignment always needs an explicit decision.
        val strong = (textMatch == null || textMatch.incomingOnly == 0 && textMatch.previousOnly == 0 &&
            textMatch.entries.none { it.fromIncoming }) &&
            !conflict && evidence?.automatic == true && zoneCompatible &&
            existingSenders.intersect(incoming).isNotEmpty()
        // A single shared sender is commonly the archive owner. Different peers
        // need independent evidence before showing even a manual comparison.
        if (!titleMatch && !strong && existingSenders.intersect(incoming).size < 2) return null
        val candidate = IdentityCandidate(
            record, alignment.takeUnless { conflict }, existingSenders.toList(),
            existing.messages.firstOrNull()?.epochMillis, existing.messages.lastOrNull()?.epochMillis,
            existing.messages.firstOrNull()?.time.orEmpty(), existing.messages.lastOrNull()?.time.orEmpty(),
            existing.messages.size, record.meta.optJSONArray("media")?.length() ?: existing.media.size,
            reviewedText = textMatch != null, differentClock = !zoneCompatible, mediaConflict = conflict)
        return candidate to strong
    }

    /** Repair-only path for a previously accepted export. Deliberate local deletions stay deleted. */
    fun commitIdentical(record: Record, s: Snapshot): Snapshot = synchronized(recordLock) {
        checkImport(s)
        val current = readRecord(record.conversationId)?.takeIf(::isVisible) ?: throw StaleMergeException("Conversation changed")
        val prior = open(current)
        val supplied = s.media.indices.associateBy(s::sourceDigest)
        for ((index, target) in prior.media.withIndex()) {
            if (target.exists() || prior.acceptableDigests(index).isEmpty()) continue
            val slot = prior.positions.getOrElse(index) { index }
            if (mediaState.getBoolean("local-removed/${record.conversationId}/$slot", false)) continue
            val source = supplied[prior.sourceDigest(index)] ?: continue
            check(copyDurably(s.media[source], target, prior.acceptableDigests(index)))
        }
        clearReview(s.dir)
        s.dir.deleteRecursively()
        prior
    }

    // Persist intent under the record lock before the atomic record switch. A worker can
    // never see a staged conversation. A dangling intent after a failed rename has no record
    // and drains without a send. A committed record is also reconciled at every activation.
    private fun journalImport(changes: android.content.SharedPreferences.Editor, id: String, scope: String?) {
        if (scope == null) {
            changes.putBoolean("before-setup/$id", true)
            return
        }
        val entry = "pending/$scope/$id"
        changes.putBoolean(entry, true)
            .putString("attempt-version/$entry", UUID.randomUUID().toString())
            .putBoolean("secure/$entry", mediaState.getBoolean("protect/$scope", false) ||
                mediaState.getBoolean("secure/$entry", false))
        // A revised input can repair a terminal, item-specific failure. Keep server waits.
        if (mediaState.getLong("retry-at/$entry", 0L) == Long.MAX_VALUE) {
            changes.remove("retry-at/$entry").remove("retry-count/$entry").remove("limited/$entry")
        }
    }

    /** Commit a staged import as its own conversation, keeping the staging directory name. */
    fun commitNew(s: Snapshot, waitForCloud: Boolean = false): Snapshot = synchronized(recordLock) {
        checkImport(s)
        require(s.dir.parentFile == staging)
        val stored = s.copy(aliases = listOf(s.title), hashes = listOf(s.hash),
            exports = listOfNotNull(s.transcriptDigest.takeIf { it.isNotBlank() }))
        val scope = (s.importBinding ?: importBinding()).ifBlank { null }
        val preferred = importPreference()
        val displayName = preferred?.let { importedSelf(it, participantsOf(stored.messages)) }
        writeRecordJson(stored, waitForCloud, scope)
        checkImport(s)
        val target = File(root, s.dir.name)
        check(!target.exists())
        val changes = mediaState.edit()
        currentGoogle()?.let { user ->
            if (scope == null || mediaState.getString("google-pair/$scope", null) == user)
                changes.putString("google-owner/${stored.conversationId}", user)
        }
        journalImport(changes, stored.conversationId, scope)
        check(changes.commit())
        checkImport(s)
        check(s.dir.renameTo(target))
        if (displayName != null && !selfStore.contains(stored.conversationId)) {
            setSelfName(stored.conversationId, displayName)
        }
        libraryEpoch.incrementAndGet()
        clearReview(target)
        stored.copy(dir = target, messages = stored.messages.relocatePages(File(target, ".w2t-pages")),
            transcript = File(target, s.transcript.relativeTo(s.dir).path),
            media = s.media.map { File(target, it.relativeTo(s.dir).path) })
    }

    /**
     * Merge a staged import into an existing conversation directory. The merged transcript is
     * streamed to a temporary file and verified by re-parsing before the record is switched; the
     * record switch is the single commit point and files written for an aborted attempt are
     * removed again. Entry indexes arrive in source order, so both transcripts are read once.
     */
    fun commitMerge(record: Record, s: Snapshot, alignment: w2t.chat.MergeResult): Snapshot =
        synchronized(recordLock) { commitMergeLocked(record, s, alignment) }

    private fun commitMergeLocked(record: Record, s: Snapshot, alignment: w2t.chat.MergeResult): Snapshot {
        checkImport(s)
        // The plan may have been produced before the lock. Reload the authoritative record so a
        // concurrent archival update is preserved, and reject a plan whose transcript revision was
        // replaced while the media was being prepared.
        val fresh = records().singleOrNull { it.conversationId == record.conversationId }
            ?: throw StaleMergeException("Conversation disappeared while merging")
        if (fresh.dir.canonicalFile != record.dir.canonicalFile) {
            throw StaleMergeException("Conversation moved while merging")
        }
        if (fresh.meta.optString("hash") != record.meta.optString("hash")) {
            throw StaleMergeException("Conversation revision changed while merging")
        }
        val existing = open(fresh)
        if (s.media.isEmpty() && s.skipped.isEmpty() && alignment.incomingOnly == 0 &&
            alignment.entries.all { !it.fromIncoming } && alignment.entries.size == existing.messages.size &&
            alignment.entries.indices.all { alignment.entries[it].message == existing.messages[it] }) {
            return commitIdentical(fresh, s)
        }
        val poolPaths = existing.paths.toMutableList()
        val poolDigests = existing.digests.toMutableList()
        val paths = fresh.meta.getJSONArray("media")
        val poolFiles = existing.positions.mapTo(mutableListOf()) { File(record.dir, paths.getString(it)) }
        val appended = mutableListOf<Int?>()
        val byDigest = poolDigests.withIndex().groupBy({ it.value }) { it.index }
            .mapValues { it.value.toMutableList() }.toMutableMap()
        val mergeDir = File(record.dir, "m-" + UUID.randomUUID().toString().take(8)).canonicalFile
        val transcriptFile = File(record.dir, "t-" + UUID.randomUUID().toString() + ".txt").canonicalFile
        var addedMedia = false
        var committed = false
        try {
            for ((j, incomingFile) in s.media.withIndex()) {
                val digest = s.sourceDigest(j).takeIf { it.isNotBlank() } ?: w2t.cloud.fullHash(incomingFile)
                val pathName = s.paths[j]
                val known = byDigest[digest]
                if (known != null) {
                    val old = known.first()
                    if (old in existing.media.indices && !existing.media[old].exists() &&
                        !mediaState.getBoolean("local-removed/${record.conversationId}/${existing.positions[old]}", false)) {
                        check(copyDurably(incomingFile, poolFiles[old], listOf(digest)))
                    }
                    // Identical bytes are stored once; a different export name still resolves.
                    if (pathName !in poolPaths) {
                        poolPaths += pathName; poolDigests += digest; poolFiles += poolFiles[known.first()]
                        appended += known.first()
                    }
                    continue
                }
                check(incomingFile.isFile)
                if (!mergeDir.isDirectory) check(mergeDir.mkdirs())
                var dest = File(mergeDir, safeBaseName(pathName, incomingFile)).canonicalFile
                require(dest.path.startsWith(mergeDir.path + File.separator))
                if (dest.isFile) dest = File(mergeDir, dest.nameWithoutExtension + "-" +
                    UUID.randomUUID().toString().take(4) + "." + dest.extension).canonicalFile
                incomingFile.copyTo(dest, overwrite = false)
                check(w2t.cloud.fullHash(dest) == digest)
                poolPaths += pathName; poolDigests += digest; poolFiles += dest
                byDigest[digest] = mutableListOf(poolFiles.lastIndex)
                appended += null
                addedMedia = true
            }
            val oldSource = existing.transcript.bufferedReader()
            val newSource = s.transcript.bufferedReader()
            try {
                val old = Blocks(oldSource)
                val new = Blocks(newSource)
                transcriptFile.outputStream().buffered().use { out ->
                    for (entry in alignment.entries) {
                        val block = if (entry.fromIncoming) new.at(entry.incomingIndex!!)
                            else old.at(entry.previousIndex!!)
                        out.write(block.joinToString("\n").toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                    }
                }
                check(old.finish() == existing.messages.size && new.finish() == s.messages.size) {
                    "Merged transcript verification failed"
                }
            } finally {
                runCatching { oldSource.close() }
                runCatching { newSource.close() }
            }
            val parsed = parse(transcriptFile, existing.zone, existing.dayFirst, record.dir)
            val expected = alignment.entries.map { it.message }
            check(parsed.size == expected.size && parsed.indices.all { parsed[it] == expected[it] }) {
                "Merged transcript verification failed"
            }
            val incomingOnlyAt = alignment.entries.mapIndexedNotNull { index, entry ->
                if (entry.incomingIndex != null && entry.previousIndex == null) index else null
            }
            val previous = when {
                incomingOnlyAt.isEmpty() -> 0
                incomingOnlyAt == (parsed.size - incomingOnlyAt.size until parsed.size).toList() ->
                    parsed.size - incomingOnlyAt.size
                else -> 0
            }
            // A newer export may rename the conversation. An older export may not revert a newer
            // title; when chronology is unclear the existing title stays and the alias is kept.
            val decision = chooseTitle(existing.title, s.title,
                existing.messages.lastOrNull()?.epochMillis, s.messages.lastOrNull()?.epochMillis,
                fresh.aliases())
            // Existing pool slots keep their index, so previously prepared objects stay attached
            // to the same attachment. Only slots appended by this import start unprepared.
            val carried = carryArchival(existing, appended)
            val existingOccurrenceKeys = existing.links.linked.entries.mapTo(HashSet()) { (row, att) ->
                "$att:${messageKey(existing.messages[row])}"
            }
            val mergedLinks = Transcript.match(parsed, poolPaths, (existing.skipped + s.skipped).distinct())
            val addedOccurrence = mergedLinks.linked.any { (row, att) ->
                "$att:${messageKey(parsed[row])}" !in existingOccurrenceKeys
            }
            val needsSync = addedMedia || addedOccurrence
            val keepWaiting = needsSync || fresh.meta.optBoolean("waitForCloud")
            val merged = Snapshot(
                dir = record.dir, title = decision.title, zone = existing.zone, dayFirst = existing.dayFirst,
                transcript = transcriptFile, media = poolFiles.toList(), hash = s.hash,
                created = existing.created, messages = parsed, previous = previous,
                paths = poolPaths.toList(), skipped = (existing.skipped + s.skipped).distinct(),
                uncertain = false, digests = poolDigests.toList(),
                conversationId = record.conversationId,
                aliases = decision.aliases,
                hashes = (existing.hashes + s.hash).distinct(),
                exports = (existing.exports + listOfNotNull(s.transcriptDigest.takeIf { it.isNotBlank() }))
                    .distinct(),
                archival = carried.archival,
                archivalTimes = carried.times,
                archivalOrigins = carried.origins,
                archivalOccurrences = pruneOccurrences(existing.archivalOccurrences, parsed))
            if (needsSync) {
                // New bytes or occurrences are not verified yet; never keep a stale verified claim.
                mediaState.edit().remove("verified/${record.conversationId}")
                    .remove("published/${record.conversationId}").apply()
            }
            checkImport(s)
            // Invalidate completion before replacing the record. A crash cannot leave the new
            // revision displaying an old revision's readiness.
            val changes = mediaState.edit().remove("archive-ready/${record.conversationId}")
                .remove("google-receipt/${record.conversationId}")
            if (isPinned(record.conversationId) && poolFiles.any { !it.exists() }) {
                changes.remove("pinned/${record.conversationId}").putBoolean("pin-keep/${record.conversationId}", true)
                    .remove("pin-progress/${record.conversationId}").putString("pinning/${record.conversationId}", "incomplete")
            }
            remoteLabel(record.conversationId)?.let { changes.putString("archive-label/${record.conversationId}", it) }
            val owner = owner(fresh) ?: importBinding().ifBlank { null }
            journalImport(changes, record.conversationId, owner)
            check(changes.commit())
            checkImport(s)
            writeRecordJson(merged, waitForCloud = keepWaiting, backupScope = owner,
                proposedScope = fresh.meta.optString("proposedScope").takeIf(String::isNotBlank))
            committed = true
            runCatching {
                if (existing.transcript.canonicalFile != transcriptFile.canonicalFile) existing.transcript.delete()
            }
            s.dir.deleteRecursively()
            return merged
        } catch (e: Throwable) {
            if (!committed) {
                mergeDir.deleteRecursively()
                transcriptFile.delete()
            }
            throw e
        }
    }

    /** Forward-only block reader over one transcript, matching [Transcript.messageBlocks]. */
    private class Blocks(reader: java.io.BufferedReader) {
        private val cursor = Transcript.BlockReader(reader.lineSequence().iterator())
        private var consumed = 0
        private var last: List<String>? = null
        fun at(target: Int): List<String> {
            require(target >= consumed - 1) { "Merged transcript verification failed" }
            while (consumed <= target) {
                last = cursor.next() ?: error("Merged transcript verification failed")
                consumed++
            }
            return requireNotNull(last)
        }
        fun finish(): Int {
            while (cursor.next() != null) consumed++
            return consumed
        }
    }

    /**
     * Persist the archival preparation outcome for one revision. Returns false when a newer
     * revision replaced the record while media was being prepared, so a stale upload can never
     * overwrite a newer revision's committed state.
     *
     * The whole read-modify-write runs under the record lock, shared with [commitMerge]. Every
     * occurrence result is stored independently, so two occurrences of one physical attachment
     * never overwrite each other. Only a canonical, verified, successful result updates the
     * attachment-level compatibility arrays; a failed or unsupported result still records its
     * occurrence outcome so it stays distinguishable and retryable.
     */
    fun recordArchival(
        conversationId: String, revision: String, entries: List<ArchivalRecord>
    ): Boolean = recordArchival(conversationId, revision, entries, expectedTranscript = null)

    fun recordArchival(
        conversationId: String, revision: String, entries: List<ArchivalRecord>, expectedTranscript: File?
    ): Boolean {
        if (entries.isEmpty()) return true
        return synchronized(recordLock) {
            val record = readRecord(conversationId)?.takeIf(::isVisible) ?: return false
            if (record.meta.optString("hash") != revision ||
                expectedTranscript != null && File(record.dir, record.meta.getString("transcript")) != expectedTranscript) return false
            val before = publicationRevision(record)
            val media = record.meta.getJSONArray("media").length()
            val existingArchival = record.archival()
            val archived = MutableList(media) { existingArchival.getOrNull(it).orEmpty() }
            val times = MutableList(media) { record.meta.optJSONArray("archivalTimes")?.optLong(it) ?: 0L }
            val origins = MutableList(media) { record.meta.optJSONArray("archivalOrigins")?.optString(it).orEmpty() }
            val occurrences = parseOccurrences(record.meta).toMutableList()
            var slots = false
            for (entry in entries) {
                val index = entry.slot
                if (index !in 0 until media) continue
                if (entry.canonical && entry.verified && entry.sha256.length == 64 &&
                    entry.outcome != w2t.save.MetadataOutcome.FAILED.name) {
                    archived[index] = entry.sha256
                    times[index] = entry.epochMillis
                    origins[index] = entry.origin
                    slots = true
                }
                val value = ArchivalOccurrence(
                    entry.messageKey, index,
                    entry.sourceDigest.ifBlank { record.digests().getOrNull(index).orEmpty() },
                    entry.sha256, entry.epochMillis, entry.origin, entry.precision, entry.zone,
                    entry.embeddedMillis, entry.outcome, entry.verified, entry.failure, entry.policy,
                    entry.offsetPresent, entry.durationMs, entry.width, entry.height, entry.bytes)
                val at = occurrences.indexOfFirst { it.key == entry.messageKey && it.attachment == index }
                if (at >= 0) occurrences[at] = value else occurrences += value
            }
            if (slots) {
                record.meta.put("archival", org.json.JSONArray(archived))
                record.meta.put("archivalTimes", org.json.JSONArray(times))
                record.meta.put("archivalOrigins", org.json.JSONArray(origins))
            }
            record.meta.put("archiveOccurrences", occurrencesJson(occurrences))
            if (before != publicationRevision(record)) {
                check(mediaState.edit().remove("archive-ready/$conversationId")
                    .remove("google-receipt/$conversationId").commit())
                writeRecordMeta(record)
            }
            true
        }
    }

    private fun readRecord(id: String): Record? {
        if (!w2t.archive.archiveConversationId.matches(id)) return null
        val folder = File(root, id)
        val file = File(folder, "record.json")
        if (!file.isFile) {
            val legacy = mediaState.getString("record-dir/$id", null) ?: return null
            if (!w2t.archive.archiveConversationId.matches(legacy)) return null
            val dir = File(root, legacy)
            val metadata = File(dir, "record.json")
            if (!metadata.isFile) return null
            return Record(dir, JSONObject(metadata.readText())).takeIf { it.conversationId == id }
        }
        return Record(folder, JSONObject(file.readText())).takeIf { it.conversationId == id }
    }

    private fun portableRecord(record: Record) = JSONObject(record.meta.toString()).apply {
        remove("backupScope")
        remove("proposedScope")
        remove("fileLinks")
        remove("waitForCloud")
        remove("archivePending")
        remove("cloudInstalled")
        remove("cloudLabel")
    }

    private fun publicationRevision(record: Record) =
        w2t.archive.digestArchiveBytes(portableRecord(record).toString().toByteArray())

    fun pendingRevision(chat: Snapshot, scope: String): Boolean = synchronized(recordLock) {
        val record = readRecord(chat.conversationId)?.takeIf(::isVisible) ?: return@synchronized false
        owner(record) == scope && !archiveBlocked(mediaState, scope, record.conversationId) &&
            !record.meta.optBoolean("cloudInstalled") && !isArchiveVerified(record, scope)
    }

    private fun receiptType(record: Record): String =
        if (record.meta.getJSONArray("media").length() == 0) "text" else "media"

    fun confirmText(id: String, label: String, expected: String, current: () -> Boolean): Boolean =
        synchronized(recordLock) {
            val record = readRecord(id)?.takeIf(::isVisible) ?: return@synchronized false
            if (textOwner(id) == null || publicationRevision(record) != expected || !current())
                return@synchronized false
            mediaState.edit().putString("archive-label/$id", label)
                .putString("google-version/$id", expected).putString("google-receipt/$id", receiptType(record))
                .remove("google-writing/$id").commit()
        }

    fun currentPublicationRevision(id: String): String? = synchronized(recordLock) {
        readRecord(id)?.takeIf(::isVisible)?.let(::publicationRevision)
    }

    /** Copy a single committed revision after media occurrence metadata has been written. */
    fun captureForArchive(conversationId: String, expectedRevision: String, expectedTranscript: File? = null):
        w2t.archive.TranscriptArchive.Source? {
        val record = synchronized(recordLock) {
            readRecord(conversationId)?.takeIf(::isVisible)?.takeIf {
                it.meta.optString("hash") == expectedRevision
            }
        } ?: return null
        // Parsing and hashing a multi-megabyte transcript must not hold up writers for
        // every other conversation. Validate the same immutable revision before returning.
        val path = File(record.dir, record.meta.getString("transcript")).canonicalFile
        if (!path.isFile || expectedTranscript != null && path != expectedTranscript.canonicalFile) return null
        val portable = portableRecord(record).toString()
        val snapshot = open(record)
        val hash = w2t.cloud.fullHash(snapshot.transcript)
        return synchronized(recordLock) {
            val current = readRecord(conversationId)?.takeIf(::isVisible) ?: return@synchronized null
            if (current.dir != record.dir || current.meta.optString("hash") != expectedRevision ||
                current.meta.optString("transcript") != record.meta.optString("transcript") ||
                !path.isFile || portableRecord(current).toString() != portable) return@synchronized null
            w2t.archive.TranscriptArchive.Source(snapshot, null, portable, hash)
        }
    }

    fun needsArchive(record: Record, scope: String, firstBinding: Boolean): Boolean {
        val owner = owner(record)
        if (record.meta.optBoolean("cloudInstalled")) return false
        return !locallyTrashed(record) && (owner == scope || claimable(record, scope, firstBinding)) &&
            !mediaState.getBoolean("tombstone/$scope/${record.conversationId}", false) &&
            !isArchiveVerified(record, scope)
    }

    private fun isArchiveVerified(record: Record, scope: String): Boolean =
        mediaState.getString("archive-ready/${record.conversationId}", null) == "$scope/${publicationRevision(record)}"

    fun remoteLabel(id: String): String? =
        mediaState.getString("archive-label/$id", null)?.takeIf { textOwner(id) != null }
            ?: readRecord(id)?.meta?.optString("cloudLabel")?.takeIf { it.isNotBlank() }
            ?: mediaState.getString("archive-label/$id", null)

    fun canAdvanceArchive(id: String, scope: String, parent: String): Boolean = synchronized(recordLock) {
        val record = readRecord(id) ?: return@synchronized false
        owner(record) == scope && isArchiveVerified(record, scope) && !locallyTrashed(record) &&
            !remotelyDeleted(record) && !mediaState.contains("pending/$scope/$id") && remoteLabel(id) == parent
    }

    /** Preserve edits made after the last verified publication as an undoable, local-only copy. */
    fun applyRemoteDeletion(id: String, scope: String, isCurrentAccount: () -> Boolean): Boolean =
        synchronized(recordLock) {
            check(isCurrentAccount())
            val changes = mediaState.edit().putBoolean("tombstone/$scope/$id", true)
                .remove("pending/$scope/$id").remove("trash-op/$scope/$id")
            val record = readRecord(id)?.takeIf { owner(it) == scope }
            val pendingEdit = record != null && (recoverableEdit(record) ||
                !mediaState.contains("tombstone/$scope/$id") &&
                (!isArchiveVerified(record, scope) || mediaState.contains("pending/$scope/$id")))
            if (record != null) {
                changes.remove("archive-ready/$id").remove("verified/$id")
                if (pendingEdit) {
                    changes.putBoolean("local-edit/$scope/$id", true)
                    if (!locallyTrashed(record) && !mediaState.contains("recovered-local/$scope/$id")) {
                        changes.putLong("trash/$id", now())
                    }
                }
            }
            check(isCurrentAccount() && changes.commit())
            pendingEdit
        }

    /** Adopt a legacy index parent only when its local transcript is the same committed text. */
    fun adoptLegacyArchive(
        id: String, scope: String, label: String, restored: w2t.archive.TranscriptArchive.RestoredRecord,
        isCurrentAccount: () -> Boolean
    ): Boolean = synchronized(recordLock) {
        val record = readRecord(id) ?: return@synchronized false
        if (owner(record) != scope || remoteLabel(id) != null || !isCurrentAccount() ||
            record.meta.optString("hash") != restored.record.optString("hash")) return@synchronized false
        val transcript = File(record.dir, record.meta.getString("transcript")).canonicalFile
        if (!transcript.toPath().startsWith(record.dir.canonicalFile.toPath()) || !transcript.isFile ||
            w2t.cloud.fullHash(transcript) != restored.transcriptDigest) {
            return@synchronized false
        }
        mediaState.edit().putString("archive-label/$id", label).commit()
    }

    /** Claim local initial imports in the same transaction that records the verified binding. */
    fun activateArchive(scope: String, firstBinding: Boolean, changes: android.content.SharedPreferences.Editor,
                        isCurrentAccount: () -> Boolean): Boolean = synchronized(recordLock) {
        val state = mediaState.all
        for (record in allRecords()) {
            val id = record.conversationId
            if (owner(record) == scope && mediaState.getString("google-pair/$scope", null) == currentGoogle() &&
                textOwner(id) == null && currentGoogle() != null)
                changes.putString("google-owner/$id", currentGoogle())
            if (claimable(record, scope, firstBinding)) {
                changes.putString("owner/$id", scope).remove("before-setup/$id")
            }
            val logicalChange = owner(record) == scope && pendingTrash(scope, id) != null
            if (!logicalChange && !needsArchive(record, scope, firstBinding)) continue
            val entry = "pending/$scope/$id"
            if (!mediaState.contains(entry)) changes.putBoolean(entry, true)
            if (w2t.cloud.needsReadbackRetry(state, entry)) changes.remove("retry-at/$entry")
        }
        isCurrentAccount() && changes.commit()
    }

    /** Install validated metadata atomically. Preserve existing records and staged imports. */
    fun installArchive(
        id: String, scope: String, label: String, restored: w2t.archive.TranscriptArchive.RestoredRecord,
        expectedParent: String?, isCurrentAccount: () -> Boolean,
        entry: w2t.archive.ConversationIndex.Entry? = null,
        textUser: String? = null
    ): Boolean {
        require(w2t.archive.archiveConversationId.matches(id) && w2t.archive.archiveDigest.matches(label))
        if (expectedParent == null && File(root, id).exists()) return false
        val folder = Files.createTempDirectory(staging.toPath(), "cloud-restore-").toFile()
        try {
            val meta = restored.record
            if (!validateArchiveRecord(id, restored.name, meta)) return false
            val record = Record(folder, meta.put("backupScope", scope.ifBlank { null }).put("waitForCloud", false)
                .put("cloudInstalled", textUser == null).put("cloudLabel", label))
            val transcript = File(folder, restored.name)
            check(transcript.parentFile!!.let { it.isDirectory || it.mkdirs() })
            transcript.outputStream().use { stream ->
                restored.copyTranscriptTo(stream)
                stream.fd.sync()
            }
            // Exercise the same parsing, attachment resolution and occurrence code as a local import.
            record.meta.put("fileLinks", open(record).fileLinks())
            writeRecordMeta(record)
            return synchronized(recordLock) {
                val target = File(root, id)
                if (!isCurrentAccount() || mediaState.getBoolean("tombstone/$scope/$id", false)) return@synchronized false
                if (textUser != null) {
                    // Reserve ownership before the atomic install, even across process death.
                    if (textUser != currentGoogle() || entry != null ||
                        (expectedParent == null && target.exists()) ||
                        (expectedParent != null && textOwner(id) != textUser)) return@synchronized false
                    if (expectedParent == null) check(mediaState.edit().putString("google-owner/$id", textUser).commit())
                }
                if (entry?.deleted == true) {
                    if (expectedParent != null && !canAdvanceArchive(id, scope, expectedParent)) return@synchronized false
                    if (expectedParent == null && target.exists()) return@synchronized false
                    check(mediaState.edit().putLong("trash/$id", requireNotNull(entry.trashAt))
                        .putBoolean("retained/$id", entry.keepMedia).commit())
                }
                if (expectedParent != null) {
                    if (textUser != null) {
                        if (remoteLabel(id) != expectedParent || currentPublicationRevision(id) !=
                            mediaState.getString("google-version/$id", null)) return@synchronized false
                    } else if (entry?.deleted != true && !canAdvanceArchive(id, scope, expectedParent)) return@synchronized false
                    val existing = readRecord(id) ?: return@synchronized false
                    val beforeAdvance = mediaState.edit().remove("revision/$id")
                    if (isPinned(id) || pinStatus(id).active) {
                        if (isPinned(id)) beforeAdvance.putBoolean("pin-keep/$id", true)
                        beforeAdvance.remove("pinned/$id").putString("pinning/$id", "incomplete")
                            .remove("pin-progress/$id")
                    }
                    check(beforeAdvance.commit())
                    advanceArchive(existing, record, transcript, label)
                } else {
                    if (target.exists()) return@synchronized false
                    Files.move(folder.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    libraryEpoch.incrementAndGet()
                }
                val revision = publicationRevision(if (textUser != null) checkNotNull(readRecord(id)) else record)
                if (textUser != null) {
                    // A good transcript is never proof of a Telegram media download.
                    return@synchronized mediaState.edit().putString("google-version/$id", revision)
                        .putString("google-receipt/$id", receiptType(record))
                        .putString("archive-label/$id", label).remove("archive-ready/$id").remove("verified/$id").commit()
                }
                check(mediaState.edit().putString("archive-label/$id", label).putString("verified/$id", scope)
                    .putString("revision/$id", revision).putString("archive-ready/$id", "$scope/$revision").commit())
                true
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun advanceArchive(existing: Record, incoming: Record, transcript: File, label: String) {
        val destination = File(existing.dir, "t-${UUID.randomUUID()}.txt")
        val previousSlots = existing.meta.getJSONArray("media")
        val physicalByDigest = mutableMapOf<String, String>()
        for ((slot, file) in attachments(existing).distinctBy { it.second }) {
            if (file.isFile) physicalByDigest.putIfAbsent(w2t.cloud.fullHash(file), previousSlots.getString(slot))
        }
        val media = incoming.meta.getJSONArray("media")
        val sources = incoming.digests()
        val archival = incoming.archival()
        val assigned = mutableMapOf<String, String>()
        val locations = List(media.length()) { slot ->
            val preferred = archival.getOrNull(slot)?.let(physicalByDigest::get) ?: physicalByDigest[sources[slot]]
            preferred?.takeIf { assigned.putIfAbsent(it, sources[slot])?.let { prior -> prior == sources[slot] } ?: true }
                ?: "r-${label.take(16)}/$slot/${File(media.getString(slot)).name}"
        }
        incoming.meta.put("media", org.json.JSONArray(locations)).put("transcript", destination.name)
        Files.move(transcript.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        try {
            writeRecordMeta(Record(existing.dir, incoming.meta))
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    internal fun validateArchiveRecord(id: String, name: String, meta: JSONObject): Boolean {
        val media = meta.optJSONArray("media") ?: return false
        val paths = meta.optJSONArray("paths") ?: return false
        val digests = meta.optJSONArray("digests") ?: return false
        if (meta.optString("conversationId") != id || meta.optString("transcript") != name ||
            meta.optString("title").isBlank() || meta.optString("hash").isBlank() ||
            !meta.has("created") || !meta.has("dayFirst") || meta.optJSONArray("skipped") == null ||
            media.length() != paths.length() || media.length() != digests.length()) return false
        if (!w2t.archive.safeArchivePath(name) || name == "record.json") return false
        val mediaDigests = mutableMapOf<String, String>()
        for (slot in 0 until media.length()) {
            val path = media.getString(slot)
            val digest = digests.getString(slot)
            if (!w2t.archive.safeArchivePath(path) || !w2t.archive.safeArchivePath(paths.getString(slot)) || path in setOf(name, "record.json") ||
                !w2t.archive.archiveDigest.matches(digest)) return false
            val previous = mediaDigests.put(path, digest)
            if (previous != null && previous != digest) return false
        }
        val seen = mediaDigests.keys + setOf(name, "record.json")
        if (seen.any { path -> generateSequence(path.substringBeforeLast('/', "")) {
                it.substringBeforeLast('/', "").takeIf(String::isNotEmpty)
            }.any { it in seen } }) return false
        java.time.ZoneId.of(meta.getString("zone"))
        return true
    }

    internal data class PublishOutcome(val committed: Boolean, val newlyReady: Boolean)

    /**
     * Atomically validate that [expectedRevision] is still the committed conversation revision and
     * publish the verified/published flags under [recordLock]. Prevents a stale upload from marking
     * a newer merged revision verified between validation and state publication.
     */
    fun publishVerified(
        conversationId: String, expectedRevision: String, scope: String, publicationRevision: String,
        archiveLabel: String, isCurrentAccount: () -> Boolean
    ): PublishOutcome =
        synchronized(recordLock) {
            val record = readRecord(conversationId)?.takeIf(::isVisible)
                ?: return@synchronized PublishOutcome(committed = false, newlyReady = false)
            if (record.meta.optString("hash") != expectedRevision ||
                publicationRevision(record) != publicationRevision ||
                archiveBlocked(mediaState, scope, conversationId) ||
                owner(record)?.let { it != scope } == true || !isCurrentAccount()) {
                return@synchronized PublishOutcome(committed = false, newlyReady = false)
            }
            val newlyReady = !isArchiveVerified(record, scope)
            val pending = "pending/$scope/$conversationId"
            if (pendingTrash(scope, conversationId) != null)
                return@synchronized PublishOutcome(committed = false, newlyReady = false)
            check(mediaState.edit().apply {
                if (textOwner(conversationId) != null) putString("google-version/$conversationId", publicationRevision)
                    .putString("google-receipt/$conversationId", receiptType(record))
            }.putString("verified/$conversationId", scope)
                .putString("revision/$conversationId", publicationRevision)
                .putString("archive-ready/$conversationId", "$scope/$publicationRevision")
                .putString("archive-label/$conversationId", archiveLabel).putString("owner/$conversationId", scope)
                .remove("retry-at/$pending").remove("retry-count/$pending").remove("attempt-version/$pending")
                .putBoolean("published/$conversationId", true)
                .remove(pending).remove("secure/$pending").remove("limited/$pending").commit())
            PublishOutcome(committed = true, newlyReady = newlyReady)
        }

    private fun writeRecordMeta(record: Record) {
        val temp = File(record.dir, ".record-${UUID.randomUUID()}.tmp")
        temp.outputStream().use { it.write(record.meta.toString().toByteArray()); it.fd.sync() }
        val target = File(record.dir, "record.json")
        libraryEpoch.incrementAndGet()
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            check(temp.renameTo(target))
        }
    }

    private fun writeRecordJson(
        snapshot: Snapshot, waitForCloud: Boolean, backupScope: String? = mediaState.getString("binding", null),
        proposedScope: String? = mediaState.getString("signed-out-scope", null)
    ) {
        val bytes = snapshot.metadata()
            .put("archivePending", true)
            .put("waitForCloud", waitForCloud && snapshot.media.isNotEmpty())
            .put("proposedScope", proposedScope.takeIf { backupScope == null })
            .put("backupScope", backupScope).toString().toByteArray()
        val temp = File(snapshot.dir, ".record-${UUID.randomUUID()}.tmp")
        temp.outputStream().use { it.write(bytes); it.fd.sync() }
        val target = File(snapshot.dir, "record.json")
        libraryEpoch.incrementAndGet()
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            check(temp.renameTo(target))
        }
    }

    /**
     * Persist a pending identity review next to the staged import so process death does not lose
     * the user's decision point. Only references and the staged export are recorded.
     */
    fun rememberReview(staged: Snapshot, candidates: List<IdentityCandidate>) {
        checkImport(staged)
        val json = JSONObject()
            .put("binding", staged.importBinding ?: importBinding())
            .put("google", staged.importGoogle ?: currentGoogle().orEmpty())
            .put("title", staged.title).put("zone", staged.zone).put("dayFirst", staged.dayFirst)
            .put("hash", staged.hash).put("created", staged.created)
            .put("transcriptDigest", staged.transcriptDigest)
            .put("transcript", staged.transcript.relativeTo(staged.dir).path)
            .put("media", org.json.JSONArray(staged.media.map { it.relativeTo(staged.dir).path }))
            .put("paths", org.json.JSONArray(staged.paths))
            .put("skipped", org.json.JSONArray(staged.skipped))
            .put("digests", org.json.JSONArray(staged.digests))
            .put("candidates", org.json.JSONArray(candidates.map { it.record.conversationId }))
        val file = File(staged.dir, REVIEW)
        val temp = File(staged.dir, "$REVIEW.tmp")
        temp.outputStream().use { it.write(json.toString().toByteArray()); it.fd.sync() }
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            check(temp.renameTo(file))
        }
    }

    fun forgetReview(staged: Snapshot) = clearReview(staged.dir)

    private fun clearReview(dir: File) {
        val file = File(dir, REVIEW)
        if (file.isFile) file.delete()
        File(dir, "$REVIEW.tmp").delete()
    }

    /**
     * Rebuild a pending review after a restart. Out-of-scope staging is retained, and a
     * merge is never approved automatically: the comparison is shown again.
     */
    fun restorePendingReview(): Pair<Snapshot, List<IdentityCandidate>>? {
        for (dir in staging.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            if (!dir.isDirectory || !dir.name.matches(stagingId)) continue
            val file = File(dir, REVIEW)
            if (!file.isFile) continue
            val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            // Legacy reviews have no proof of account. Reopen only before the first account setup.
            if (!json.has("binding") && mediaState.getBoolean("configured", false)) continue
            if (json.optString("binding") != importBinding() || json.optString("google") != currentGoogle().orEmpty()) continue
            val restored = runCatching { rebuildReview(dir, json) }.getOrNull() ?: continue
            if (restored.first.importBinding == importBinding() &&
                restored.first.importGoogle == currentGoogle().orEmpty()) return restored
        }
        return null
    }

    private fun rebuildReview(dir: File, json: JSONObject): Pair<Snapshot, List<IdentityCandidate>>? {
        val binding = json.optString("binding")
        if (binding != importBinding()) return null
        val transcript = File(dir, json.getString("transcript")).canonicalFile
        if (!transcript.path.startsWith(dir.canonicalPath + File.separator) || !transcript.isFile) return null
        val zone = json.getString("zone")
        val dayFirst = json.getBoolean("dayFirst")
        val media = json.getJSONArray("media").let { array ->
            List(array.length()) { i ->
                val file = File(dir, array.getString(i)).canonicalFile
                require(file.path.startsWith(dir.canonicalPath + File.separator) && file.isFile)
                file
            }
        }
        val paths = json.getJSONArray("paths").let { array -> List(array.length()) { array.getString(it) } }
        val skipped = json.getJSONArray("skipped").let { array -> List(array.length()) { array.getString(it) } }
        val digests = json.getJSONArray("digests").let { array -> List(array.length()) { array.getString(it) } }
        if (paths.size != media.size || digests.size != media.size) return null
        val messages = parse(transcript, zone, dayFirst, dir)
        if (messages.isEmpty()) return null
        val staged = Snapshot(dir, json.getString("title"), zone, dayFirst, transcript, media,
            json.getString("hash"), json.getLong("created"), messages, 0, paths, skipped,
            digests = digests, transcriptDigest = json.optString("transcriptDigest"),
            conversationId = dir.name, aliases = listOf(json.getString("title")), importBinding = binding,
            importGoogle = json.optString("google"))
        if (staged.transcriptDigest != w2t.cloud.fullHash(transcript) ||
            media.indices.any { w2t.cloud.fullHash(media[it]) != digests[it] }) return null
        return staged to relatedCandidates(staged)
    }

    /** Recompute the comparison for a restored review from the current library. */
    private fun relatedCandidates(staged: Snapshot): List<IdentityCandidate> =
        records().mapNotNull { evaluate(it, staged)?.first }

    fun preferenceKey() = importNameKey(currentGoogle() ?: importBinding().takeIf(String::isNotEmpty)?.let { "telegram/$it" })

    private fun importPreference(): String? {
        val prefs = storage.preferences("chat.import")
        val key = preferenceKey()
        if (prefs.contains(key)) return prefs.getString(key, null)
        // Upgrade older libraries only if all visible choices agree.
        val prior = records().mapNotNull { selfStore.getString(it.conversationId, null)?.takeIf(String::isNotBlank) }
            .distinctBy { it.trim().lowercase(java.util.Locale.ROOT) }.singleOrNull()
        if (prior != null && key == preferenceKey() && !prefs.contains(key)) prefs.edit().putString(key, prior).apply()
        return prefs.getString(key, null)
    }

    fun setSelfName(conversationId: String, name: String?) {
        // An explicit reset is stored as an empty value so a legacy title key cannot resurrect it.
        val prefs = storage.preferences("chat.import")
        val key = preferenceKey()
        if (!name.isNullOrBlank() && !prefs.contains(key)) prefs.edit().putString(key, name.trim()).apply()
        selfStore.edit().putString(conversationId, name?.trim().orEmpty()).apply()
    }

    /**
     * Resolve the reader's "my name" for one conversation.
     *
     * The conversationId is the primary key. A legacy title key is migrated only when exactly one
     * conversation can claim it and the name exists there; ambiguous values are never applied and
     * the decision is remembered.
     */
    fun selfName(conversationId: String, title: String, participants: Collection<String>): String? {
        val stored = when {
            selfStore.contains(conversationId) -> selfStore.getString(conversationId, null).orEmpty()
                .let { if (it.isBlank()) StoredName.Cleared else StoredName.Value(it) }
            else -> StoredName.Absent
        }
        val legacy = if (title.isBlank() || selfStore.getBoolean("legacy/$title", false)) null
            else selfStore.getString(title, null)?.takeIf { it.isNotBlank() }
        val owners = if (stored is StoredName.Absent && legacy != null) {
            records().filter { record ->
                record.aliases().any { normalizeTitle(it) == normalizeTitle(title) }
            }.map { it.conversationId }
        } else emptyList()
        if (stored is StoredName.Absent && legacy != null) {
            val claimable = legacyNameClaimable(conversationId, legacy, participants, owners)
            val edits = selfStore.edit().putBoolean("legacy/$title", true)
            if (claimable) edits.putString(conversationId, legacy)
            edits.apply()
        }
        val resolved = resolveSelfName(conversationId, stored, legacy, participants, owners)
        if (stored !is StoredName.Absent || resolved != null || legacy != null) return resolved
        return importedSelf(importPreference(), participants)
    }

    private fun safeBaseName(path: String, fallback: File): String {
        val base = path.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().trim('.', ' ')
        return base.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: fallback.name
    }

    internal fun fingerprintOf(s: Snapshot): String {
        val first = s.messages.firstOrNull()
        val last = s.messages.lastOrNull()
        val material = participantsOf(s.messages).sorted().joinToString("\u0001") + "\u0002" + s.messages.size +
            "\u0002" + (first?.sender.orEmpty() + "|" + first?.time.orEmpty() + "|" + first?.text.orEmpty()) +
            "\u0002" + (last?.sender.orEmpty() + "|" + last?.time.orEmpty() + "|" + last?.text.orEmpty())
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun separates(conversationId: String, hash: String, fingerprint: String): Boolean {
        fun contains(key: String, value: String): Boolean =
            identityState.getString(key, null)?.let { stored ->
                runCatching {
                    val array = org.json.JSONArray(stored)
                    (0 until array.length()).any { array.optString(it) == value }
                }.getOrDefault(false)
            } ?: false
        return contains("sep/$conversationId", hash) || contains("sep/$conversationId/fp", fingerprint)
    }

    /** Remember that the user chose to keep [hash] separate from this conversation. */
    fun rememberSeparation(conversationId: String, hash: String, fingerprint: String) {
        fun add(key: String, value: String) {
            val current = identityState.getString(key, null)?.let { runCatching { org.json.JSONArray(it) }.getOrNull() }
                ?: org.json.JSONArray()
            val values = List(current.length()) { current.optString(it) }.filter { it.isNotBlank() }.toMutableList()
            if (value !in values) values += value
            identityState.edit().putString(key, org.json.JSONArray(values).toString()).apply()
        }
        add("sep/$conversationId", hash)
        add("sep/$conversationId/fp", fingerprint)
    }

    private fun normalizeTitle(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFC)
            .replace(Regex("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069\\ufeff]"), "")
            .trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    /**
     * Compatibility entry point for callers that already hold a staged snapshot (reader preview
     * keep, tests). Ambiguous identity is kept separate rather than merged without review.
     *
     * A merge whose plan was invalidated by a newer commit is replanned once against the
     * authoritative record instead of overwriting committed history.
     */
    fun retain(s: Snapshot, waitForCloud: Boolean = false): Snapshot {
        repeat(2) { attempt ->
            val plan = plan(s)
            try {
                return when (plan) {
                    is ImportPlan.Identical -> commitIdentical(plan.record, s)
                    is ImportPlan.Merge -> commitMerge(plan.record, s, plan.alignment)
                    ImportPlan.Trashed -> throw StaleMergeException("Conversation in Trash")
                    else -> commitNew(s, waitForCloud)
                }
            } catch (e: StaleMergeException) {
                if (attempt == 1) throw e
            }
        }
        error("unreachable")
    }
}
