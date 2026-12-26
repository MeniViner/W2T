package w2t.local

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.archive.ConversationIndex
import w2t.archive.TranscriptArchive
import w2t.archive.reconcileArchive
import w2t.chat.Transcript
import w2t.archive.receipt
import w2t.cloud.BackupObject
import w2t.cloud.CloudDocuments
import w2t.cloud.CloudFile
import w2t.cloud.fullHash

/** All fixtures use private synthetic clients and an in-memory document store. */
@RunWith(AndroidJUnit4::class)
class RetentionInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val scope = "a".repeat(64)
    private var clock = 1_780_000_000_000L
    private val clients = mutableListOf<Client>()
    private inner class Client : ContextWrapper(app) {
        val root = File(app.noBackupFilesDir, "retention-${UUID.randomUUID()}").apply { mkdirs() }
        val stores = mutableSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$name".also { stores.add(it) }, mode)
        val prefs = getSharedPreferences("media-sync", 0)
        init {
            clients += this
            check(prefs.edit().putString("binding", scope).putBoolean("configured", true).commit())
        }
        fun library() = Library(this) { clock }
        fun staged(text: String = body): Snapshot {
            val dir = File(root, "staging/${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
            val transcript = File(dir, "_chat.txt").apply { writeText(text) }
            val media = File(dir, "family.jpg").apply { writeText("synthetic bytes") }
            return Snapshot(dir, "Family", "Asia/Jerusalem", true, transcript, listOf(media),
                fullHash(transcript), clock, Transcript.parse(text, "Asia/Jerusalem", true),
                paths = listOf(media.name), skipped = emptyList(), digests = listOf(fullHash(media)),
                transcriptDigest = fullHash(transcript), importBinding = scope)
        }
    }

    private val body = "12/03/2018, 14:32 - דנה: family.jpg (file attached)\n" +
        "12/03/2018, 14:33 - Alex: שלום\n12/03/2018, 14:33 - Alex: שלום\n12/03/2018, 14:35 - דנה: בסדר"
    private val docs = object : CloudDocuments {
        val store = mutableMapOf<String, ByteArray>()
        override suspend fun labels() = store.keys.toList()
        override suspend fun upload(label: String, file: File) { store.putIfAbsent(label, file.readBytes()) }
        override suspend fun download(label: String, destination: File) = destination.writeBytes(store.getValue(label))
    }

    @After fun dispose() {
        clients.forEach { client ->
            client.stores.forEach { app.deleteSharedPreferences(it) }
            client.root.deleteRecursively()
        }
    }

    @Test fun recoverTrashOnFreshInstallAndUndoAcrossClients() = runBlocking {
        val a = Client()
        val one = a.library()
        val saved = one.commitNew(a.staged())
        val id = saved.conversationId
        val archive = TranscriptArchive(docs, a.cacheDir)
        val index = ConversationIndex(docs, a.cacheDir)
        val label = requireNotNull(archive.backup(requireNotNull(one.captureForArchive(id, saved.hash))))
        assertTrue(index.register(id, label))
        assertTrue(one.publishVerified(id, saved.hash, scope, one.currentPublicationRevision(id)!!, label) { true }.committed)
        assertTrue(one.trashConversation(id, keepMedia = true))
        assertTrue(a.library().records().isEmpty())
        val move = requireNotNull(a.library().pendingTrash(scope, id))
        assertTrue(index.changeTrash(id, move) { true })
        assertTrue(one.finishTrash(scope, id, move))

        val b = Client()
        val two = b.library()
        val recovered = ConversationIndex(docs, b.cacheDir)
        assertTrue(reconcileArchive(recovered.catalog(), TranscriptArchive(docs, b.cacheDir), two, scope) { true }.isEmpty())
        assertTrue(two.records().isEmpty())
        assertEquals(id, two.retainedRecords().single().conversationId)
        assertEquals(clock + TRASH_WINDOW, two.trashExpiresAt(id))
        clock += TRASH_WINDOW - 1
        assertTrue(two.restoreTrash(id))
        val undo = requireNotNull(two.pendingTrash(scope, id))
        assertTrue(recovered.changeTrash(id, undo) { true })
        assertTrue(two.finishTrash(scope, id, undo))
        assertTrue(reconcileArchive(index.catalog(), archive, one, scope) { true }.isEmpty())
        assertEquals(saved.messages, one.open(one.records().single()).messages)
        assertEquals(saved.messages, two.open(two.records().single()).messages)
        assertTrue(one.trashConversation(id))
        clock += TRASH_WINDOW
        assertFalse(a.library().restoreTrash(id))
        assertTrue(saved.media.single().exists())
        assertTrue(one.retainedRecords().isEmpty())
    }

    @Test fun evictionHonorsReadersPinsPendingVerificationAndSharedReferences() = runBlocking {
        val a = Client()
        val library = a.library()
        val chat = library.commitNew(a.staged())
        val id = chat.conversationId
        val record = library.records().single()
        val file = chat.media.single()
        val digest = fullHash(file)
        val remote = BackupObject(CloudFile(digest, file.name, file.length(), digest), 1, clock, "media", "a".repeat(64))
        val row = MediaRow("chat/$id/0", file.name, chat.title, file, true, file.length(), clock, remote, record, 0)
        assertFalse(library.evictVerified(row))
        assertTrue(library.publishVerified(id, chat.hash, scope, library.currentPublicationRevision(id)!!,
            "d".repeat(64)) { true }.committed)
        assertFalse(library.evictVerified(row))
        check(a.prefs.edit().putString("readback/$scope/$digest", remote.receipt()).commit())
        library.acquireReader(id).use { assertFalse(a.library().evictVerified(row)) }
        assertTrue(library.pinOffline(id) { _, _ -> error("local") })
        assertFalse(a.library().evictVerified(row))
        assertTrue(library.isPinned(id))
        a.cacheDir.deleteRecursively()
        assertTrue(file.isFile)
        assertTrue(library.unpinOffline(id))
        a.prefs.edit().putBoolean("pending/$scope/$id", true).commit()
        assertFalse(library.evictVerified(row))
        a.prefs.edit().remove("pending/$scope/$id").commit()
        assertTrue(library.evictVerified(row))
        assertFalse(file.isFile)
        assertFalse(library.pinOffline(id) { _, _ -> error("offline") })
        assertFalse(library.isPinned(id))
        val fetched = File(a.cacheDir, "remote").apply { writeText("synthetic bytes") }
        assertTrue(library.pinOffline(id) { _, _ -> fetched })
        assertTrue(library.unpinOffline(id))
        library.commitNew(a.staged(body + "\n12/03/2018, 14:36 - Alex: hello"))
        assertFalse(library.evictVerified(row))
        assertEquals(digest, fullHash(file))
    }

    @Test fun sameFilenameAndTimestampCannotOverwriteConflictingBytes() {
        val a = Client()
        val library = a.library()
        val original = library.commitNew(a.staged())
        val incoming = a.staged()
        incoming.media.single().writeText("unrelated")
        val changed = incoming.copy(hash = "different-export", digests = listOf(fullHash(incoming.media.single())))
        val review = library.plan(changed) as ImportPlan.Review
        assertNull(review.candidates.single().alignment)
        assertEquals(original.digests.single(), fullHash(original.media.single()))
    }

    @Test fun reviewIsIsolatedAcrossSwitchRestartAndCancel() {
        val a = Client()
        val library = a.library()
        library.commitNew(a.staged())
        val record = library.records().single()
        val incoming = a.staged("01/01/2025, 13:22 - Dana: unrelated")
        val review = library.plan(incoming) as ImportPlan.Review
        library.rememberReview(incoming, review.candidates)
        a.prefs.edit().putString("binding", "other").commit()
        assertNull(a.library().restorePendingReview())
        assertTrue(runCatching { library.openForReading(record) }.isFailure)
        assertTrue(runCatching { library.commitNew(incoming) }.isFailure)
        a.prefs.edit().putString("binding", scope).commit()
        val restored = requireNotNull(a.library().restorePendingReview())
        assertEquals(incoming.hash, restored.first.hash)
        library.forgetReview(restored.first)
        assertNull(a.library().restorePendingReview())
        assertEquals(record.conversationId, library.records().single().conversationId)
    }

    @Test fun upgradePreservesLegacyDirectoryOwnerPendingProtectionAndDates() {
        val a = Client()
        val old = a.staged()
        val prior = old.metadata().apply {
            put("conversationId", "stable-id")
            listOf("participants", "hashes", "aliases", "archiveOccurrences", "archival", "archivalTimes")
                .forEach { remove(it) }
        }
        val root = File(a.root, "library").apply { mkdirs() }
        val dir = File(root, "legacy-folder")
        assertTrue(old.dir.renameTo(dir))
        File(dir, "record.json").writeText(prior.toString())
        val entry = "pending/$scope/legacy-folder"
        a.prefs.edit().putBoolean(entry, true).putBoolean("secure/$entry", true)
            .putString("binding", "other").putLong("retry-at/$entry", clock).commit()
        val library = a.library()
        assertTrue(library.records().isEmpty())
        a.prefs.edit().putString("binding", scope).commit()
        val record = library.records().single()
        assertEquals(scope, library.owner(record))
        assertEquals(dir.canonicalFile, record.dir)
        assertTrue(a.prefs.getBoolean("secure/pending/$scope/stable-id", false))
        assertEquals(clock, a.prefs.getLong("retry-at/pending/$scope/stable-id", 0L))
        val snapshot = library.openForReading(record)
        assertEquals(Instant.parse("2018-03-12T12:32:00Z").toEpochMilli(), snapshot.archivalTimes.single())
        assertTrue(snapshot.archivalOccurrences.isEmpty())
        assertFalse(Library.hasCurrentReceipt(a.prefs, scope, "stable-id"))
        assertEquals(4, snapshot.messages.size)
        assertEquals(old.digests.single(), fullHash(snapshot.media.single()))
    }
}
