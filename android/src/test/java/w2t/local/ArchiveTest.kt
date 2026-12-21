package w2t.local

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.save.TimestampPrecision

// The archival object is identified by the prepared bytes, never by the original import digest,
// and the timestamp bridge keeps the transcript precision instead of inventing seconds.
class ArchiveTest {
    private val temp = Files.createTempDirectory("w2t-archive-test").toFile()
    private val media = File(temp, "a.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @After fun clean() { temp.deleteRecursively() }

    private fun snapshot(
        time: String = "31/12/2024, 18:42", epoch: Long? = 1_735_000_000_000L,
        path: String = "Media/a.jpg", digests: List<String> = listOf("a".repeat(64)),
        archival: List<String> = emptyList(), archivalTimes: List<Long> = emptyList(),
        positions: List<Int> = emptyList()
    ) = Snapshot(
        dir = temp, title = "Dana", zone = "Asia/Jerusalem", dayFirst = true,
        transcript = File(temp, "_chat.txt"), media = listOf(media), hash = "h", created = 1L,
        messages = listOf(ChatMessage("Dana", "$path (file attached)", time, epoch, path)),
        paths = listOf(path), skipped = emptyList(), digests = digests, conversationId = "c1",
        aliases = listOf("Dana"), archival = archival, archivalTimes = archivalTimes,
        positions = positions
    )

    @Test fun archivalIdentityFallsBackToTheSourceUntilPreparation() {
        val staged = snapshot()
        assertEquals("a".repeat(64), staged.sourceDigest(0))
        assertEquals(staged.sourceDigest(0), staged.archivalDigest(0))
        assertEquals(listOf(staged.sourceDigest(0)), staged.acceptableDigests(0))

        val prepared = "b".repeat(64)
        val done = snapshot(archival = listOf(prepared), archivalTimes = listOf(1_700_000_000_000L))
        assertEquals(staged.sourceDigest(0), done.sourceDigest(0))
        assertEquals(prepared, done.archivalDigest(0))
        assertEquals(listOf(staged.sourceDigest(0), prepared), done.acceptableDigests(0))
    }

    @Test fun requestKeepsTheMatchedMessageInstantAndSourcePrecision() {
        val second = snapshot(time = "31/12/2024, 18:42:07").archivalRequest(0)
        assertEquals(1_735_000_000_000L, second.messageMillis)
        assertEquals(TimestampPrecision.SECOND, second.precision)
        assertEquals("Asia/Jerusalem", second.zone)
        assertEquals("a.jpg", second.name)
        assertEquals("a".repeat(64), second.sourceDigest)

        val minute = snapshot(time = "31/12/2024, 18:42").archivalRequest(0)
        assertEquals(TimestampPrecision.MINUTE, minute.precision)

        val undated = snapshot(time = "", epoch = null).archivalRequest(0)
        assertNull(undated.messageMillis)
        assertEquals(TimestampPrecision.UNKNOWN, undated.precision)
    }

    @Test fun downloadUsesTheArchivalInstantAndFallsBackToTheMessage() {
        val capture = 1_700_000_000_000L
        val archived = snapshot(time = "31/12/2024, 18:42", epoch = 1_735_000_000_000L,
            archivalTimes = listOf(capture))
        assertEquals(capture, archived.downloadItems().single().date)

        val fallback = snapshot(time = "31/12/2024, 18:42", epoch = 1_735_000_000_000L)
        assertEquals(1_735_000_000_000L, fallback.downloadItems().single().date)

        val unknown = snapshot(time = "", epoch = null)
        assertNull(unknown.downloadItems().single().date)
    }

    @Test fun exportedNameComesFromTheOriginalPathAndSlotSurvivesAMerge() {
        val merged = snapshot(path = "Media/sub/a.jpg", positions = listOf(4))
        assertEquals("a.jpg", merged.exportName(0))
        assertEquals(4, merged.archivalRequest(0).position)
        assertTrue(merged.messageFor(0)?.attachment == "Media/sub/a.jpg")
    }
}
