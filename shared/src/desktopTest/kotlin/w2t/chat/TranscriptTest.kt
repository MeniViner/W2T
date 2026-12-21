package w2t.chat

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

// Synthetic characterizations of ChatStamp ad5ad651 tests, plus conservative W2T overlap rules.
class TranscriptTest {
    private fun parse(s: String) = Transcript.parse(s, "UTC", true)
    private fun event(s: String) = parse("31/12/2024, 18:42 - Dana: $s").single()
    private val sample = "\u200f31/12/2024, 18:42 - \u200fמשה לוי: <attached: \u200eIMG-ABC.JPG>\r\n" +
        "[01/01/2025, 09:15:02] Dana: Album note\nVID-01.mp4 (file attached)\n" +
        "02/01/2025, 10:00 - System message without media"

    @Test fun goldenAndroidAndIos() {
        val messages = parse(sample)
        assertEquals(3, messages.size)
        assertEquals("משה לוי", messages[0].sender)
        assertEquals("IMG-ABC.JPG", messages[0].attachment)
        assertEquals("VID-01.mp4", messages[1].attachment)
        assertEquals("Album note\nVID-01.mp4 (file attached)", messages[1].text)
        assertEquals(Instant.parse("2025-01-01T09:15:02Z").toEpochMilli(), messages[1].epochMillis)
        assertNull(messages.last().sender)
    }

    @Test fun preserveRepeatedMessagesAndBlankLines() {
        val line = "01/01/25, 01:05 - A: 😄\n\nsecond"
        val messages = parse("$line\n$line\n")
        assertEquals(2, messages.size)
        assertEquals(messages.first(), messages.last())
        assertEquals("😄\n\nsecond", messages.first().text)
    }

    @Test fun twelveHourAndAmbiguousDates() {
        val s = "03/05/2024, 6:42\u202fPM - Sender: Hi"
        assertEquals(Instant.parse("2024-05-03T18:42:00Z").toEpochMilli(), parse(s).single().epochMillis)
        assertEquals(Instant.parse("2024-03-05T18:42:00Z").toEpochMilli(),
            Transcript.parse(s, "UTC", false).single().epochMillis)
    }

    @Test fun dstGapAndOverlapNeverInventInstants() {
        val rows = Transcript.parse("10/03/2024, 02:15 - S: gap\n03/11/2024, 01:15 - S: fold", "America/New_York", true)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.epochMillis == null })
        assertNull(parse("31/02/2024, 12:00 - S: invalid").single().epochMillis)
    }

    @Test fun messageBlocksKeepInternalBlankLinesButNotTheFinalNewline() {
        val text = "31/12/2024, 18:42 - Dana: first\n\ncontinued\n31/12/2024, 18:43 - Me: second\n"
        val blocks = Transcript.messageBlocks(text)
        assertEquals(2, blocks.size)
        assertEquals(listOf("31/12/2024, 18:42 - Dana: first", "", "continued"), blocks[0])
        assertEquals(listOf("31/12/2024, 18:43 - Me: second"), blocks[1])
    }

    @Test fun streamingBlockReaderMatchesTheWholeTextReader() {
        val texts = listOf(
            "31/12/2024, 18:42 - Dana: first\n",
            "31/12/2024, 18:42 - Dana: first\n\n",
            "31/12/2024, 18:42 - Dana: first\nbody\n31/12/2024, 18:43 - Me: second"
        )
        for (text in texts) {
            val whole = Transcript.messageBlocks(text)
            val streamed = java.io.BufferedReader(java.io.StringReader(text)).use { reader ->
                val cursor = Transcript.BlockReader(reader.lineSequence().iterator())
                buildList { while (true) add(cursor.next() ?: break) }
            }
            assertEquals(text, whole, streamed)
        }
    }

    @Test fun matchExplicitOnly() {
        assertNull(event("did you see IMG-001.jpg?").attachment)
        assertNull(event("IMG-001.jpg").attachment)
        assertNull(event("image omitted").attachment)
        assertNull(event("<attached: ../path.jpg>").attachment)
        assertEquals("img.jpg", event("img.jpg (file attached)").attachment)
    }

    @Test fun duplicateBasenameIsAmbiguous() {
        val message = event("<attached: img.jpg>")
        val links = Transcript.match(listOf(message, message), listOf("X/IMG.JPG", "Y/img.jpg", "other.jpg"))
        assertEquals(setOf(0, 1), links.ambiguous)
        assertTrue(links.linked.isEmpty())
        assertEquals(setOf(2), links.unlinked)
    }

    @Test fun reusedFileKeepsSeparateMessageOccurrences() {
        val m = event("<attached: img.jpg>")
        val links = Transcript.match(listOf(m,m,event("<attached: other.jpg>")),listOf("X/IMG.JPG"))
        assertEquals(mapOf(0 to 0, 1 to 0), links.linked)
        assertEquals(setOf(2), links.missing)
    }

    @Test fun identicalAndExtendedTranscript() {
        val old = parse(sample)
        assertEquals(emptyList<ChatMessage>(), Transcript.newTail(old, old))
        val extra = listOf(event("new"), event("new"))
        assertEquals(extra, Transcript.newTail(old, old + extra))
        assertNull(Transcript.newTail(old, listOf(event("unrelated"))))
    }

    @Test fun repeatingBoundaryNeedsReview() {
        val repeated = List(5) { event("OK") }
        assertNull(Transcript.newTail(repeated, repeated.take(3) + event("new")))
    }

    @Test fun selectionIsCalendarBased() {
        val rows = parse(sample)
        val filtered = ChatFilter(from = LocalDate.of(2025,1,1), senders = setOf("Dana")).apply(rows, "UTC", setOf(0,1))
        assertEquals(listOf(1), filtered.visible)
        assertEquals(1, filtered.hiddenSelected)
        assertEquals(1, filtered.visibleSelected)
    }

    @Test fun explicitPathResolvesAcrossDuplicateBasenames() {
        val links = Transcript.match(listOf(event("B/photo.jpg (מצורף קובץ)")),
            listOf("a/photo.jpg", "b/photo.jpg"))
        assertEquals(mapOf(0 to 1), links.linked)
        assertEquals(setOf(0), links.unlinked)
    }

    @Test fun excludedUnsupportedAndMultipleReferencesRemainSeparate() {
        val rows = listOf(event("A.jpg (הקובץ מצורף)"), event("<attached: B.exe>"),
            event("<attached: C.jpg>\n<attached: D.jpg>"))
        val matched = Transcript.match(rows, listOf("C.jpg","D.jpg"), listOf("A.jpg"))
        assertEquals(setOf(0), matched.excluded)
        assertEquals(setOf(1), matched.unsupported)
        assertEquals(setOf(2), matched.ambiguous)
        assertTrue(matched.linked.isEmpty())
    }

    @Test fun senderAndTypeOrderingRetainOriginalIndices() {
        val rows = parse(sample).reversed()
        val all = rows.indices.toList()
        assertEquals(all.sortedBy { rows[it].sender.orEmpty().lowercase() },
            ChatFilter(sort = ChatSort.SENDER).apply(rows,"UTC").visible)
        assertEquals(all.sortedBy { rows[it].attachment?.let(::mediaKind)?.ordinal ?: Int.MAX_VALUE },
            ChatFilter(sort = ChatSort.TYPE).apply(rows,"UTC").visible)
    }

    @Test fun filtersKeepTheCheckpointAfterResetAndEarlierRetry() {
        val rows = parse(sample)
        val memory = FilterMemory().recorded(rows, "UTC").recorded(rows.take(1), "UTC")
        val day = LocalDate.of(2025,1,2)
        assertEquals(day, memory.preset(DatePreset.LAST_EXPORT, day).from)
        val cleared = memory.preset(DatePreset.RESET,day)
        assertNull(cleared.from)
        assertEquals(day, cleared.lastExportDay)
        assertEquals(day.minusDays(6), cleared.preset(DatePreset.WEEK,day).from)
        assertEquals(listOf(1,0), ChatFilter(types = setOf(MediaKind.PHOTO, MediaKind.VIDEO),
            sort = ChatSort.NEWEST).apply(rows,"UTC").visible)
    }

    @Test fun ambiguousRepeatedBoundaryInsideOldTranscriptNeedsReview() {
        val old = parse(sample)
        assertNull(Transcript.newTail(old + event("other") + old, old + event("more")))
    }
}
