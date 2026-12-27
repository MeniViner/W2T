package w2t.local

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveFormatTest {
    @Test fun sizeInHebrewAndDecimalCommaLocales() {
        val he = Locale.forLanguageTag("he-IL")
        assertEquals("\u20664.2 MB\u2069", archiveSize(4200000, he))
        assertEquals("\u2066705 kB\u2069", archiveSize(705000, he))
        assertEquals("\u20660 B\u2069", archiveSize(0, he))
        assertEquals("\u20661 MB\u2069", archiveSize(999999, he))
        assertEquals("\u20664,2 MB\u2069", archiveSize(4200000, Locale.FRANCE))
    }

    @Test fun isolatesKeepPunctuationInside() {
        listOf("0.1.5", "Asia/Jerusalem", "example.org", "19/03/2018").forEach {
            assertEquals("גרסה \u2066$it\u2069.", "גרסה ${ltrValue(it)}.")
        }
    }
}
