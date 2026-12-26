package w2t.archive

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import w2t.cloud.ArchivalPreparerPort
import w2t.cloud.ArchivalSyncResult
import w2t.cloud.ArchivalTransfer
import w2t.cloud.ArchivalTransport
import w2t.cloud.BackupObject
import w2t.cloud.BoundDrive
import w2t.drive.CloudDrive
import w2t.drive.ReadbackUnavailable
import w2t.local.ArchiveStorage
import w2t.local.Library
import w2t.local.Snapshot

internal fun archiveScope(drive: CloudDrive) =
    digestArchiveBytes("${drive.account}:${drive.chatId}:${drive.marker}".toByteArray())

internal fun occurrenceStageFile(context: Context, chat: Snapshot, digest: String, name: String): File =
    occurrenceStageFile(context.cacheDir, chat, digest, name)

internal fun occurrenceStageFile(cache: File, chat: Snapshot, digest: String, name: String): File {
    val cacheRoot = File(cache, "chat-media/${chat.dir.name}").canonicalFile
    val clean = name.replace('\\', '/').substringAfterLast('/')
        .replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().trim('.', ' ')
        .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "attachment"
    val dir = File(cacheRoot, ".occurrences/$digest").canonicalFile
    require(dir.toPath().startsWith(cacheRoot.toPath()))
    return File(dir, clean).canonicalFile.also { require(it.parentFile == dir) }
}

/** One authenticated drive generation. A partial scan can expose local data but cannot authorize writes. */
internal class ArchiveCoordinator(
    private val storage: ArchiveStorage,
    private val preparer: ArchivalPreparerPort,
    private val drive: BoundDrive,
    private val mediaLock: Mutex,
    private val clock: () -> Long = System::currentTimeMillis,
    private val textStore: w2t.cloud.CloudDocuments? = null,
    private val isCurrent: () -> Boolean
) {
    constructor(context: Context, drive: BoundDrive, mediaLock: Mutex,
                textStore: w2t.cloud.CloudDocuments? = null, isCurrent: () -> Boolean) :
        this(ArchiveStorage(context), ArchivalTransfer.boundPreparer(context), drive, mediaLock, textStore = textStore, isCurrent = isCurrent)

    val scope = archiveScope(drive.drive)
    private val prefs = storage.preferences("media-sync")
    private val scratch = File(storage.noBackupFilesDir, "transcript-archive/$scope")
    private val documents = textStore ?: PublicationDocuments(
        drive.chats, drive::chatLocator,
        proof = { label -> prefs.getString("document-proof/$scope/$label", null) },
        checkpoint = { label, value ->
            check(prefs.edit().putString("document-proof/$scope/$label", value).commit())
        },
        current = isCurrent, active = ::active
    )
    private val archive = TranscriptArchive(documents, scratch)
    private val index = ConversationIndex(documents, scratch)
    private val lock = Mutex()
    private val prefix = "pending/$scope/"
    val protectUploads get() = drive.canEncrypt || prefs.getBoolean("protect/$scope", false)
    val partial get() = !prefs.getStringSet("unavailable/$scope", null).isNullOrEmpty()
    val waitUntil get() = prefs.getLong("server-until/$scope", 0L)
    private var activated = false
    var onStage: (String) -> Unit = {}
    private fun proofKey(digest: String) = "readback/$scope/$digest"
    private fun awaitingKey(digest: String) = "awaiting-readback/$scope/$digest"

    /** A remote locator is a retry target, never a receipt. A restart must verify
     * the same object or keep the source protected if the listing changed. */
    private suspend fun awaiting(digest: String): BackupObject {
        val item = drive.mediaObject(digest) ?: throw ReadbackUnavailable()
        synchronized(prefs) {
            check(active())
            val key = awaitingKey(digest)
            val pending = prefs.getString(key, null)
            val locator = item.receipt()
            if (pending == null) {
                check(prefs.edit().putString(key, locator).commit())
            } else if (pending != locator) throw ReadbackUnavailable()
        }
        return item
    }

    private suspend fun receipt(digest: String): String? {
        check(active())
        val expected = prefs.getString(proofKey(digest), null) ?: return null
        return drive.mediaObject(digest)?.receipt()?.takeIf { it == expected && active() }
    }

    /** Validate every remote occurrence using the same authenticated listing as the index.
     * A failed scan leaves the scope fenced by the marker committed before reconciliation. */
    private suspend fun reconcileMedia(
        library: Library, unavailable: MutableSet<String>, changes: android.content.SharedPreferences.Editor
    ) {
        val inventory = drive.inventory(fresh = false).filter { it.kind != "file" }.associateBy { it.file.sha256 }
        for ((digest, item) in inventory) changes.putLong("bytes/$scope/$digest", item.file.bytes)
        for (record in library.allRecords()) {
            currentCoroutineContext().ensureActive()
            check(isCurrent())
            val id = record.conversationId
            if (library.owner(record) != scope || library.remoteLabel(id) == null ||
                prefs.contains("tombstone/$scope/$id") || id in unavailable) continue
            // A changed local revision may contain new files awaiting their first upload.
            if (prefs.contains("$prefix$id") && library.pendingTrash(scope, id) == null) continue
            val missing = missingObjects(record.meta, inventory) { prefs.getString(proofKey(it), null) }
            if (missing.isNotEmpty()) {
                changes.putStringSet("missing/$scope/$id", missing)
                unavailable += id
            } else changes.remove("missing/$scope/$id")
            val published = record.meta.optJSONObject("archiveObjects") ?: continue
            for (digest in requiredObjects(record.meta) - missing) {
                changes.putString(proofKey(digest), published.getString(digest)).remove(awaitingKey(digest))
            }
        }
    }

    suspend fun attach(onReady: suspend (ArchiveCoordinator) -> Unit) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                check(isCurrent())
                val library = Library(storage)
                val firstBinding = !prefs.getBoolean("configured", false)
                // Crash or account switch halfway through install must not expose a current receipt.
                check(prefs.edit().putStringSet("unavailable/$scope", setOf("*")).commit())
                val catalog = index.catalog()
                val unavailable = reconcileArchive(catalog, archive, library, scope, resuming = { id, label ->
                    prefs.contains("$prefix$id") &&
                        prefs.getString("publishing/$scope/$id", null) == "${library.currentPublicationRevision(id)}/$label"
                }, isCurrentAccount = isCurrent).toMutableSet()
                if (catalog.unknownDamage) unavailable += "*"
                val changes = prefs.edit().remove("activating").remove("locked")
                    .remove("lock-owner").remove("archive-locked/${drive.drive.account}").putBoolean("resume", true).putString("binding", scope)
                    .putString("account-binding/${drive.drive.account}", scope).putBoolean("configured", true)
                    .putBoolean("protect/$scope", protectUploads)
                if (!catalog.unknownDamage) reconcileMedia(library, unavailable, changes)
                changes.putStringSet("unavailable/$scope", unavailable)
                currentCoroutineContext().ensureActive()
                synchronized(prefs) {
                    check(library.activateArchive(scope, firstBinding, changes, isCurrent))
                    activated = true
                }
            }
        }
        if (active()) onReady(this)
    }

    private fun active() = activated && isCurrent() && prefs.getString("binding", null) == scope
    private fun available(id: String) = !Library.archiveBlocked(prefs, scope, id)

    /** Attempts at most once per entry per pass. CloudSession owns retry timing and UI state. */
    suspend fun drain(
        onProgress: (Int, Int) -> Unit,
        attempt: suspend (String, String?, suspend () -> ArchivalSyncResult?) -> Unit
    ) {
        if (!active()) return
        val attempted = mutableSetOf<String>()
        while (active() && waitUntil <= clock()) {
            currentCoroutineContext().ensureActive()
            val entry = prefs.all.keys.firstOrNull {
                it.startsWith(prefix) && it !in attempted && available(it.removePrefix(prefix)) &&
                    prefs.getLong("retry-at/$it", 0L) <= clock()
            } ?: break
            attempted += entry
            val version = prefs.getString("attempt-version/$entry", null)
            fun currentAttempt() = active() && prefs.contains(entry) &&
                prefs.getString("attempt-version/$entry", null) == version
            attempt(entry, version) {
                withContext(Dispatchers.IO) {
                    lock.withLock {
                        val id = entry.removePrefix(prefix)
                        if (!currentAttempt() || !available(id)) return@withLock null
                        val library = Library(storage)
                        val change = library.pendingTrash(scope, id)
                        if (change != null) {
                            val applied = index.changeTrash(id, change) {
                                active() && library.pendingTrash(scope, id) == change
                            }
                            val complete = applied && active() && library.finishTrash(scope, id, change)
                            return@withLock ArchivalSyncResult(complete, !complete, false, false)
                        }
                        val record = library.records().singleOrNull { it.conversationId == id } ?: return@withLock null
                        if (library.owner(record) != scope) return@withLock null
                        if (textStore != null && record.meta.getJSONArray("media").length() > 0) {
                            check(w2t.firebase.publishTextOnly(library, prefs, archive, index, record, scope, ::currentAttempt))
                        }
                        val snapshot = library.open(record)
                        onProgress(0, snapshot.media.size)
                        if (snapshot.media.isNotEmpty()) mediaLock.withLock { drive.inventory() }
                        ArchivalTransfer.syncConversation(
                            snapshot = snapshot,
                            encrypted = prefs.getBoolean("secure/$entry", false) || protectUploads,
                            transport = transport,
                            preparer = preparer,
                            acceptsTarget = library::acceptsTarget,
                            occurrenceStageFile = { chat, digest, name -> occurrenceStageFile(storage.cacheDir, chat, digest, name) },
                            isLocalRemoved = { convId, slot -> prefs.getBoolean("local-removed/$convId/$slot", false) },
                            isRemoteRemoved = { digest -> prefs.getBoolean("removed/$scope/$digest", false) },
                            recordArchival = { convId, rev, entries ->
                                currentAttempt() && library.recordArchival(convId, rev, entries, snapshot.transcript)
                            },
                            publishVerified = { convId, rev ->
                                onStage("verify")
                                publishCommittedArchive(library, archive, index, convId, rev, scope,
                                    snapshot.transcript, ::receipt, { revision, label ->
                                        check(currentAttempt() && prefs.edit().putString("publishing/$scope/$id",
                                            "$revision/$label").commit())
                                    }, ::currentAttempt).also { result ->
                                    if (result.committed) prefs.edit().remove("publishing/$scope/$id").apply()
                                }
                            },
                            onProgress = onProgress,
                            verifyRemoteOnly = true
                        )
                    }
                }
            }
        }
    }

    val transport = object : ArchivalTransport {
        override suspend fun inventory() = mediaLock.withLock {
            check(active())
            drive.inventory(fresh = false).also { check(active()) }
        }
        override suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?) =
            mediaLock.withLock {
                check(active())
                // A previously seen object missing from this pass must not be resent.
                // checkMedia handles its missing proof alongside the remaining files.
                if (prefs.contains(awaitingKey(digest))) return@withLock
                onStage("upload")
                drive.syncMedia(source, digest, encrypted, originalMillis)
                if (receipt(digest) == null) awaiting(digest)
            }
        override suspend fun verifiedMedia(digest: String) = mediaLock.withLock { receipt(digest) != null }
        override suspend fun checkMedia(digest: String) = mediaLock.withLock {
            check(active())
            onStage("verify")
            if (receipt(digest) != null) return@withLock
            val item = awaiting(digest)
            drive.checkMedia(digest)
            check(drive.mediaObject(digest) == item)
            synchronized(prefs) {
                check(active() && prefs.getString(awaitingKey(digest), null) == item.receipt())
                check(prefs.edit().remove(awaitingKey(digest)).putString(proofKey(digest), item.receipt())
                    .putLong("bytes/$scope/$digest", item.file.bytes).commit())
            }
        }
        override suspend fun restoreMedia(digest: String, target: File) = mediaLock.withLock {
            check(active())
            drive.restoreMedia(digest, target)
            check(active())
        }
    }
}
