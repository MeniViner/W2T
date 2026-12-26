package w2t.cloud

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import w2t.local.HostLibrary
import w2t.drive.ReadbackUnavailable
import com.drdisagree.teledrive.core.telegram.TelegramException

class ArchiveDeadlineTest {
    private val entry = "pending/alpha/family"
    private val limited = mapOf(
        "resume" to true, "binding" to "alpha", entry to true,
        "limited/$entry" to true, "retry-at/$entry" to Long.MAX_VALUE
    )

    @Test fun rc2CachedReadbackCanWakeAfterUpgradeWithoutOpeningReader() {
        assertTrue(pendingBackup(limited))
        assertTrue(pendingBackup(limited, 500))
        assertFalse(pendingBackup(limited + ("server-until/alpha" to 501L), 500))
        assertFalse(pendingBackup(limited + ("binding" to "beta"), 500))
        assertFalse(pendingBackup(limited - "resume", 500))
        assertFalse(pendingBackup(limited - "limited/$entry", 500))
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun blockedProofAndServerWaitDoNotRewriteSiblingDeadlines() {
        val root = temp.newFolder()
        val prefs = HostLibrary(root).prefs
        val other = "pending/alpha/weekend"
        prefs.edit().putBoolean("resume", true).putString("binding", "alpha")
            .putBoolean(entry, true).putBoolean(other, true).commit()
        val attempt = ArchiveAttempt(prefs, "alpha", entry) { true }
        attempt.failed(ReadbackUnavailable(), 1000)
        assertTrue(pendingBackup(prefs.all, 1001))
        ArchiveAttempt(prefs, "alpha", other) { true }.failed(TelegramException(429, "wait", 10), 1002)
        val disk = HostLibrary(root).prefs
        assertFalse(pendingBackup(disk.all, 11001))
        assertTrue(pendingBackup(disk.all, 11002))
        assertEquals(31000L, disk.getLong("retry-at/$entry", 0))
        assertFalse(disk.contains("retry-count/$other"))
        disk.edit().remove(other).commit()
        assertFalse(pendingBackup(disk.all, 30999))
        assertTrue(pendingBackup(disk.all, 31000))
        var now = 31000L
        repeat(7) {
            ArchiveAttempt(disk, "alpha", entry) { true }.failed(ReadbackUnavailable(), now)
            now = disk.getLong("retry-at/$entry", 0)
        }
        assertEquals(Long.MAX_VALUE, now)
        assertFalse(pendingBackup(disk.all))
        assertTrue(disk.contains(entry))
        disk.edit().putBoolean("pending/alpha/later", true).commit()
        assertTrue(pendingBackup(disk.all, 40000))
    }

    @Test fun staleFailureAndEmptyResultCannotCancelANewerImportOrTransferAcrossAccounts() {
        val prefs = HostLibrary(temp.newFolder()).prefs
        prefs.edit().putBoolean(entry, true).putString("binding", "alpha").commit()
        var active = true
        val old = ArchiveAttempt(prefs, "alpha", entry) { active }
        prefs.edit().putString("attempt-version/$entry", "new").commit()
        old.failed(ReadbackUnavailable(), 0)
        old.incomplete(null, 0)
        assertTrue(prefs.contains(entry))
        assertFalse(prefs.contains("retry-at/$entry"))
        val current = ArchiveAttempt(prefs, "alpha", entry) { active }
        active = false
        current.failed(WritePaused(5000), 0)
        assertFalse(prefs.contains("server-until/alpha"))
        prefs.edit().putString("binding", "beta").commit()
        active = true
        current.incomplete(null, 0)
        assertTrue(prefs.contains(entry))
        assertFalse(prefs.contains("pending/beta/family"))
    }
}
