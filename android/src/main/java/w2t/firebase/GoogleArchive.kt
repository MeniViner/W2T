package w2t.firebase

import java.io.File
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import w2t.archive.*
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments
import w2t.local.ArchiveStorage
import w2t.local.Library
import w2t.local.TrashChange

/** A text publication never grants permission to evict an attachment. */
internal class GoogleArchive(storage: ArchiveStorage, private val user: GoogleStore, private val current: () -> Boolean) {
    private val prefs = storage.preferences("media-sync")
    private val library = Library(storage)
    private val scratch = File(storage.cacheDir, "google/${user.owner}")
    private fun valid() = current() && user.active() && prefs.getString(GOOGLE_OWNER, null) == user.owner
    val documents = GoogleDocuments(user, ::valid)
    private val index = ConversationIndex(documents, scratch)
    private val archive = TranscriptArchive(documents, scratch)

    /** Caller has verified the live Telegram identity, destination marker and standard mode. */
    suspend fun link(hint: TelegramHint, legacy: CloudDocuments) {
        val scope = hint.scope
        check(valid() && archiveDigest.matches(scope))
        val pair = "google-pair/$scope"
        check(prefs.getString(pair, user.owner) == user.owner)
        val records = library.allRecords()
        check(records.none { library.owner(it) == scope && library.textOwner(it.conversationId)?.let { it != user.owner } == true })
        user.bindTelegram(hint)
        check(valid())
        val edit = prefs.edit().putString(pair, user.owner)
        for (record in records) {
            val id = record.conversationId
            val owner = library.owner(record)
            if (owner == scope) edit.putString("google-owner/$id", user.owner)
            if (owner == null && library.textOwner(id) == user.owner) {
                edit.putString("owner/$id", scope)
                if (!prefs.contains("trash/$id")) edit.putBoolean("pending/$scope/$id", true)
            }
        }
        check(valid() && edit.commit())
        val migrated = "google-migrated/$scope"
        if (!prefs.getBoolean(migrated, false)) {
            val target = index.catalog()
            val old = ConversationIndex(legacy, scratch).catalog()
            check(!old.unknownDamage && old.conflicts.isEmpty() && !target.unknownDamage)
            for ((id, entry) in old.entries) {
                check(valid() && !target.blocked(id))
                if (entry.deleted || id in target.entries || prefs.contains("tombstone/$scope/$id")) continue
                if (records.any { it.conversationId == id && library.owner(it) != scope }) continue
                val label = entry.history.first()
                val source = old.objects.getValue(label)
                // Validate the exact old bytes, then read back from Firebase before making them discoverable.
                val file = File(scratch, "migration-${UUID.randomUUID()}")
                try {
                    val staged = CloudDocument(label, source.bytes, source.kind) { path ->
                        source.download(file)
                        java.nio.file.Files.createLink(path.toPath(), file.toPath())
                    }
                    checkNotNull(archive.readForInstall(id, staged)).use {
                        check(library.validateArchiveRecord(id, it.name, it.record))
                    }
                    check(valid())
                    documents.verifyStaged(label, file, scratch, index = false, streamed = source.kind == "transcript-v2")
                    check(index.register(id, label, ::valid) { it == null })
                } finally { file.delete() }
            }
            check(valid() && prefs.edit().putBoolean(migrated, true).commit())
        }
    }

    /** Sync while Telegram is disconnected. Never assign a pre-existing anonymous chat by inference. */
    suspend fun sync(scope: String) {
        check(valid())
        val remote = index.catalog()
        check(!remote.unknownDamage)
        var incomplete = remote.conflicts.isNotEmpty()
        val local = library.allRecords().associateBy { it.conversationId }
        for ((id, entry) in remote.entries) {
            check(valid())
            val old = local[id]
            if (old != null && (library.textOwner(id) != user.owner ||
                    library.owner(old)?.let { it != scope } == true)) {
                incomplete = true
                continue
            }
            val label = entry.history.first()
            val parent = library.remoteLabel(id)
            if (old != null && label == parent) {
                val revision = library.currentPublicationRevision(id)
                if (revision != null && prefs.getString("archive-ready/$id", null) == "$scope/$revision" &&
                    !prefs.contains("google-version/$id")) {
                    check(library.confirmText(id, label, revision, ::valid))
                }
                val actionKey = "google-trash/$id"
                val action = prefs.getString(actionKey, null)?.let(TrashChange::decode)
                if (action != null) {
                    check(index.changeTrash(id, action) { valid() && prefs.getString(actionKey, null) == action.encode() })
                    if (valid() && prefs.getString(actionKey, null) == action.encode())
                        check(prefs.edit().remove(actionKey).commit())
                } else if (entry.trashAt != null && library.currentPublicationRevision(id) ==
                    prefs.getString("google-version/$id", null) && entry.deleted) {
                    check(prefs.edit().putLong("trash/$id", entry.trashAt)
                        .putBoolean("retained/$id", entry.keepMedia).commit())
                } else if (!entry.deleted && entry.trashAt != null && prefs.getLong("trash/$id", 0) == entry.trashAt) {
                    check(prefs.edit().remove("trash/$id").remove("retained/$id").commit())
                }
                continue
            }
            if (entry.deleted || prefs.contains("trash/$id")) continue
            if (old != null && (parent == null || parent !in remote.ancestry(entry) ||
                    prefs.getString("google-version/$id", null) != library.currentPublicationRevision(id))) {
                // A committed index may have lost its acknowledgement. Recover only our exact revision.
                if (prefs.getString("google-writing/$id", null) == "${library.currentPublicationRevision(id)}/$label") {
                    check(index.register(id, label, ::valid))
                    remember(id, label, checkNotNull(library.currentPublicationRevision(id)))
                } else if (prefs.getString("publishing/$scope/$id", null) !=
                    "${library.currentPublicationRevision(id)}/$label") incomplete = true
                continue
            }
            val document = remote.objects[label]
            if (document == null) { incomplete = true; continue }
            val restored = archive.readForInstall(id, document)
            if (restored == null) { incomplete = true; continue }
            restored.use {
                if (!library.installArchive(id, scope, label, it, parent, ::valid, textUser = user.owner)) incomplete = true
            }
        }
        for (record in library.records()) {
            currentCoroutineContext().ensureActive()
            check(valid())
            val id = record.conversationId
            if (library.textOwner(id) != user.owner || library.owner(record)?.let { it != scope } == true ||
                remote.blocked(id) || remote.entries[id]?.deleted == true) continue
            val previous = library.remoteLabel(id)
            val head = remote.entries[id]?.history?.first()
            if (previous != head) continue // including transcripts just installed or advanced
            if (!publishTextOnly(library, prefs, archive, index, record, scope, ::valid)) incomplete = true
        }
        check(!incomplete)
    }

    private fun remember(id: String, label: String, version: String) {
        check(library.confirmText(id, label, version, ::valid))
    }
}

/** Store the conversation before attempting the media transfer. The Telegram receipt is separate. */
internal suspend fun publishTextOnly(
    library: Library,
    prefs: android.content.SharedPreferences,
    archive: TranscriptArchive,
    index: ConversationIndex,
    record: w2t.local.Record,
    scope: String,
    current: () -> Boolean
): Boolean {
    val id = record.conversationId
    val owner = library.textOwner(id) ?: return false
    val previous = library.remoteLabel(id)
    val version = library.currentPublicationRevision(id) ?: return false
    fun active() = current() && prefs.getString(GOOGLE_OWNER, null) == owner &&
        library.currentPublicationRevision(id) == version && library.remoteLabel(id) == previous
    if (!active()) return false
    if (previous != null && (prefs.getString("google-version/$id", null) == version ||
        prefs.getString("archive-ready/$id", null) == "$scope/$version")) return true
    val source = library.captureForArchive(id, record.meta.getString("hash")) ?: return false
    if (digestArchiveBytes(source.recordText.toByteArray()) != version) return false
    val label = publishArchive(archive, index, source, { it == previous }, {
        check(active() && prefs.edit().putString("google-writing/$id", "$version/$it").commit())
    }, ::active) ?: return false
    return library.confirmText(id, label, version, ::active)
}
