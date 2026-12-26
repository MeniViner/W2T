package w2t.cloud

import org.junit.Assert.*
import org.junit.Test

class ArchiveJobTest {
    @Test fun onlyResumableWorkForTheCurrentAccountCanWakeTheApp() {
        val state = mapOf("resume" to true, "binding" to "a", "pending/a/chat" to true)
        assertTrue(pendingBackup(state))
        assertFalse(pendingBackup(state - "resume"))
        assertFalse(pendingBackup(state - "binding"))
        assertFalse(pendingBackup(state + ("binding" to "b")))
        assertFalse(pendingBackup(state + ("locked" to true)))
        assertFalse(pendingBackup(state + ("retry-at/pending/a/chat" to Long.MAX_VALUE)))
        assertTrue(pendingBackup(state + ("retry-at/pending/a/chat" to 1234L)))
    }
}
