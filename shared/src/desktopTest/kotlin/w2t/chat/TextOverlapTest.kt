package w2t.chat

import org.junit.Assert.*
import org.junit.Test

class TextOverlapTest {
    private fun row(text: String, time: Long = 1L) = ChatMessage("Dana", text, "08:0$time", time, null)

    @Test fun duplicateMultiplicityAndCrossedAnchorsAreNotGuessed() {
        val a = row("a")
        val b = row("b")
        assertNull(textOverlap(listOf(a, a, b), listOf(a, b), true))
        assertNull(textOverlap(listOf(a, b), listOf(b, a), true))
        assertEquals(3, textOverlap(listOf(a, a, b), listOf(a, a, b), true)?.overlap)
    }

    @Test fun sameTotalsParticipantsAndDatesAloneAreInsufficient() {
        val a = listOf(row("one"), row("two", 2))
        val b = listOf(row("three"), row("four", 2))
        assertNull(textOverlap(a, b, true))
        assertNull(textOverlap(a, a + row("three", 3), false))
        assertNull(textOverlap(a, a + row("photo").copy(attachment = "photo.jpg"), true))
    }

    @Test fun equivalentPhoneFormattingPreservesOriginalBlocks() {
        val old = listOf(row("שלום").copy(sender = "+1 202-555-0147"))
        val fresh = listOf(old.single().copy(sender = "+12025550147", time = "8:01 AM"))
        assertTrue(sameTextParticipants(setOf("+1 202-555-0147"), setOf("+12025550147")))
        assertFalse(sameTextParticipants(setOf("+1 202-555-0147"), setOf("+12025550146")))
        val entry = requireNotNull(textOverlap(old, fresh, true)).entries.single()
        assertFalse(entry.fromIncoming)
        assertEquals(old.single(), entry.message)
    }

    @Test fun countsDistinctSendersIncludingTheOwner() {
        assertFalse(isGroupChat(listOf("Dana", "Dana", "", "Noa")))
        assertFalse(isGroupChat(listOf("+1 202-555-0147", "+12025550147", "Noa")))
        assertTrue(isGroupChat(listOf("Dana", "Noa", "Me")))
    }

    @Test fun ambiguousBlankWithinTheSameMinuteIsNotReplaced() {
        val old = listOf(row("a"), row(""), row("b"))
        assertNull(textOverlap(old, listOf(row("a"), row("x"), row("b")), true))
    }

    @Test fun gapsRespectChronologyAndKeepBothSources() {
        val a = row("a")
        val b = row("b", 4)
        val old = listOf(a, row("old", 3), b)
        val fresh = listOf(a, row("new", 2), b)
        val result = requireNotNull(textOverlap(old, fresh, true))
        assertEquals(listOf("a", "new", "old", "b"), result.entries.map { it.message.text })
        assertEquals(2, result.overlap)
        assertEquals(1, result.incomingOnly)
    }
}
