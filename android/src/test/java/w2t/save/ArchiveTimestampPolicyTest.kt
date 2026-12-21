package w2t.save

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Timestamp precedence: reliable embedded capture, then the matched message time with the
// source precision, then unknown. Upload or extraction time is never substituted.
class ArchiveTimestampPolicyTest {
    private val now = 1_800_000_000_000L
    private val capture = 1_700_000_000_000L
    private val message = 1_650_000_000_000L

    @Test fun captureOutranksTheMessageDate() {
        val selected = ArchiveTimestampPolicy.select(capture, true, message, TimestampPrecision.MINUTE, "Asia/Jerusalem", now)
        assertEquals(TimestampOrigin.CAPTURE, selected.origin)
        assertEquals(capture, selected.epochMillis)
        assertEquals(TimestampPrecision.SECOND, selected.precision)
        assertTrue(selected.offsetPresent)
    }

    @Test fun implausibleCaptureFallsBackToTheMessageDate() {
        for (bad in listOf(null, 0L, -1L, 315_532_800_000L - 1)) {
            val selected = ArchiveTimestampPolicy.select(bad, false, message, TimestampPrecision.MINUTE, "UTC", now)
            assertEquals(TimestampOrigin.MESSAGE, selected.origin)
            assertEquals(message, selected.epochMillis)
            assertEquals(TimestampPrecision.MINUTE, selected.precision)
        }
    }

    @Test fun futureCaptureIsRejected() {
        val selected = ArchiveTimestampPolicy.select(now + 49L * 3600_000, false, message, TimestampPrecision.SECOND, "UTC", now)
        assertEquals(TimestampOrigin.MESSAGE, selected.origin)
    }

    @Test fun containerAndCameraPlaceholdersAreNotCaptureDates() {
        val placeholders = listOf(
            java.time.LocalDate.of(1904, 1, 1), java.time.LocalDate.of(1970, 1, 1),
            java.time.LocalDate.of(1980, 1, 1)
        ).map { it.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() }
        for (placeholder in placeholders) {
            assertTrue(!ArchiveTimestampPolicy.plausible(placeholder, now))
            val selected = ArchiveTimestampPolicy.select(placeholder, true, message,
                TimestampPrecision.MINUTE, "UTC", now)
            assertEquals(TimestampOrigin.MESSAGE, selected.origin)
        }
    }

    @Test fun contradictoryEmbeddedEvidenceIsDetected() {
        val day = 24L * 3600_000
        assertTrue(ArchiveTimestampPolicy.contradicts(capture, capture + day + 1))
        assertTrue(!ArchiveTimestampPolicy.contradicts(capture, capture + 3600_000))
        assertTrue(!ArchiveTimestampPolicy.contradicts(null, capture))
    }

    @Test fun noReliableDateStaysUnknown() {
        val selected = ArchiveTimestampPolicy.select(null, false, null, TimestampPrecision.UNKNOWN, "UTC", now)
        assertEquals(TimestampOrigin.UNKNOWN, selected.origin)
        assertNull(selected.epochMillis)
        assertEquals(TimestampPrecision.UNKNOWN, selected.precision)
    }

    @Test fun precisionComesFromTheTranscriptClock() {
        assertEquals(TimestampPrecision.MINUTE, ArchiveTimestampPolicy.precisionOf("18:42"))
        assertEquals(TimestampPrecision.SECOND, ArchiveTimestampPolicy.precisionOf("18:42:07"))
        assertEquals(TimestampPrecision.MINUTE, ArchiveTimestampPolicy.precisionOf("31/12/2024, 18:42"))
        assertEquals(TimestampPrecision.SECOND, ArchiveTimestampPolicy.precisionOf("31.12.2024, 18.42.07"))
        assertEquals(TimestampPrecision.MINUTE, ArchiveTimestampPolicy.precisionOf("31/12/2024, 6:42 PM"))
        assertEquals(TimestampPrecision.UNKNOWN, ArchiveTimestampPolicy.precisionOf(""))
        assertEquals(TimestampPrecision.UNKNOWN, ArchiveTimestampPolicy.precisionOf("31/12/2024"))
    }

    @Test fun toleranceNeverClaimsMorePrecisionThanTheSource() {
        assertEquals(59_000L, ArchiveTimestampPolicy.toleranceMillis(TimestampPrecision.MINUTE))
        assertEquals(2_000L, ArchiveTimestampPolicy.toleranceMillis(TimestampPrecision.SECOND))
        assertEquals(0L, ArchiveTimestampPolicy.toleranceMillis(TimestampPrecision.UNKNOWN))
    }

    @Test fun formatFallsBackToTheExportName() {
        assertEquals(MediaTimestamps.Format.EXIF, archivalFormat("photo.jpg", "application/octet-stream"))
        assertEquals(MediaTimestamps.Format.CONTAINER, archivalFormat("clip.mov", ""))
        assertEquals(MediaTimestamps.Format.EXIF, archivalFormat("IMG.png", "image/png; charset=binary"))
        assertEquals(MediaTimestamps.Format.OTHER, archivalFormat("song.mp3", "audio/mpeg"))
        assertEquals(MediaTimestamps.Format.OTHER, archivalFormat("document.pdf", ""))
    }
}
