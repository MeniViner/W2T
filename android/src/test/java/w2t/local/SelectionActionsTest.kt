package w2t.local

import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage

class SelectionActionsTest {
    private val messages = listOf(
        ChatMessage("A", "OK", "14:32", 0, null),
        ChatMessage("A", "OK", "14:32", 0, null),
        ChatMessage("B", "PTT.opus", "14:33", 0, "PTT.opus"),
        ChatMessage("C", "שלום", "14:34", 0, null)
    )

    @Test fun initialPositionUsesExactOccurrenceThenLatestIfFilteredOut() {
        assertEquals(1, readerAnchor(listOf(9, 2, 4), 2, 0))
        assertEquals(2, readerAnchor(listOf(1, 2, 3), null, 2))
        assertEquals(0, readerAnchor(listOf(9, 2, 4), 7, 0))
    }

    @Test fun textSelectionKeepsSourceOrderAndRepeatsWithoutVoiceTokens() {
        val rows = setOf(3, 2, 1, 0)
        assertEquals("OK\nOK\nשלום\n", selectedText(rows, messages, mapOf(2 to 0), false))
        assertEquals("14:32 A OK\n14:34 C שלום\n", selectedText(setOf(3, 0), messages, emptyMap(), true))
    }

    @Test fun rejectStaleOrOversizeTextWithoutTruncation() {
        assertNull(selectedText(setOf(7), messages, emptyMap(), true))
        assertNull(selectedText(setOf(0), listOf(messages[0].copy(text = "א".repeat(60_000))), emptyMap(), false))
    }
}
