package w2t.local

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage

class ReaderDatesTest {
    private val zone = ZoneId.of("Asia/Jerusalem")
    private val timestamp = Instant.parse("2026-12-13T22:12:09Z").toEpochMilli()
    private val message = ChatMessage("Dana", "שלום", "14/12/2026, 00:12", timestamp, null)

    @Test fun localizesAtSourceZoneAndRetainsMinutePrecision() {
        val result = ReaderDates(zone, Locale.US).format(message)
        assertTrue(result.contains("Dec 14, 2026"))
        assertTrue(result.contains("00:12"))
        assertFalse(result.contains("00:12:"))
    }

    @Test fun rtlTimeIsIsolatedAndIncludesExplicitSeconds() {
        val result = ReaderDates(zone, Locale.forLanguageTag("he-IL")).format(
            message.copy(time = "14/12/2026, 00:12:09")
        )
        assertTrue(result.contains("\u206600:12:09\u2069"))
        assertTrue(result.contains("14"))
    }

    @Test fun ambiguousDatesAreNeverInferredFromDeviceTime() {
        val raw = message.copy(time = "25/10/2026, 01:30", epochMillis = null)
        assertEquals(raw.time, ReaderDates(zone, Locale.US).format(raw))
    }
}
