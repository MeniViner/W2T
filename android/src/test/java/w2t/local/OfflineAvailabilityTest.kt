package w2t.local

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.ChatMessage
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile

class OfflineAvailabilityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun coldPinRequiresRemoteAndScratchBytesBeforeResolving() {
        val cold = PinFile(0, null, File(folder.root, "movie.mp4"), null, listOf("d"), 70_000_000)
        val needed = pinSpace(listOf(cold, cold))
        assertEquals(280_000_000L, needed)
        assertFalse(canStore(20_000_000L, needed))
        assertTrue(canStore(310_000_000L, needed))
        assertFalse(canStore(310_000_000L, pinSpace(listOf(cold.copy(bytes = -1)))))
        assertEquals(Long.MAX_VALUE, pinSpace(listOf(cold.copy(bytes = Long.MAX_VALUE))))
        val warm = folder.newFile().apply { writeText("warm") }
        assertEquals(4L, pinSpace(listOf(cold.copy(existing = warm))))
        assertEquals(0L, pinSpace(listOf(cold.copy(target = warm))))
    }

    @Test fun processDeathReleasesTheWorkerLeaseWhileRetainingIncompleteProgress() {
        val stamp = PinStatus(3, 6, 30_000).encode()
        activePins.add("test-worker")
        try {
            val current = PinStatus.read(stamp, "test-worker")
            assertTrue(current.active)
            assertFalse(current.incomplete)
        } finally { activePins.remove("test-worker") }
        val restarted = PinStatus.read(stamp, "test-worker")
        assertTrue(restarted.incomplete)
        assertFalse(restarted.active)
        assertEquals(3, restarted.done)
        assertEquals(6, restarted.total)
        assertFalse(PinStatus.read(null, null).incomplete)
    }

    private val source = java.security.MessageDigest.getInstance("SHA-256").digest("one".toByteArray()).joinToString("") { "%02x".format(it) }
    private val march = java.security.MessageDigest.getInstance("SHA-256").digest("mar".toByteArray()).joinToString("") { "%02x".format(it) }
    private val august = "c".repeat(64)

    private fun snapshot(): Snapshot {
        val file = File(folder.root, "family.jpg").apply { writeText("one") }
        val messages = listOf("12/03/2018", "12/08/2018", "12/08/2018").mapIndexed { index, day ->
            ChatMessage("Dana", "family.jpg (file attached)", "$day, 14:32", if (index == 0) 100L else 200L, file.name)
        }
        val outcomes = listOf(march, august).mapIndexed { i, digest ->
            ArchivalOccurrence(messageKey(messages[i]), 0, source, digest,
                if (i == 0) 100 else 200, "MESSAGE", "MINUTE", "Asia/Jerusalem", null,
                "CORRECTED", true, null, 1, true, 1234, 640, 480, 23)
        }
        return Snapshot(folder.root, "Family", "Asia/Jerusalem", true, File(folder.root, "a.txt"),
            listOf(file), "rev1", 1L, messages, paths = listOf(file.name), skipped = emptyList(),
            digests = listOf(source), archival = listOf(march), archivalTimes = listOf(100),
            archivalOccurrences = outcomes, conversationId = "family")
    }

    @Test fun oneSourceThreeOccurrencesTwoDatesOnePhysicalLocalFile() {
        val snapshot = snapshot()
        val record = Record(snapshot.dir, snapshot.metadata())
        val inventory = listOf(march, august).mapIndexed { index, digest ->
            BackupObject(CloudFile(digest, "family.jpg", 23, digest), index + 1L, 0, "raw")
        }
        val rows = record.occurrenceRows(listOf(0 to snapshot.media.first()), inventory.associateBy { it.file.sha256 }, true) {
            error("new record must not parse the transcript")
        }
        assertEquals(listOf(100L, 200L, 200L), rows.map { it.date })
        assertEquals(listOf(0, 1, 2), rows.map { it.messageIndex(snapshot) })
        assertEquals(3, rows.distinctBy { it.id }.size)
        assertEquals(listOf(march, august, august), rows.map { it.backup!!.file.sha256 })
        assertEquals(640, rows.last().decision!!.width)
        assertEquals(1234L, rows.last().decision!!.durationMs)
        assertTrue(runCatching { rows.last().messageIndex(snapshot.copy(hash = "rev2")) }.isFailure)
        val catalog = MediaCatalog(rows, inventory + inventory.first())
        assertTrue(rows.all { it.local })
        snapshot.media.single().writeText("mar")
        val partial = record.occurrenceRows(listOf(0 to snapshot.media.single()), emptyMap(), true) { error("links") }
        assertEquals(listOf(true, false, false), partial.map { it.local })
        assertEquals(3L, catalog.localBytes)
        assertEquals(46L, catalog.backedBytes)
        assertEquals(0L, catalog.reclaimableBytes)
        assertFalse(MediaReferences(listOf(record)).exclusive("family", 0, listOf(source, march), march))
    }

    @Test fun sharedBytesAndPendingRowsAreNeverCountedTwiceForReclaim() {
        val chat = snapshot().copy(archivalOccurrences = emptyList())
        val record = Record(chat.dir, chat.metadata())
        val other = Record(folder.root, chat.copy(conversationId = "other").metadata())
        assertTrue(MediaReferences(listOf(record)).exclusive("family", 0, listOf(source, march), march))
        assertFalse(MediaReferences(listOf(record, other)).exclusive("family", 0, listOf(source, march), march))
        val row = MediaRow("one", "family.jpg", "", chat.media.single(), true, 3, 0, reclaimableBytes = 3)
        val blocked = row.copy(id = "two", target = folder.newFile(), reclaimableBytes = 0)
        assertEquals(3L, MediaCatalog(listOf(row, row, blocked), null).reclaimableBytes)
    }

    @Test fun cacheAndStagingAccountingDoesNotDoubleCountVisibleFilesOrAliases() {
        val nested = folder.newFolder("tdlib")
        val file = File(nested, "already-counted.mp4").apply { writeText("video") }
        File(nested, "preview").writeText("sixsix")
        File(folder.root, "stage").writeText("two")
        assertEquals(9L, extraBytes(listOf(folder.root, nested), listOf(file)))
    }

    @Test fun collectionIsReferenceScopedRecheckedAndCrashRecoverable() {
        val day = 1_500_000_000_000L
        val a = RetentionReference("a", 2, setOf(march, "preview"), day, false, false, setOf("a.jpg"))
        val b = RetentionReference("b", 1, setOf(march), null, false, false, setOf("a.jpg"))
        var data = CollectionInventory("account", "old", true, listOf(a, b))
        val limit = day + TRASH_WINDOW
        assertTrue(data.dryRun(limit - 1).isEmpty())
        assertEquals(setOf("preview"), data.dryRun(limit))
        assertEquals(RemovalImpact(2, 3, 1, false), data.inspect(march, limit))
        for (protected in listOf(a.copy(keep = true), a.copy(active = true)))
            assertTrue(data.copy(references = listOf(protected)).dryRun(limit).isEmpty())
        var removes = 0
        val store = object : CollectionStore {
            override fun inventory() = data
            override fun removeIfUnchanged(scope: String, generation: String, digest: String): Boolean {
                if (generation != "fresh" || data.generation != generation || data.scope != scope) return false
                removes++
                data = data.copy(references = data.references.map { it.copy(objects = it.objects - digest) })
                error("interrupted after removal")
            }
        }
        val pending = CollectionIntent("account", march)
        assertFalse(pending.resume(store, limit))
        data = data.copy(references = listOf(a))
        assertFalse(pending.resume(store, limit))
        data = data.copy(generation = "fresh", complete = false)
        assertFalse(pending.resume(store, limit))
        data = data.copy(complete = true)
        assertFalse(CollectionIntent("other", march).resume(store, limit))
        assertTrue(runCatching { pending.resume(store, limit) }.isFailure)
        assertTrue(pending.resume(store, limit))
        assertEquals(1, removes)
        assertEquals(setOf("preview"), data.dryRun(limit))
    }
}
