package w2t.local

import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage

class ReaderLogicTest {
    private fun msg(time: Long?) = ChatMessage("Dana", "שלום", "t", time, null)
    private val messages = listOf(msg(100), msg(300), msg(200), msg(null), msg(300))

    @Test fun latestPositionFollowsSortOrderNotListEnd() {
        // SOURCE / OLDEST order: latest is not the last visible row.
        assertEquals(1, latestVisiblePosition(listOf(0, 1, 2, 3), messages))
        // NEWEST order: latest is first.
        assertEquals(0, latestVisiblePosition(listOf(1, 2, 0), messages))
        // SENDER / TYPE style regrouping: latest is wherever it landed.
        assertEquals(2, latestVisiblePosition(listOf(2, 0, 4), messages))
        // Equal timestamps resolve to the later source row; undated never wins.
        assertEquals(1, latestVisiblePosition(listOf(1, 4, 3), messages))
    }

    @Test fun latestPositionHandlesEmptyAndFilteredLists() {
        assertEquals(-1, latestVisiblePosition(emptyList(), messages))
        assertEquals(0, latestVisiblePosition(listOf(3), messages))
        assertFalse(shouldShowReturnToLatest(-1, 0, 5))
        assertFalse(shouldShowReturnToLatest(4, -1, -1))
    }

    @Test fun returnToLatestShowsOnlyWhenLatestIsOutOfWindow() {
        assertFalse(shouldShowReturnToLatest(9, 5, 9))
        assertFalse(shouldShowReturnToLatest(9, 5, 8))
        assertTrue(shouldShowReturnToLatest(9, 0, 5))
        // NEWEST order puts latest at the top; scrolling down reveals the FAB.
        assertTrue(shouldShowReturnToLatest(0, 4, 9))
        assertFalse(shouldShowReturnToLatest(0, 0, 5))
    }

    @Test fun togglingVisibleSelectionPreservesHiddenSelections() {
        val selected = setOf(1, 7, 9)
        // Select all visible keeps hidden rows 7 and 9.
        assertEquals(setOf(1, 2, 3, 7, 9), toggleVisibleSelection(selected, listOf(1, 2, 3)))
        // Clearing visible rows keeps hidden rows too.
        assertEquals(setOf(7, 9), toggleVisibleSelection(setOf(1, 2, 3, 7, 9), listOf(1, 2, 3)))
        // Empty visible list is a no-op, never a clear-all.
        assertEquals(selected, toggleVisibleSelection(selected, emptyList()))
    }

    @Test fun mediaTapTogglesWhileSelectingAndOpensOtherwise() {
        assertEquals(MediaTap.TOGGLE_SELECTION, mediaTap(selecting = true))
        assertEquals(MediaTap.OPEN, mediaTap(selecting = false))
    }

    @Test fun sharingKeepsOneItemPerAttachmentOccurrence() {
        val linked = mapOf(2 to 7, 5 to 7, 6 to 8)
        val items = shareOccurrences(setOf(6, 2, 5, 9), linked)
        assertEquals(listOf(2, 5, 6), items.map { it.message })
        assertEquals(listOf(7, 7, 8), items.map { it.attachment })
        assertTrue(shareOccurrences(emptySet(), linked).isEmpty())
    }
}
