package w2t.local

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.Transcript
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile
import w2t.cloud.fullHash

/** Cross the persisted C -> D -> F boundaries without a device, a Telegram account or an external handoff. */
class Rc2IntegratedGalleryTest {
    @get:Rule val folder = TemporaryFolder()
    private val zone = "Asia/Jerusalem"
    private fun at(local: String) = LocalDateTime.parse(local).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    private val march = at("2018-03-12T14:32")
    private val august = at("2018-08-12T00:03")
    private val capture = at("2018-02-02T10:12")
    private val source = "d".repeat(64)
    private val mar = "a".repeat(64)
    private val aug = "b".repeat(64)
    private val feb = "c".repeat(64)

    private fun family(id: String = "one", revision: String = "v1", prefix: String = "", suffix: String = ""): Snapshot {
        val dir = File(folder.root, "library/$id").apply { mkdirs() }
        val transcript = File(dir, "$revision.txt")
        val content = prefix + listOf(
            "12/03/2018, 14:32 - Dana: <attached: memory.jpg>",
            "12/03/2018, 14:32 - Dana: <attached: old.jpg>",
            "12/03/2018, 14:32 - Dana: <attached: missing.jpg>",
            "12/08/2018, 00:03 - דנה: <attached: memory.jpg>\nחופשה באוגוסט",
            "12/08/2018, 00:03 - Dana: repeated",
            "12/08/2018, 00:03 - Dana: repeated"
        ).joinToString("\n") + suffix
        transcript.writeText(content)
        val rows = pageMessages(transcript, zone, true, File(dir, ".w2t-pages"))
        val shift = rows.size - 6
        fun choice(row: Int, slot: Int, digest: String, timestamp: Long) =
            ArchivalOccurrence(messageKey(rows[shift + row]), slot, if (slot == 0) source else feb, digest, timestamp,
                if (slot == 0) "MESSAGE" else "CAPTURE", "MINUTE", zone, timestamp,
                if (slot == 0) "CORRECTED" else "PRESERVED", true, null, 1, bytes = 21L)
        val names = listOf("memory.jpg", "old.jpg", "unlinked.mp4")
        return Snapshot(dir, "משפחה", zone, true, transcript, names.map { File(dir, it) },
            fullHash(transcript), 1L, rows, paths = names, skipped = emptyList(),
            digests = listOf(source, feb, "e".repeat(64)), archival = listOf(mar, feb, ""),
            archivalTimes = listOf(march, capture, 0L), archivalOrigins = listOf("MESSAGE","CAPTURE",""),
            archivalOccurrences = listOf(choice(0, 0, mar, march), choice(1, 1, feb, capture),
                choice(3, 0, aug, august)))
    }

    private fun record(chat: Snapshot) = Record(chat.dir, chat.metadata())
    private fun gallery(chat: Snapshot): List<FileSection> {
        val inventory = listOf(mar, aug, feb).mapIndexed { i, digest ->
            BackupObject(CloudFile(digest, "same-name.jpg", 21, digest), i.toLong() + 1, 0, "raw")
        }.associateBy { it.file.sha256 }
        return record(chat).occurrenceRows(chat.media.mapIndexed { i, file -> i to file }, inventory, true) {
            error("Persisted links should cover every message")
        }.visibleFiles("", Group.ALL, Location.ALL, Ordering.NEWEST, FileProtection.ALL)
            .filter { it.group in setOf(Group.PICTURES, Group.VIDEOS) }.gallerySections(false)
    }

    @Test fun recoveredGallerySearchAndJournalConvergeOnOnlyAugust() = runBlocking {
        val chat = family()
        val sections = gallery(chat)
        assertEquals(listOf("2018-08-12", "2018-03-12", "2018-02-02").map(LocalDate::parse) + listOf(null),
            sections.map { it.date })
        assertEquals(listOf(3, 0, 1, null), sections.map { it.rows.single().message })
        assertTrue(sections.all { !it.rows.single().local })
        assertEquals(setOf(2), chat.links.missing)
        val augustRow = sections.first().rows.single()
        assertEquals(aug, augustRow.backup!!.file.sha256)
        val index = ConversationSearch()
        val hit = index.find(listOf(record(chat)), "חופשה באוגוסט").hits.getValue(chat.conversationId)
        assertEquals(augustRow.itemIn(chat).message, hit.row)
        val plan = SharePlan(listOf(augustRow.referenceIn(chat)))
        val stored = ByteArrayOutputStream()
        DataOutputStream(stored).use { plan.write(it) }
        val restored = DataInputStream(stored.toByteArray().inputStream()).use { SharePlan.read(it) }
        val emitted = mutableListOf<Pair<String, Long?>>()
        restored.prepare(SHARE_RESERVE + 21L, {}) { ref ->
            assertEquals(hit.revision, ref.revision)
            val item = ref.itemIn(chat)
            assertEquals(3, item.message)
            val date = chat.resolvedOccurrenceDate(item.attachment, checkNotNull(item.message))
            emitted += checkNotNull(chat.archivalTarget(item.attachment, item.message)).digest to date
        }
        assertEquals(listOf(aug to august), emitted)
        assertTrue(chat.media.none(File::exists))
    }

    @Test fun revisionChangeMustInvalidateSelectedAndPreviewIdsEvenWhenRowAndFilenameMatch() {
        val first = family()
        val old = gallery(first).first().rows.single()
        val selected = setOf(old.id)
        // Appending a text-only update changes the accepted revision while keeping media slots stable.
        val nextVersion = family(revision = "v2", suffix = "\n01/09/2018, 12:00 - Dana: New history")
        assertThrows(IllegalStateException::class.java) { old.referenceIn(first).itemIn(nextVersion) }
        // MediaLibrary derives its live selection and preview by looking up saved IDs in the latest list.
        val refreshed = gallery(nextVersion).flatMap { it.rows }
        assertTrue("A saved gallery ID must not authorize a different revision", refreshed.none { it.id in selected })
    }

    @Test fun insertedHistoryRealignsSearchAndSourceAndRejectsPriorReferences() = runBlocking {
        val initial = family()
        val index = ConversationSearch()
        index.remember(initial)
        val oldRow = gallery(initial).first().rows.single()
        val oldRef = oldRow.referenceIn(initial)
        val merged = family(revision = "v2", prefix = "01/02/2018, 13:00 - Dana: old history\n")
        val restored = index.find(listOf(record(merged)), "באוגוסט").hits.getValue(merged.conversationId)
        assertEquals(4, restored.row)
        assertEquals(gallery(merged).first().rows.single().itemIn(merged).message, restored.row)
        assertThrows(IllegalStateException::class.java) { oldRef.itemIn(merged) }
        assertThrows(IllegalStateException::class.java) { oldRow.itemIn(merged) }
        val another = family(id = "other")
        assertThrows(IllegalStateException::class.java) { oldRef.itemIn(another) }
        assertNotEquals(oldRow.id, gallery(another).first().rows.single().id)
        assertEquals(2, merged.messages.count { it.text == "repeated" })
    }

    @Test fun accountChangeInsideColdScanCannotPublishOldHitsOrRepopulateCache() = runBlocking {
        val first = family()
        val other = family(id = "other")
        var swap = true
        lateinit var search: ConversationSearch
        search = ConversationSearch {
            if (swap) {
                swap = false
                search.clear()
            }
        }
        val interrupted = runCatching { search.find(listOf(record(first)), "באוגוסט") }
        assertTrue(interrupted.exceptionOrNull() is CancellationException)
        assertEquals(0, search.retainedBytes)
        assertEquals(setOf("other"), search.find(listOf(record(other)), "באוגוסט").hits.keys)
        search.retain(emptySet())
        assertEquals(0, search.retainedBytes)
    }

    @Test fun sameTitleAcrossFoldersAndLargeSelectionsKeepSnapshotOrderAcrossRestart() = runBlocking {
        val left = family()
        val right = family(id = "right")
        val chats = listOf(left, right).associateBy { it.conversationId }
        val candidates = listOf(gallery(left).first().rows.single().referenceIn(left),
            gallery(right)[1].rows.single().referenceIn(right))
        val selection = List(501) { candidates[it % 2] }
        val output = mutableListOf<Pair<String, Int?>>()
        var plan = SharePlan(selection)
        var batches = 0
        while (true) {
            batches++
            plan.prepare(SHARE_RESERVE + 2_100L, {}) { ref ->
                output += ref.chat to ref.itemIn(chats.getValue(ref.chat)).message
            }
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { plan.copy(offered = true).write(it) }
            val resumed = DataInputStream(bytes.toByteArray().inputStream()).use { SharePlan.read(it) }
            assertTrue(resumed.offered)
            if (!resumed.hasNext) break
            plan = resumed.next()
        }
        assertEquals(6, batches)
        assertEquals(List(501) { if (it % 2 == 0) "one" to 3 else "right" to 0 }, output)
    }
}
