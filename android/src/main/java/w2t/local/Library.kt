package w2t.local

import android.content.Context
import android.net.Uri
import org.json.JSONObject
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
    val archivalOccurrences: List<ArchivalOccurrence> = emptyList()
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
        put("media", org.json.JSONArray(media.map { it.relativeTo(dir).path }))
    }

    fun sourceDigest(index: Int): String = digests.getOrNull(index).orEmpty()

    /**
     * The remote object identity. Legacy records have no separate archival digest, so the source
     * digest remains the object id until preparation records a corrected copy.
     */
    fun archivalDigest(index: Int): String =
        archival.getOrNull(index)?.takeIf { it.length == 64 } ?: sourceDigest(index)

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
    val messageCount: Int, val mediaCount: Int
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
    val canonical: Boolean = false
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
    val offsetPresent: Boolean = false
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
            .put("policy", record.policy).put("offset", record.offsetPresent))
    }
    return array
}

private fun parseOccurrences(meta: JSONObject): List<ArchivalOccurrence> =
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
                    row.optBoolean("offset")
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
    data class Identical(val record: Record) : ImportPlan
    data class Merge(val record: Record, val alignment: w2t.chat.MergeResult) : ImportPlan
    data class Review(val candidates: List<IdentityCandidate>) : ImportPlan
    data object New : ImportPlan
}

private val stagingId = Regex("[a-f0-9-]{36}")
private const val REVIEW = ".review.json"

internal class Library(private val app: Context) {
    private val root = File(app.noBackupFilesDir, "library").canonicalFile.apply { mkdirs() }
    private val staging = File(app.noBackupFilesDir, "staging").canonicalFile.apply { mkdirs() }
    private val abandoned = staging.listFiles().orEmpty()

    /**
     * Remove abandoned staging directories. A staged import that is waiting for the user's
     * identity decision is protected until that decision is made or cancelled.
     */
    fun cleanInterruptedImports(protected: Collection<File> = emptyList()) {
        val active = Exports.active.value
        val keep = protected.map { it.canonicalFile }
        abandoned.filter { it.isDirectory && it.name.matches(stagingId) }.forEach { folder ->
            if (folder.canonicalFile in keep) return@forEach
            if (File(folder, REVIEW).isFile) return@forEach
            if (active?.items?.any { it.file.startsWith(folder) } == true) return@forEach
            folder.deleteRecursively()
        }
    }

    fun waiting(record: Record) = record.meta.optBoolean("waitForCloud") &&
        !mediaState.getBoolean("published/${record.conversationId}",false)

    fun records(): List<Record> {
        migrateOnce()
        return root.listFiles().orEmpty().mapNotNull { dir ->
            runCatching { Record(dir, JSONObject(File(dir,"record.json").readText())) }.getOrNull()
        }.sortedByDescending { it.created }
    }

    private val identityState = app.getSharedPreferences("w2t.identity",0)
    private val selfStore = app.getSharedPreferences("w2t.self",0)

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
                val pending = synchronized(migratedDirs) { dir.name !in migratedDirs }
                if (!pending) continue
                // A failed upgrade is retried on the next call instead of being skipped forever.
                // Migration rewrites record.json, so it shares the record lock with archival writes.
                if (runCatching { synchronized(recordLock) { migrateRecord(dir) } }.isSuccess) {
                    synchronized(migratedDirs) { migratedDirs += dir.name }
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
        // Anything not referenced by record.json is debris from an interrupted merge.
        val expected = mutableSetOf("record.json")
        meta.optString("transcript").takeIf { it.isNotBlank() }?.let { expected += it }
        meta.optJSONArray("media")?.let { array -> for (i in 0 until array.length()) expected += array.optString(i) }
        val pages = File(dir, ".w2t-pages")
        dir.walkTopDown().onEnter { it.name != ".w2t-pages" }.onFail { _, _ -> }
            .filter { it.isFile && it.parentFile != pages }
            .forEach { candidate ->
                if (candidate.relativeTo(dir).path !in expected) candidate.delete()
            }
        dir.walkTopDown().onEnter { it.name != ".w2t-pages" }.onFail { _, _ -> }
            .filter { it.isDirectory && it != dir }
            .sortedByDescending { it.path.length }
            .forEach { candidate -> if (candidate.listFiles().isNullOrEmpty()) candidate.delete() }
    }

    private fun remapStateKeys(from: String, to: String) {
        val edits = mediaState.edit()
        var any = false
        for (key in mediaState.all.keys.toList()) {
            val renamed = when {
                key == "verified/$from" -> "verified/$to"
                key == "published/$from" -> "published/$to"
                key == "before-setup/$from" -> "before-setup/$to"
                key.startsWith("local-removed/$from/") -> "local-removed/$to/" + key.substringAfterLast('/')
                key.startsWith("pending/") && key.endsWith("/$from") -> key.dropLast(from.length) + to
                else -> null
            } ?: continue
            if (!mediaState.all.containsKey(renamed)) {
                when (val value = mediaState.all[key]) {
                    is Boolean -> edits.putBoolean(renamed, value)
                    is String -> edits.putString(renamed, value)
                }
                any = true
            }
            edits.remove(key)
        }
        if (any) edits.apply()
    }

    private fun parse(file: File, zone: String, dayFirst: Boolean, dir: File) =
        pageMessages(file, zone, dayFirst, File(dir,".w2t-pages"))

    suspend fun stage(uris: List<Uri>, title: String, zone: String, dayFirst: Boolean,
                      index: Int?, expected: String?, progress: (Long) -> Unit): Snapshot {
        val dir = File(staging, UUID.randomUUID().toString()).canonicalFile
        try {
            val raw = ChatImport.read(app, uris, dir, index, expected, progress)
            val inferred = title.ifBlank {
                chatTitle(raw.sourceName, raw.paths.getValue(raw.transcript), app.getString(com.drdisagree.teledrive.R.string.chat_untitled))
            }
            val order = if (title.isBlank()) raw.transcript.bufferedReader().use {
                detectDayFirst(it.lineSequence(), dayFirst)
            } else dayFirst
            val messages = runInterruptible { parse(raw.transcript, zone, order, dir) }
            currentCoroutineContext().ensureActive()
            return Snapshot(dir, inferred, zone, order, raw.transcript, raw.media, raw.hash,
                System.currentTimeMillis(), messages, paths = raw.media.map { raw.paths.getValue(it) }, skipped = raw.skipped.map { it.path },
                digests = raw.media.map { raw.digests.getValue(it) },
                transcriptDigest = w2t.cloud.fullHash(raw.transcript))
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    private val mediaState = app.getSharedPreferences("media-sync",0)
    private fun cacheRoot(dir: File) = File(app.cacheDir,"chat-media/${dir.name}").canonicalFile

    /**
     * Deletes only disposable cache copies. Cache entries are verified copies or restored
     * downloads, never the only copy of pending or unverified media. Verification markers
     * describe the cloud copy and therefore survive a device-cache clear; they are dropped
     * only together with a removed conversation directory.
     */
    fun clearCache(dir: File) {
        val cache = cacheRoot(dir)
        if (cache.isDirectory) cache.deleteRecursively()
        if (!dir.isDirectory) {
            mediaState.edit().remove("verified/${dir.name}").remove("published/${dir.name}").apply()
        }
    }

    companion object {
        private val migratedDirs = mutableSetOf<String>()
        /** Serializes record writes so a stale archival update cannot clobber a newer merge. */
        private val recordLock = Any()
    }

    fun acceptsTarget(chat: Snapshot, target: File): Boolean {
        if (!chat.saved || !chat.dir.isDirectory || target !in chat.media) return false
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
        val source = record.digests().getOrNull(index).orEmpty()
        val archival = record.archival().getOrNull(index).orEmpty()
        return listOf(source, archival).filter { it.length == 64 }.distinct()
    }

    fun openForReading(record: Record): Snapshot {
        val binding = mediaState.getString("binding",null)
        val verified = binding != null && mediaState.getString("verified/${record.conversationId}",null) == binding
        return open(record, verified && Exports.active.value == null)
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
        val files = index.map { i ->
            val original = resolve(paths.getString(i))
            val allowed = acceptable(record, i)
            if (record.dir.canonicalFile.parentFile != root) return@map original
            val cached = File(cache,original.relativeTo(record.dir.canonicalFile).path).canonicalFile
            require(cached.toPath().startsWith(cache.toPath()))
            if (cacheVerified && original.isFile && !cached.exists() && allowed.isNotEmpty() &&
                cached.parentFile!!.let { it.isDirectory || it.mkdirs() }) {
                val digest = w2t.cloud.fullHash(original)
                if (digest in allowed) {
                    // Android may put the cache under a separate storage quota, preventing rename.
                    if (!original.renameTo(cached)) runCatching {
                        val tmp = File.createTempFile("media-",".part",cached.parentFile)
                        try {
                            original.copyTo(tmp,overwrite = true)
                            if (w2t.cloud.fullHash(tmp) == digest && tmp.renameTo(cached)) original.delete()
                        } finally { tmp.delete() }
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
            archivalTimes = index.map { times?.optLong(it) ?: 0L },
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
        migrateOnce()
        val all = records()
        val identical = all.filter { s.hash in it.exportHashes() && it.acceptsTranscript(s) }
        if (identical.size == 1) return ImportPlan.Identical(identical.single())
        val evaluated = all.mapNotNull { evaluate(it, s) }
        val automatic = evaluated.filter { it.second }
        val plausible = evaluated.filter { !it.second }.map { it.first }
        return when {
            automatic.size == 1 -> ImportPlan.Merge(automatic[0].first.record, automatic[0].first.alignment!!)
            automatic.isNotEmpty() -> ImportPlan.Review(evaluated.map { it.first })
            plausible.isNotEmpty() -> ImportPlan.Review(plausible)
            else -> ImportPlan.New
        }
    }

    private fun evaluate(record: Record, s: Snapshot): Pair<IdentityCandidate, Boolean>? {
        val fingerprint = fingerprintOf(s)
        if (separates(record.conversationId, s.hash, fingerprint)) return null
        val incoming = participantsOf(s.messages).toSet()
        val titleMatch = normalizeTitle(s.title) in (record.aliases() + record.title).map(::normalizeTitle)
        val known = record.participants().toSet()
        val senderHit = known.isEmpty() || known.any { it in incoming }
        if (!titleMatch && !senderHit) return null
        val existing = runCatching { open(record) }.getOrNull() ?: return null
        val zoneCompatible = existing.zone == s.zone && existing.dayFirst == s.dayFirst
        val alignment = if (zoneCompatible) runCatching {
            Transcript.merge(existing.messages, s.messages)
        }.getOrNull() else null
        val existingSenders = participantsOf(existing.messages).toSet()
        val evidence = alignment?.let { identityEvidence(existing.messages, s.messages, it) }
        val strong = evidence?.automatic == true && zoneCompatible &&
            existingSenders.intersect(incoming).isNotEmpty()
        val candidate = IdentityCandidate(
            record, alignment, existingSenders.toList(),
            existing.messages.firstOrNull()?.epochMillis, existing.messages.lastOrNull()?.epochMillis,
            existing.messages.firstOrNull()?.time.orEmpty(), existing.messages.lastOrNull()?.time.orEmpty(),
            existing.messages.size, record.meta.optJSONArray("media")?.length() ?: existing.media.size)
        return candidate to strong
    }

    /** Repair-only path for a previously accepted export. Deliberate local deletions stay deleted. */
    fun commitIdentical(record: Record, s: Snapshot): Snapshot {
        val prior = open(record)
        for ((index, target) in prior.media.withIndex()) {
            if (target.exists() || prior.archivalDigest(index).isEmpty()) continue
            val slot = prior.positions.getOrElse(index) { index }
            if (mediaState.getBoolean("local-removed/${record.conversationId}/$slot", false)) continue
            val source = s.media.getOrNull(index) ?: continue
            if (s.sourceDigest(index) != prior.sourceDigest(index) || s.paths.getOrNull(index) != prior.paths[index]) continue
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
            val digest = s.sourceDigest(index)
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                check(w2t.cloud.fullHash(target).let { it == digest || it in prior.acceptableDigests(index) })
            }
        }
        clearReview(s.dir)
        s.dir.deleteRecursively()
        return prior
    }

    /** Commit a staged import as its own conversation, keeping the staging directory name. */
    fun commitNew(s: Snapshot, waitForCloud: Boolean = false): Snapshot {
        require(s.dir.parentFile == staging)
        val stored = s.copy(aliases = listOf(s.title), hashes = listOf(s.hash),
            exports = listOfNotNull(s.transcriptDigest.takeIf { it.isNotBlank() }))
        clearReview(s.dir)
        writeRecordJson(stored, waitForCloud)
        val target = File(root, s.dir.name)
        check(s.dir.renameTo(target))
        return stored.copy(dir = target, messages = stored.messages.relocatePages(File(target, ".w2t-pages")),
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
        val poolPaths = existing.paths.toMutableList()
        val poolDigests = existing.digests.toMutableList()
        val poolFiles = existing.media.toMutableList()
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
            clearReview(s.dir)
            writeRecordJson(merged, waitForCloud = keepWaiting)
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
    ): Boolean {
        if (entries.isEmpty()) return true
        return synchronized(recordLock) {
            val record = records().singleOrNull { it.conversationId == conversationId } ?: return false
            if (record.meta.optString("hash") != revision) return false
            val media = record.meta.getJSONArray("media").length()
            val archived = MutableList(media) { record.archival().getOrNull(it).orEmpty() }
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
                    entry.offsetPresent)
                val at = occurrences.indexOfFirst { it.key == entry.messageKey && it.attachment == index }
                if (at >= 0) occurrences[at] = value else occurrences += value
            }
            if (slots) {
                record.meta.put("archival", org.json.JSONArray(archived))
                record.meta.put("archivalTimes", org.json.JSONArray(times))
                record.meta.put("archivalOrigins", org.json.JSONArray(origins))
            }
            record.meta.put("archiveOccurrences", occurrencesJson(occurrences))
            writeRecordMeta(record)
            true
        }
    }

    internal data class PublishOutcome(val committed: Boolean, val newlyReady: Boolean)

    /**
     * Atomically validate that [expectedRevision] is still the committed conversation revision and
     * publish the verified/published flags under [recordLock]. Prevents a stale upload from marking
     * a newer merged revision verified between validation and state publication.
     */
    fun publishVerified(conversationId: String, expectedRevision: String, scope: String): PublishOutcome =
        synchronized(recordLock) {
            val record = records().singleOrNull { it.conversationId == conversationId }
                ?: return@synchronized PublishOutcome(committed = false, newlyReady = false)
            if (record.meta.optString("hash") != expectedRevision) {
                return@synchronized PublishOutcome(committed = false, newlyReady = false)
            }
            val newlyReady = waiting(record)
            check(mediaState.edit().putString("verified/$conversationId", scope)
                .putBoolean("published/$conversationId", true).commit())
            PublishOutcome(committed = true, newlyReady = newlyReady)
        }

    /** The committed transcript revision, used to detect a newer revision before publishing. */
    fun currentRevision(conversationId: String): String? =
        records().singleOrNull { it.conversationId == conversationId }?.meta?.optString("hash")

    private fun writeRecordMeta(record: Record) {
        val temp = File(record.dir, ".record-${UUID.randomUUID()}.tmp")
        temp.outputStream().use { it.write(record.meta.toString().toByteArray()); it.fd.sync() }
        val target = File(record.dir, "record.json")
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            check(temp.renameTo(target))
        }
    }

    private fun writeRecordJson(snapshot: Snapshot, waitForCloud: Boolean) {
        val bytes = snapshot.metadata()
            .put("waitForCloud", waitForCloud && snapshot.media.isNotEmpty())
            .put("backupScope", mediaState.getString("binding", null)).toString().toByteArray()
        val temp = File(snapshot.dir, ".record-${UUID.randomUUID()}.tmp")
        temp.outputStream().use { it.write(bytes); it.fd.sync() }
        val target = File(snapshot.dir, "record.json")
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
        val json = JSONObject()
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
     * Rebuild a pending review after a restart. Invalid or vanished staging is discarded, and a
     * merge is never approved automatically: the comparison is shown again.
     */
    fun restorePendingReview(): Pair<Snapshot, List<IdentityCandidate>>? {
        for (dir in staging.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            if (!dir.isDirectory || !dir.name.matches(stagingId)) continue
            val file = File(dir, REVIEW)
            if (!file.isFile) continue
            val restored = runCatching { rebuildReview(dir) }.getOrNull()
            if (restored == null) {
                dir.deleteRecursively()
                continue
            }
            return restored
        }
        return null
    }

    private fun rebuildReview(dir: File): Pair<Snapshot, List<IdentityCandidate>>? {
        val json = JSONObject(File(dir, REVIEW).readText())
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
            conversationId = dir.name, aliases = listOf(json.getString("title")))
        return staged to relatedCandidates(staged)
    }

    /** Recompute the comparison for a restored review from the current library. */
    private fun relatedCandidates(staged: Snapshot): List<IdentityCandidate> =
        records().mapNotNull { evaluate(it, staged)?.first }

    fun setSelfName(conversationId: String, name: String?) {
        // An explicit reset is stored as an empty value so a legacy title key cannot resurrect it.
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
        return resolveSelfName(conversationId, stored, legacy, participants, owners)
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
                    else -> commitNew(s, waitForCloud)
                }
            } catch (e: StaleMergeException) {
                if (attempt == 1) throw e
            }
        }
        error("unreachable")
    }
}
