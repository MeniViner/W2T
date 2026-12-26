package w2t.cloud

import org.junit.Assert.*
import org.junit.Test

class ArchiveWakeRc2Test {
    @Test fun activationRequiresAuthorisationAndNeverBeatsDiscoveryDeadline() {
        val pending = mapOf("activating" to 42L, "resume" to true, "discover-until/42" to 300L)
        assertTrue(pendingBackup(pending))
        assertFalse(pendingBackup(pending, 299))
        assertTrue(pendingBackup(pending, 300))
        assertFalse(pendingBackup(pending - "resume", 301))
        assertFalse(pendingBackup(pending + ("locked" to true), 301))
        assertFalse(pendingBackup(pending + mapOf("account-binding/42" to "a", "server-until/a" to 400L), 350))
    }

    @Test fun persistedJobRespectsServerAndItemDeadlinesAcrossAccountChanges() {
        val pending = mapOf("binding" to "a", "resume" to true, "pending/a/first" to true, "pending/b/second" to true,
            "retry-at/pending/a/first" to 500L, "server-until/a" to 600L)
        assertTrue(pendingBackup(pending))
        assertFalse(pendingBackup(pending, 499))
        assertFalse(pendingBackup(pending, 599))
        assertTrue(pendingBackup(pending, 600))
        assertTrue(pendingBackup(pending + ("binding" to "b"), 400))
        assertFalse(pendingBackup(pending + ("retry-at/pending/a/first" to Long.MAX_VALUE), 601))
    }
}
