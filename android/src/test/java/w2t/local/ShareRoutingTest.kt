package w2t.local

import org.junit.Assert.*
import org.junit.Test

class ShareRoutingTest {
    @Test fun ordinaryFilesAlwaysOfferTheFilesPicker() {
        for ((name, mime) in listOf("invoice.pdf" to "application/pdf", "image.jpg" to "image/jpeg",
            "notes.csv" to "text/plain", "data.bin" to "application/octet-stream", null to "*/*")) {
            assertEquals(ShareAction.FILES, shareAction(1, possibleTranscript(name, mime), "sender caption"))
        }
    }

    @Test fun archiveOrTranscriptAnywhereInTheBatchRequiresAChoice() {
        for ((name, mime) in listOf("chat.TXT" to "*/*", "bundle.ZIP" to "application/octet-stream",
            null to "text/plain; charset=UTF-8", null to "application/x-zip-compressed")) {
            val mixed = listOf("picture.jpg" to "image/jpeg", name to mime)
            val ambiguous = mixed.any { (file, type) -> possibleTranscript(file, type) }
            assertEquals(ShareAction.CHOOSE, shareAction(mixed.size, ambiguous, null))
        }
    }

    @Test fun standaloneTextBecomesANoteOnlyWithoutStreams() {
        assertEquals(ShareAction.NOTE, shareAction(0, false, "שלום\nHello"))
        assertEquals(ShareAction.FILES, shareAction(1, false, "שלום"))
        assertEquals(ShareAction.INVALID, shareAction(0, false, "  "))
        assertEquals(ShareAction.INVALID, shareAction(0, false, "a".repeat(60_001)))
        assertEquals(ShareAction.INVALID, shareAction(10_001, true, null))
    }
}
