package w2t.local

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.archive.ConversationIndex
import w2t.archive.receipt
import w2t.cloud.*

class RetentionJourneyTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = "a".repeat(64)
    private val label = "b".repeat(64)
    private var clock = 1000L

    private fun client(): HostLibrary = HostLibrary(temp.newFolder()) { clock }.also {
        it.prefs.edit().putString("binding", scope).putBoolean("resume", true).commit()
    }
    private fun text(name: String) = temp.newFile("$name.txt").apply {
        writeText("18/03/2018, 11:00 - $name: clip.mp4 (file attached)\n18/03/2018, 11:01 - $name: $name")
    }
    private fun HostLibrary.publish(chat: Snapshot) {
        val id = chat.conversationId
        check(library.publishVerified(id, chat.hash, scope, library.currentPublicationRevision(id)!!,
            label) { true }.committed)
    }

    @Test fun legacyLimitedDeadlineIsRevivedOnlyByItsOriginalAccount() = runBlocking {
        val a = client()
        val id = a.ingest(text("Family")).conversationId
        val entry = "pending/$scope/$id"
        a.prefs.edit().putBoolean("limited/$entry", true).putLong("retry-at/$entry", Long.MAX_VALUE)
            .putLong("server-until/$scope", clock + 1000).commit()
        val other = "d".repeat(64)
        val restarted = HostLibrary(a.root)
        val prefs = restarted.prefs
        assertTrue(restarted.library.activateArchive(other, true, prefs.edit().putString("binding", other)) { true })
        assertFalse(prefs.contains("pending/$other/$id"))
        assertEquals(Long.MAX_VALUE, prefs.getLong("retry-at/$entry", 0))
        assertFalse(pendingBackup(prefs.all))
        assertTrue(restarted.library.activateArchive(scope, false, prefs.edit().putString("binding", scope)) { true })
        assertTrue(prefs.contains(entry))
        assertFalse(prefs.contains("retry-at/$entry"))
        assertFalse(pendingBackup(prefs.all, clock))
        assertTrue(pendingBackup(prefs.all, clock + 1000))
    }

    @Test fun verifiedEvictionThenReimportRepairsBytesWithoutRequeueOrRemoteDeletion() = runBlocking {
        val a = client()
        val source = text("Family")
        val video = temp.newFile("clip.mp4").apply { writeText("video") }
        val chat = a.ingest(source, video)
        a.publish(chat)
        val digest = fullHash(video)
        val remote = BackupObject(CloudFile("clip", video.name, video.length(), digest), 1L, 0L, "raw", "c".repeat(64))
        a.prefs.edit().putString("readback/$scope/$digest", remote.receipt()).commit()
        val record = a.library.records().single()
        val row = record.occurrenceRows(a.library.attachments(record), mapOf(digest to remote), true) { error("links") }.single()
        val refs = checkNotNull(a.library.references(listOf(record)))
        assertEquals(video.length(), a.library.eligibleBytes(row, record, refs))
        assertTrue(a.library.evictVerified(row))
        assertFalse(row.target.exists())
        assertEquals(0L, a.library.eligibleBytes(row, record, refs))
        val restarted = HostLibrary(a.root)
        val repaired = restarted.ingest(source, video)
        assertEquals(chat.conversationId, repaired.conversationId)
        assertEquals(digest, fullHash(repaired.media.single()))
        assertTrue(Library.hasCurrentReceipt(restarted.prefs, scope, chat.conversationId))
        assertFalse(pendingBackup(restarted.prefs.all))
        assertFalse(restarted.prefs.contains("removed/$scope/$digest"))
    }

    @Test fun openingLegacyRecordWithoutObjectProofKeepsOriginalDurable() = runBlocking {
        val a = client()
        val chat = a.ingest(text("Family"), temp.newFile("clip.mp4").apply { writeText("video") })
        a.publish(chat)
        val record = a.library.records().single()
        assertEquals(chat.media, a.library.openForReading(record).media)
        assertTrue(chat.media.single().isFile)
    }

    @Test fun playbackSharePinAndAnotherChatPreventEvictionEvenAfterRestart() = runBlocking {
        val a = client()
        val video = temp.newFile("clip.mp4").apply { writeText("video") }
        val chat = a.ingest(text("Family"), video)
        a.publish(chat)
        val id = chat.conversationId
        val digest = fullHash(video)
        val remote = BackupObject(CloudFile("clip", video.name, video.length(), digest), 1L, 0L, "raw", "c".repeat(64))
        a.prefs.edit().putString("readback/$scope/$digest", remote.receipt()).commit()
        val record = a.library.records().single()
        val row = record.occurrenceRows(a.library.attachments(record), mapOf(digest to remote), true) { error("links") }.single()
        assertTrue(a.library.disposable(record))
        a.library.acquireReader(id).use { assertFalse(a.library.evictVerified(row)) }
        val pending = File(a.root, "share-$scope.pending").apply { writeText("pending") }
        assertFalse(a.library.evictVerified(row))
        assertTrue(pending.delete())
        assertTrue(a.library.pinOffline(id) { _, _ -> error("already local") })
        val restarted = HostLibrary(a.root)
        assertTrue(restarted.library.isPinned(id))
        assertFalse(restarted.library.evictVerified(row))
        assertTrue(restarted.library.unpinOffline(id))
        val second = restarted.ingest(text("Weekend"), video)
        assertFalse(restarted.library.evictVerified(row))
        assertTrue(restarted.library.trashConversation(second.conversationId))
        assertFalse(restarted.library.evictVerified(row))
        assertTrue(restarted.library.restoreTrash(second.conversationId))
        assertEquals(digest, fullHash(row.target))
        assertEquals(digest, fullHash(second.media.single()))
    }

    @Test fun staleDeleteAfterUndoCannotHideChatAndReimportCannotUndoTrash() = runBlocking {
        val a = client()
        val file = text("Family")
        val chat = a.ingest(file)
        val id = chat.conversationId
        a.publish(chat)
        assertTrue(a.library.trashConversation(id, keepMedia = true))
        val move = a.library.pendingTrash(scope, id)!!
        assertTrue(a.library.finishTrash(scope, id, move))
        val staged = a.stage(file)
        assertEquals(ImportPlan.Trashed, a.library.plan(staged))
        assertEquals(id, a.library.retainedRecords().single().conversationId)
        clock += TRASH_WINDOW - 1
        assertTrue(a.library.restoreTrash(id))
        assertTrue(a.library.finishTrash(scope, id, a.library.pendingTrash(scope, id)!!))
        val restarted = HostLibrary(a.root) { clock }.library
        val stale = ConversationIndex.Entry(id, listOf(label), true, 2, move.at, true)
        assertFalse(restarted.reconcileTrash(scope, stale) { true })
        assertEquals(id, restarted.records().single().conversationId)
        assertTrue(restarted.plan(staged) is ImportPlan.Identical)
        assertTrue(restarted.trashConversation(id))
        clock += TRASH_WINDOW
        assertFalse(restarted.restoreTrash(id))
        assertTrue(chat.transcript.isFile)
    }
}
