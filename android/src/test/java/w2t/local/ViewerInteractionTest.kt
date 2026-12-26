package w2t.local

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.local.ui.*

class ViewerInteractionTest {
    @Test fun bothDirectionsDismissOnlyAfterSlopAndSignificantTravelOrFling() {
        assertNull(dragAxis(2f, -3f, 8f))
        assertNull(dragAxis(12f, 12f, 8f))
        for (sign in listOf(-1f, 1f)) {
            val axis = dragAxis(4f, sign * 15f, 8f)
            assertEquals(DragAxis.VERTICAL, axis)
            assertEquals(ViewerMotion.RETURN, finishDrag(axis, sign * 40f, 20f, false))
            assertEquals(ViewerMotion.RETURN, finishDrag(axis, sign * 40f, -sign * 2000f, false))
            assertEquals(ViewerMotion.RETURN, finishDrag(axis, sign * 4f, sign * 2000f, false))
            assertEquals(ViewerMotion.DISMISS, finishDrag(axis, sign * 48f, sign * 1800f, true))
            assertEquals(ViewerMotion.DISMISS, finishDrag(axis, sign * 125f, 0f, false))
        }
    }

    @Test fun horizontalPagingMirrorsAndNeverDismisses() {
        val axis = dragAxis(-20f, 3f, 8f)
        assertEquals(DragAxis.HORIZONTAL, axis)
        assertEquals(ViewerMotion.PREVIOUS, finishDrag(axis, -150f, -2500f, true))
        assertEquals(ViewerMotion.NEXT, finishDrag(axis, -150f, -2500f, false))
        assertEquals(ViewerMotion.PREVIOUS, finishDrag(axis, 150f, 0f, false))
        assertEquals(ViewerMotion.NEXT, finishDrag(axis, 150f, 0f, true))
        assertEquals(ViewerMotion.RETURN, finishDrag(axis, 30f, 2500f, true))
    }

    @Test fun menuThenOneCloseEvenIfGestureAndBackCoincide() {
        val actions = ViewerActions()
        var closed = 0
        actions.expanded = true
        actions.back { closed++ }
        assertFalse(actions.expanded)
        assertEquals(0, closed)
        repeat(3) { actions.back { closed++ } }
        assertTrue(actions.closed)
        assertEquals(1, closed)
    }

    @Test fun captionsAreKeptOnceAndWhatsAppMarkersDoNotBecomeLabels() {
        val name = "STK-20240102-WA0001.webp"
        val caption = "שלום\nSee https://example.org/one and https://example.org/two"
        fun body(text: String) = extractBodyText(ChatMessage("Dana", text, "", null, name), File(name))
        assertEquals("", body("\u200f<attached: $name>"))
        assertEquals("", body(name))
        assertEquals(caption, body("$name (הקובץ מצורף)\n$caption"))
        assertEquals(caption, body("$caption\n$name (file attached)"))
        assertEquals(caption, body("<attached: $name>\n$caption"))
    }
}
