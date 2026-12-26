package w2t.local

import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.fullHash
import w2t.save.Mp4Timestamps
import w2t.save.ArchiveTimestampPolicy
import w2t.save.MediaTimestamps
import w2t.save.TimestampOrigin
import java.time.ZoneId

/** Set W2T_TEST_KIT to the unchanged synthetic For-testers directory. */
class OrbitKitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun importUpdateRepeatAndReopen() = runBlocking {
        val path = System.getenv("W2T_TEST_KIT")
        assumeNotNull(path)
        val inputs = listOf("Comet.txt", "Orbit.zip", "Orbit-update.zip").map { File(path, it) }
        val hashes = listOf("6d7e341c24e92f6f562470c2f109bc45a989805b0ba9c390777f9a2bb780f173",
            "084a39754161fc17791f68eecb871f852f77de50d241fb623f0a7e15715c30fe",
            "1527c1d16e60608f30aa4a0f2176eaa5a8c7319973bc5a9a219f4991e9008687")
        assertEquals(hashes, inputs.map(::fullHash))
        val root = temp.newFolder()
        val client = HostLibrary(root)
        val ids = mutableMapOf<String, String>()
        val totals = listOf(0, 1, 2, 2, 1).map { index ->
            val chat = client.ingest(inputs[index])
            assertEquals(chat.conversationId, ids.getOrPut(chat.title) { chat.conversationId })
            client.library.records().sumOf { client.library.open(it).messages.size }
        }
        assertEquals(listOf(6, 18, 19, 19, 19), totals)
        val lib = HostLibrary(root).library
        val records = lib.records()
        assertEquals(2, records.size)
        val comet = lib.open(records.single { it.title == "Comet" })
        assertTrue(comet.media.isEmpty())
        assertTrue(comet.messages[1].text.contains("\nLook for PAPER COMET"))
        assertEquals(2, comet.messages.count { it.text == "עוד סיבוב" })
        val record = records.single { it.title == "Orbit" }
        val chat = lib.open(record)
        assertEquals(ids["Orbit"], chat.conversationId)
        assertEquals(13, chat.messages.size)
        assertEquals(2, chat.messages.count { it.text == "Echo!" })
        assertEquals(1, chat.messages.count { it.text.contains("BLUE RETURN") })
        assertEquals(1, chat.messages.count { it.text.contains("פנס ירח") })
        assertEquals(1, chat.messages.count { it.text.contains("ORBIT LANTERN") })
        assertEquals(setOf(9), chat.links.missing)
        assertEquals(4, chat.transferTargets().size)
        assertEquals(4, chat.media.size)
        assertEquals(1, coverage(chat, record, emptySet()).omissions)
        val rows = record.occurrenceRows(lib.attachments(record), emptyMap(), true) { error("missing links") }
        val gallery = rows.filtered("", Group.GALLERY, Location.ALL, Ordering.OLDEST)
        assertEquals(listOf(Group.PICTURES, Group.PICTURES, Group.VIDEOS), gallery.map { it.group })
        assertEquals(listOf(2, 3, 8), gallery.map { it.messageIndex(chat) })
        val march = Instant.parse("2018-03-18T12:32:00Z").toEpochMilli()
        assertEquals(march, gallery[0].date)
        // These pinned synthetic inputs have zero or one original timestamp. Android
        // instrumentation separately reopens the prepared file using ExifInterface.
        val now = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli()
        val dates = gallery.take(2).map { row ->
            val bytes = row.target.readBytes().toString(Charsets.ISO_8859_1)
            val raw = Regex("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}").find(bytes)?.value
            val offset = Regex("[+-][0-9]{2}:[0-9]{2}").find(bytes)?.value
            val capture = MediaTimestamps.exifDate(ZoneId.of(chat.zone), now, raw, offset, null, null)
            val request = chat.archivalRequest(row.position, row.messageIndex(chat))
            ArchiveTimestampPolicy.select(capture.instant?.toEpochMilli(), capture.offsetPresent,
                request.messageMillis, request.precision, request.zone, now)
        }
        assertEquals(listOf(TimestampOrigin.MESSAGE, TimestampOrigin.CAPTURE), dates.map { it.origin })
        assertTrue(dates[1].offsetPresent)
        assertEquals(listOf(march, Instant.parse("2018-02-18T07:16:00Z").toEpochMilli()), dates.map { it.epochMillis })
        val movie = gallery.last().target.copyTo(temp.newFile(), overwrite = true)
        assertNull(Mp4Timestamps.readCreation(movie))
        val target = Instant.ofEpochMilli(gallery.last().date)
        assertEquals(Instant.parse("2018-03-18T12:37:00Z"), target)
        Mp4Timestamps.rewrite(movie, target)
        assertEquals(target, Mp4Timestamps.readCreation(movie))
        assertEquals(hashes, inputs.map(::fullHash))
    }
}
