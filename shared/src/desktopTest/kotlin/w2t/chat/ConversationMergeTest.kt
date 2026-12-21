package w2t.chat

import org.junit.Assert.*
import org.junit.Test

// Decision rules for repeat imports: identical, extended, older, shorter, repeated
// occurrences, equal timestamps, attachment fills and ambiguous boundaries.
class ConversationMergeTest {
    private fun msg(sender: String?, text: String, time: String = "31/12/2024, 18:42", attachment: String? = null) =
        ChatMessage(sender, text, time, 1_735_000_000_000L, attachment)

    private fun texts(result: MergeResult) = result.entries.map { it.message.text }

    @Test fun identicalSequenceMergesWithoutDuplicates() {
        val rows = listOf(msg("Dana", "a"), msg("Me", "b"), msg("Dana", "c"))
        val merged = Transcript.merge(rows, rows)!!
        assertEquals(rows, merged.entries.map { it.message })
        assertEquals(3, merged.overlap)
        assertEquals(0, merged.incomingOnly)
        assertEquals(0, merged.previousOnly)
    }

    @Test fun extendedExportAppendsOnlyTheNewSuffix() {
        val old = listOf(msg("Dana", "a"), msg("Me", "b"), msg("Dana", "c"))
        val new = old + listOf(msg("Me", "d"), msg("Dana", "e"))
        val merged = Transcript.merge(old, new)!!
        assertEquals(listOf("a", "b", "c", "d", "e"), texts(merged))
        assertEquals(3, merged.overlap)
        assertEquals(2, merged.incomingOnly)
        assertEquals(0, merged.previousOnly)
    }

    @Test fun olderExportPrependsMissingHistory() {
        val old = listOf(msg("Dana", "a"), msg("Me", "b"), msg("Dana", "c"))
        val incoming = listOf(msg("Me", "0"), msg("Dana", "-1")) + old
        val merged = Transcript.merge(old, incoming)!!
        assertEquals(listOf("0", "-1", "a", "b", "c"), texts(merged))
        assertEquals(3, merged.overlap)
        assertEquals(2, merged.incomingOnly)
        assertEquals(0, merged.previousOnly)
    }

    @Test fun shorterExportNeverDeletesExistingMessages() {
        val old = listOf(msg("Dana", "a"), msg("Me", "b"), msg("Dana", "c"), msg("Me", "d"))
        val merged = Transcript.merge(old, old.take(2))!!
        assertEquals(listOf("a", "b", "c", "d"), texts(merged))
        assertEquals(2, merged.overlap)
        assertEquals(2, merged.previousOnly)
        assertEquals(0, merged.incomingOnly)
    }

    @Test fun repeatedIdenticalOccurrencesKeepMultiplicity() {
        // Specification example: A, OK, OK, B plus OK, OK, B, C merges to A, OK, OK, B, C.
        val a = msg("Dana", "A"); val ok = msg("Me", "OK"); val b = msg("Dana", "B"); val c = msg("Me", "C")
        val merged = Transcript.merge(listOf(a, ok, ok, b), listOf(ok, ok, b, c))!!
        assertEquals(listOf("A", "OK", "OK", "B", "C"), texts(merged))
        assertEquals(3, merged.overlap)
    }

    @Test fun equalTimestampsPreserveSourceOrder() {
        val sameTime = "31/12/2024, 08:15"
        val old = listOf(msg("Dana", "one", sameTime), msg("Me", "two", sameTime), msg("Dana", "three", sameTime))
        val incoming = old + msg("Me", "four", sameTime)
        val merged = Transcript.merge(old, incoming)!!
        assertEquals(listOf("one", "two", "three", "four"), texts(merged))
    }

    @Test fun laterAttachmentFillsExistingMessage() {
        val without = msg("Dana", "<Media omitted>")
        val with = msg("Dana", "photo.jpg (file attached)", attachment = "photo.jpg")
        val tail = listOf(msg("Me", "x"), msg("Dana", "y"))
        val merged = Transcript.merge(listOf(without) + tail, listOf(with) + tail)!!
        assertEquals(3, merged.overlap)
        assertEquals(1, merged.attachmentFills)
        assertEquals("photo.jpg", merged.entries[0].message.attachment)
        assertTrue(merged.entries[0].fromIncoming)
    }

    @Test fun conflictingAttachmentsBetweenMatchedMessagesNeedReview() {
        val a = msg("Dana", "a.jpg (file attached)", attachment = "a.jpg")
        val b = msg("Dana", "b.jpg (file attached)", attachment = "b.jpg")
        val tail = listOf(msg("Me", "x"), msg("Dana", "y"), msg("Me", "z"))
        assertNull(Transcript.merge(listOf(a) + tail, listOf(b) + tail))
    }

    @Test fun periodicBoundaryIsAmbiguousAndNeedsReview() {
        val ok = msg("Me", "OK")
        // The new message could sit after the second or the fifth OK: placement is unknowable.
        assertNull(Transcript.merge(List(5) { ok }, listOf(ok, ok, ok, msg("Dana", "new"))))
        // A new message before an exact-length repeated run has only one possible placement.
        val prepended = Transcript.merge(listOf(ok, ok, ok), listOf(msg("Dana", "new"), ok, ok, ok))!!
        assertEquals(listOf("new", "OK", "OK", "OK"), texts(prepended))
    }

    @Test fun unrelatedSequencesDoNotMerge() {
        val a = (1..4).map { msg("Dana", "a$it") }
        val b = (1..4).map { msg("Other", "b$it") }
        assertNull(Transcript.merge(a, b))
    }

    @Test fun holeBetweenAnchorsIsFilledInOrder() {
        val rows = listOf(msg("Dana", "a"), msg("Me", "b"), msg("Dana", "c"), msg("Me", "d"))
        val incoming = listOf(rows[0], msg("Dana", "x"), rows[2], rows[3])
        // The gap has no anchor: x and b cannot be ordered reliably.
        assertNull(Transcript.merge(rows, incoming))
        val anchored = listOf(rows[0], rows[1], msg("Dana", "x"), rows[2], rows[3])
        val merged = Transcript.merge(rows, anchored)!!
        assertEquals(listOf("a", "b", "x", "c", "d"), texts(merged))
    }

    @Test fun blocksMirrorParserBoundaries() {
        val text = "junk before first header\r\n" +
            "[31/12/2024, 08:15] Dana: first\r\ncontinued line\r\n" +
            "31/12/2024, 08:16 - Me: second\n" +
            "not a header\n"
        val blocks = Transcript.messageBlocks(text)
        assertEquals(2, blocks.size)
        assertEquals("[31/12/2024, 08:15] Dana: first", blocks[0][0])
        assertEquals("continued line", blocks[0][1])
        assertEquals(2, blocks[1].size)
    }

    @Test fun mergedBlocksReparseToMergedMessages() {
        val oldText = "31/12/2024, 08:15 - Dana: A.jpg (file attached)\n" +
            "31/12/2024, 08:16 - Me: OK\n" +
            "31/12/2024, 08:17 - Dana: OK\n" +
            "31/12/2024, 08:18 - Me: B"
        val newText = "31/12/2024, 08:16 - Me: OK\n" +
            "31/12/2024, 08:17 - Dana: OK\n" +
            "31/12/2024, 08:18 - Me: B\n" +
            "31/12/2024, 08:19 - Dana: C"
        val old = Transcript.parse(oldText, "UTC", true)
        val incoming = Transcript.parse(newText, "UTC", true)
        val merged = Transcript.merge(old, incoming)!!
        val blocks = Transcript.messageBlocks(oldText) + Transcript.messageBlocks(newText)
        val oldBlocks = Transcript.messageBlocks(oldText)
        val newBlocks = Transcript.messageBlocks(newText)
        val joined = merged.entries.joinToString("\n") { entry ->
            val block = if (entry.fromIncoming) newBlocks[entry.incomingIndex!!] else oldBlocks[entry.previousIndex!!]
            block.joinToString("\n")
        }
        assertEquals(8, blocks.size) // 4 blocks on each side
        val reparsed = Transcript.parse(joined, "UTC", true)
        assertEquals(merged.entries.map { it.message }, reparsed)
    }
}
