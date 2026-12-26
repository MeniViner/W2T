package w2t.local

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.*
import w2t.local.ui.GroupPosition
import w2t.local.ui.ReaderIndex
import w2t.local.ui.extractBodyText

class ReaderIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val zone = ZoneId.of("Asia/Jerusalem")
    private fun message(time: Long, text: String = "Hello") = ChatMessage("דנה", text, "12:30", time, null)

    @Test fun visualPagingPreservesTheOccurrenceAcrossVideosAndPhotos() = runBlocking {
        val items = listOf("a.jpg", "audio.opus", "b.mp4", "a.jpg").mapIndexed { row, name ->
            message(1000L + row).copy(attachment = name)
        }
        val rows = ReaderIndex.read(items).prepare(ChatFilter(), zone, mapOf(0 to 0, 1 to 1, 2 to 2, 3 to 0)) { true }
        assertEquals(listOf(0, 2, 3), rows.photos)
    }

    @Test fun largePagedThreadReadsMetadataOnceThenSearchesInSourceOrder() = runBlocking {
        val file = folder.newFile()
        file.bufferedWriter().use { out ->
            repeat(16_384) { row ->
                val sender = if (row % 5 == 0) "דנה" else "S${row % 19}"
                val body = when (row % 3) {
                    0 -> "<attached: A.jpg>"
                    1 -> "V.opus (file attached)"
                    else -> "hello 😀 $row"
                }
                out.appendLine("0${row % 8 + 1}/05/2024, 13:09 - $sender: $body")
            }
        }
        val pages = pageMessages(file, zone.id, true, folder.newFolder())
        val reference = Transcript.parse(file.readText(), zone.id, true)
        val links = Transcript.match(reference, listOf("A.jpg", "V.opus")).linked
        var baselineReads = 0
        val baseline = object : AbstractList<ChatMessage>() {
            override val size = reference.size
            override fun get(index: Int): ChatMessage {
                baselineReads++
                return reference[index]
            }
        }
        var reads = 0
        var previous = -1
        val monitored = object : AbstractList<ChatMessage>() {
            override val size = pages.size
            override fun get(index: Int): ChatMessage {
                check(index > previous)
                previous = index
                reads++
                return pages[index]
            }
        }
        val index = ReaderIndex.read(monitored)
        assertEquals(16384, reads)
        assertTrue(index.metadata.all { it.text.isEmpty() && it.time.isEmpty() })
        var filterReads = reads
        for (sort in ChatSort.entries) {
            val filter = ChatFilter(LocalDate.of(2024, 5, 2), LocalDate.of(2024, 5, 6),
                senders = setOf("דנה", "S2"), types = setOf(MediaKind.VOICE, MediaKind.PHOTO), sort = sort)
            val initial = reads
            val rows = index.prepare(filter, zone, links) { true }
            filterReads += reads - initial
            assertEquals(filter.apply(baseline, zone.id).visible, rows.visible)
            assertEquals(rows.visible.filter { links[it] == 0 }, rows.photos)
            assertEquals(latestVisiblePosition(rows.visible, reference), rows.latest)
            previous = -1
            val before = reads
            val found = rows.matches(monitored, " דנה ")
            assertEquals(rows.visible.size, reads - before)
            assertEquals(rows.visible.indices.filter { reference[rows.visible[it]].sender == "דנה" }, found)
        }
        println("Logical message lookups, 16,384 rows across five sort/filter combinations: RC1=$baselineReads RC2=$filterReads")
        assertEquals(pages.size, filterReads)
        assertTrue(baselineReads > filterReads * 5)
        val reset = index.prepare(ChatFilter(), zone, links) { true }
        previous = -1
        assertEquals(listOf(16_382), reset.matches(monitored, "HELLO 😀 16382"))
    }

    @Test fun equalOccurrencesAndAppendedHistoryKeepTheirScrollAnchor() = runBlocking {
        val same = message(10)
        val old = ReaderIndex.read(listOf(same, same, message(20)))
        val new = ReaderIndex.read(listOf(message(1), same, same, message(20), message(30)))
        assertEquals(1, new.relocated(old, 0))
        assertEquals(2, new.relocated(old, 1))
        assertNull(new.relocated(old, 20))
        val rows = new.prepare(ChatFilter(sort = ChatSort.NEWEST), zone, emptyMap()) { true }
        assertEquals(0, rows.latest)
        assertEquals(3, readerAnchor(rows.visible, new.relocated(old, 1), rows.latest))
    }

    @Test fun groupsRequireContiguousRowsSameSenderShortGapAndLocalDay() = runBlocking {
        val midnight = LocalDate.of(2026, 1, 2).atStartOfDay(zone).toInstant().toEpochMilli()
        val messages = listOf(-1, 0, 1, 2, 500_000, 500_001, 500_002).map { message(midnight + it) }
        val result = ReaderIndex.read(messages).prepare(ChatFilter(), zone, emptyMap()) { it != 5 }
        assertEquals(mapOf(LocalDate.of(2026, 1, 1) to 0, LocalDate.of(2026, 1, 2) to 1), result.days)
        assertEquals(listOf(GroupPosition.SINGLE, GroupPosition.FIRST, GroupPosition.MIDDLE,
            GroupPosition.LAST, GroupPosition.SINGLE, GroupPosition.SINGLE), result.groups)
    }

    @Test fun captionsAndUnrelatedTokensSurviveMissingFiles() {
        val caption = "שלום, click https://example.test/ab?! 😃\nA.opus (something else)\n<attached: B.gif>"
        for (token in listOf("<attached: A.opus>", "A.opus (הקובץ מצורף)", "A.opus (file attached)")) {
            val row = message(1, "$token\n$caption").copy(attachment = "A.opus")
            assertEquals(caption, extractBodyText(row, null))
            assertEquals(caption, extractBodyText(row, File("A.opus")))
            assertEquals(caption, extractBodyText(row.copy(text = "$caption\n$token"), null))
        }
    }

    @Test fun elapsedTimeHasNoNegativeOrWrappedMinutes() {
        assertEquals("0:00", audioClock(-1))
        assertEquals("0:09", audioClock(9_900))
        assertEquals("60:01", audioClock(3_601_001))
    }
}
