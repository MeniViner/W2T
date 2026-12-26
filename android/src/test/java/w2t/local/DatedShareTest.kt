package w2t.local

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.Instant
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile

class DatedShareTest {
    private val march = Instant.parse("2018-03-12T12:32:00Z").toEpochMilli()
    private val august = Instant.parse("2018-08-18T14:12:00Z").toEpochMilli()
    private val source = "a".repeat(64)
    private val corrected = "b".repeat(64)
    private val zone = "Asia/Jerusalem"
    private fun photo(time: String, epoch: Long) =
        ChatMessage("Dana", "photo.jpg (file attached)", time, epoch, "photo.jpg")

    @Test fun prependedMarchDoesNotInheritThePreviouslyFirstAugustCopyAfterRestore() {
        val dir = File("library/family")
        val later = photo("18/08/2018, 17:12", august)
        val old = Snapshot(dir, "Family", zone, true, File(dir, "old.txt"), listOf(File(dir, "photo.jpg")),
            "r1", 1L, listOf(later), paths = listOf("photo.jpg"), skipped = emptyList(),
            digests = listOf(source), archival = listOf(corrected), archivalTimes = listOf(august),
            archivalOrigins = listOf("MESSAGE"), archivalOccurrences = listOf(
                ArchivalOccurrence(messageKey(later), 0, source, corrected, august, "MESSAGE", "MINUTE",
                    zone, august, "CORRECTED", true, null, 3, bytes = 84L)
            ))
        val merged = old.copy(hash = "r2", messages = listOf(photo("12/03/2018, 14:32", march), later))
        val restored = Record(dir, JSONObject(merged.metadata().toString()))
        val remote = BackupObject(CloudFile(corrected, "photo.jpg", 84, corrected), 7L, 0, "raw")
        val rows = restored.occurrenceRows(listOf(0 to old.media.single()), mapOf(corrected to remote), true) {
            error("Restored file links missing")
        }
        assertEquals(listOf(march, august), rows.map { it.date })
        assertEquals(listOf(null, remote), rows.map { it.backup })
        val newest = rows.visibleFiles("photo", Group.GALLERY, Location.ALL, Ordering.NEWEST, FileProtection.ALL)
        val selection = restart(SharePlan(newest.map { it.referenceIn(merged) }))
        assertEquals(listOf(1, 0), selection.batch.map { it.itemIn(merged).message })
        assertEquals(listOf(1), rows.visibleFiles("photo", Group.GALLERY, Location.BACKED,
            Ordering.OLDEST, FileProtection.ALL).map { it.message })
    }

    private fun restart(plan: SharePlan): SharePlan {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(plan::write)
        return DataInputStream(bytes.toByteArray().inputStream()).use { SharePlan.read(it) }
    }

    @Test fun pauseOnLastFileDoesNotReportCompletionAndRetryOnlyPreparesItem101() = runBlocking {
        val plan = SharePlan(List(101) { ShareRef("family", "v1", 0, it, 17L) })
        val delivered = mutableListOf<Int?>()
        plan.prepare(Long.MAX_VALUE, {}) { delivered.add(it.row) }
        assertEquals((0 until 100).toList(), delivered)
        val last = restart(plan.copy(offered = true)).next()
        val progress = mutableListOf<Int>()
        val paused = launch { last.prepare(Long.MAX_VALUE, progress::add) { cancel() } }
        paused.join()
        assertTrue(paused.isCancelled)
        assertTrue(progress.isEmpty())
        val retry = restart(last)
        val failure = runCatching {
            retry.prepare(SHARE_RESERVE + 16L, progress::add) { delivered.add(it.row) }
        }
        assertTrue(failure.exceptionOrNull() is ShareSpaceException)
        retry.prepare(SHARE_RESERVE + 17L, progress::add) { delivered.add(it.row) }
        assertEquals(listOf(101), progress)
        assertEquals((0..100).toList(), delivered)
    }
}
