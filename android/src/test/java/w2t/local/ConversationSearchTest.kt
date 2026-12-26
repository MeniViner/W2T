package w2t.local

import com.drdisagree.teledrive.R
import java.io.File
import kotlin.system.measureNanoTime
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationSearchTest {
    @get:Rule val folder = TemporaryFolder()

    private fun make(id: String, body: String, title: String = "Family", revision: String = "first"): Record {
        val dir = File(folder.root, "library/$id").apply { mkdirs() }
        val source = File(dir, "$revision.txt").apply { writeText(body) }
        return Record(dir, org.json.JSONObject().put("conversationId", id).put("title", title)
            .put("transcript", source.name).put("hash", revision).put("dayFirst", true)
            .put("created", 1L).put("zone", "Asia/Jerusalem"))
    }

    private fun history(count: Int) = (0 until count).joinToString("\n") { i ->
        "12/03/2018, 14:32 - Dana: Hello $i" + if (i == 13) "\nחופשה בים" else ""
    }

    private fun snapshot(record: Record): Snapshot {
        val source = File(record.dir, record.meta.getString("transcript"))
        val messages = pageMessages(source, record.zone(), true, File(record.dir, ".w2t-pages"))
        return Snapshot(record.dir, record.title, record.zone(), true, source, emptyList(),
            record.meta.getString("hash"), record.created, messages, paths = emptyList(),
            skipped = emptyList(), conversationId = record.conversationId)
    }

    @Test fun coldAndWarmQueriesReuseTheActualParsedTextAndSenders() = runBlocking {
        val record = make("a", history(1900))
        var opens = 0
        val index = ConversationSearch { opens++ }
        val records = listOf(record)
        assertEquals(13, index.find(records, "חופשה בים").hits.getValue("a").row)
        assertEquals(1899, index.find(records, "hEllo 1899").hits.getValue("a").row)
        assertEquals(0, index.find(records, "dana").hits.getValue("a").row)
        assertNull(index.find(records, "Family").hits.getValue("a").row)
        assertEquals(1, opens)
        index.clear()
        assertEquals(0, index.retainedBytes)
        index.remember(snapshot(record))
        assertEquals(13, index.find(records, "חופשה").hits.getValue("a").row)
        assertEquals(1, opens)
    }

    @Test fun changedRevisionRenameUndoAndAccountChangeInvalidateResults() = runBlocking {
        var opens = 0
        val index = ConversationSearch { opens++ }
        val first = make("same", history(30))
        assertEquals(13, index.find(listOf(first), "חופשה").hits.getValue("same").row)
        val merged = make("same", "12/03/2018, 14:31 - Alex: extra\n" + history(30), "New name", "revision2")
        assertEquals(14, index.find(listOf(merged), "חופשה").hits.getValue("same").row)
        assertTrue(index.find(listOf(merged), "Family").hits.isEmpty())
        index.retain(emptySet())
        assertEquals(0, index.retainedBytes)
        assertEquals(0, index.find(listOf(merged), "extra").hits.getValue("same").row)
        index.clear()
        val second = make("another", history(2))
        assertTrue(index.find(listOf(second), "extra").hits.isEmpty())
        assertEquals(4, opens)
        second.dir.deleteRecursively()
        assertTrue(index.find(listOf(second), "hello").incomplete)
    }

    @Test fun cancellationStopsAfterTheFirstOpenAndDoesNotPublishPartialRows() = runBlocking {
        val many = List(32) { make("cancel-$it", history(50)) }
        var opens = 0
        val gate = CompletableDeferred<Unit>()
        val child = launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            val index = ConversationSearch { opens++; owner.cancel(); gate.complete(Unit) }
            try { index.find(many, "not here"); fail("Cancellation swallowed") }
            finally { assertEquals(0, index.retainedBytes) }
        }
        child.start()
        gate.await()
        child.join()
        assertEquals(1, opens)
        assertTrue(child.isCancelled)
    }

    @Test fun tinyBudgetPreservesExactResultsForOversizedConversations() = runBlocking {
        val long = make("long", history(2400))
        val index = ConversationSearch(64)
        assertEquals(2399, index.find(listOf(long), "Hello 2399").hits.getValue("long").row)
        assertTrue(index.retainedBytes <= 64)
        assertFalse(File(long.dir, ".w2t-pages").exists())
    }

    @Test fun omissionsCannotBeCountedAsLostCloudObjects() = runBlocking {
        val record = make("mixed", "12/03/2018, 14:32 - Dana: <Media omitted>\n" +
            "12/03/2018, 14:32 - Dana: family.jpg (file attached)\n12/03/2018, 14:32 - Dana: OK")
        val summary = coverage(snapshot(record), record, emptySet())
        assertEquals(2, summary.omissions)
        assertEquals(0, summary.objects)
        assertEquals(0, summary.missingCount)
    }

    @Test fun duplicateNamesAndSkippedFilesAreSeparateFromMissingCloudReceipts() = runBlocking {
        val record = make("partial", "12/03/2018, 14:32 - Dana: family.jpg (file attached)\n" +
            "12/03/2018, 14:32 - Dana: two.jpg (file attached)\n12/03/2018, 14:32 - Dana: other.xyz (file attached)")
        val paths = listOf("one/family.jpg", "two/family.jpg", "unlinked.jpg")
        val digests = listOf("a".repeat(64), "b".repeat(64), "c".repeat(64))
        val chat = snapshot(record).copy(media = paths.map { File(record.dir, it) },
            paths = paths, skipped = listOf("two.jpg"), digests = digests)
        val summary = coverage(chat, Record(record.dir, chat.metadata()), setOf(digests.last()))
        assertEquals(1, summary.ambiguous)
        assertEquals(1, summary.excluded)
        assertEquals(1, summary.unsupported)
        assertEquals(1, summary.unlinked)
        assertEquals(0, summary.omissions)
        assertEquals(3, summary.objects)
        assertEquals(1, summary.missingCount)
        assertEquals(listOf("unlinked.jpg"), summary.missingNames)
    }

    @Test fun retryBelongsOnlyToExceptionsAndNetworkWaitHasNoRepeatAction() {
        assertEquals(BackupRemedy.NONE, backupRemedy(R.string.backup_ready, true, false))
        assertEquals(BackupRemedy.NONE, backupRemedy(R.string.st_synced, false, false))
        assertEquals(BackupRemedy.NONE, backupRemedy(R.string.backup_waiting, true, true))
        assertEquals(BackupRemedy.ACCOUNT, backupRemedy(R.string.backup_waiting, false, false))
        assertEquals(BackupRemedy.RETRY_CHAT, backupRemedy(R.string.rc2_readback_limited, true, false))
        assertEquals(BackupRemedy.RETRY_CHAT, backupRemedy(R.string.chat_upload_failed, true, false))
        assertEquals(BackupRemedy.RECHECK_ARCHIVE, backupRemedy(R.string.cloud_drive_recovery_partial, true, false))
    }

    @Test fun repeatedSearchCostAcrossManyConversations() = runBlocking {
        val many = List(60) { make("chat-$it", history(300)) }
        val edits = listOf("nonesuch", "nonesuch1", "nonesuch12")
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        var baselineOpens = 0
        val before = used()
        // RC1's open-and-scan path rebuilt the transcript pages and attachment links
        // on every text miss. Count successful source opens, excluding page reads.
        val original = measureNanoTime {
            for (edit in edits) for (record in many) {
                val chat = snapshot(record)
                baselineOpens++
                assertFalse(chat.messages.any { it.text.contains(edit, true) })
            }
        }
        val originalDelta = used() - before
        var opens = 0
        val index = ConversationSearch { opens++ }
        val start = used()
        val cold = measureNanoTime { assertTrue(index.find(many, edits.first()).hits.isEmpty()) }
        val first = opens
        val warm = measureNanoTime {
            for (edit in edits.drop(1)) assertTrue(index.find(many, edit).hits.isEmpty())
        }
        val newDelta = used() - start
        println("Synthetic JVM search / 60 x 300 rows / 3 edits / baseline replay ns=$original opens=$baselineOpens heapDelta=$originalDelta / cold ns=$cold opens=$first / warm ns=$warm opens=${opens-first} / retainedPackedBytes=${index.retainedBytes} heapDelta=$newDelta")
        assertEquals(180, baselineOpens)
        assertEquals(60, first)
        assertEquals(0, opens - first)
        assertTrue(index.retainedBytes in 1..8 * 1024 * 1024)
    }
}
