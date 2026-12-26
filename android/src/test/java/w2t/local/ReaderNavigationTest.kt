package w2t.local

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import w2t.chat.*
import w2t.local.ui.*

class ReaderNavigationTest {
    private val zone = ZoneId.of("Asia/Jerusalem")

    @Test fun localPickerUsesFirstEligibleRowIncludingDstAndEqualTimes() = runBlocking {
        for (day in listOf(LocalDate.of(2026, 3, 27), LocalDate.of(2026, 10, 25))) {
            val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val next = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            assertNotEquals(86_400_000L, next - midnight)
            val messages = listOf(midnight - 1, midnight, midnight, next - 1, next).map {
                ChatMessage("דנה", "text", "", it, null)
            }
            val index = ReaderIndex.read(messages)
            val picked = pickerDay(day.toEpochDay() * 86_400_000L)
            for (sort in ChatSort.entries) {
                val rows = index.prepare(ChatFilter(sort = sort), zone, emptyMap()) { it != 1 }
                val first = rows.days.getValue(picked)
                assertEquals(if (sort == ChatSort.NEWEST) 3 else 2, rows.visible[first])
                val hidden = index.prepare(ChatFilter(from = day.plusDays(1)), zone, emptyMap()) { true }
                assertNull(hidden.days[picked])
            }
        }
    }

    @Test fun hiddenLinkRevealsOneOccurrenceAndPreservesGridScrollForBack() {
        val view = ReaderView(ChatFilter(senders = setOf("Alex"), sort = ChatSort.NEWEST), true, true)
        val origin = DetailsReturn(view, ReaderAnchor(450, 31), 12, previousHit = 450)
        assertEquals(ReaderView(ChatFilter(), false, false), origin.reveal(listOf(450, 210)))
        assertEquals(view.copy(media = false), origin.reveal(listOf(450, 12)))
        assertEquals(12, origin.target)
        assertEquals(450, origin.previousHit)
        assertEquals(view, origin.view)
        assertEquals(ReaderAnchor(450, 31), origin.anchor)
    }

    @Test fun sortTiesPreserveOccurrencesAndFiltersStayIndependentOfSearch() = runBlocking {
        val rows = listOf("Alex", "Alex", "Dana", "דנה", "Alex").mapIndexed { i, sender ->
            ChatMessage(sender, "body $i", "", 1000, if (i == 4) "a.pdf" else "a.jpg")
        }
        val index = ReaderIndex.read(rows)
        for (sort in ChatSort.entries) {
            val filter = ChatFilter(senders = setOf("Alex", "דנה"), types = setOf(MediaKind.PHOTO, MediaKind.VOICE),
                sort = sort, query = "body 1")
            val result = index.prepare(filter, zone, emptyMap()) { true }
            assertEquals(listOf(0, 1, 3), result.visible)
            assertEquals(listOf(1), result.matches(rows, filter.query))
            assertEquals(listOf(0, 1), result.matches(rows, "aLex"))
        }
    }
}
