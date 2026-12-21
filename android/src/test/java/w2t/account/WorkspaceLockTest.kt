package w2t.account

import org.junit.Assert.*
import org.junit.Test
import w2t.local.localOnly
import com.drdisagree.teledrive.domain.model.UserPreferences

class WorkspaceLockTest {
    @Test fun appLocalPreferenceSurvivesButDoesNotImportAnotherStoresLock() {
        val prefs = UserPreferences(appLockEnabled = true)
        assertFalse(prefs.localOnly().appLockEnabled)
        assertTrue(prefs.localOnly(allowLocalLock = true).appLockEnabled)
        assertFalse(UserPreferences().localOnly(allowLocalLock = true).appLockEnabled)
    }

    @Test fun processStartAndExplicitLockRequireConfirmation() {
        val lock = WorkspaceLock()
        lock.start(0, 30)
        assertTrue(lock.locked)
        lock.confirm()
        assertFalse(lock.locked)
        lock.lock()
        lock.start(10, 30)
        assertTrue(lock.locked)
    }

    @Test fun timeoutUsesElapsedTimeAndAppliesAtBoundary() {
        val lock = WorkspaceLock()
        lock.confirm()
        lock.stop(1)
        lock.start(60_000, 1)
        assertFalse(lock.locked)
        lock.stop(60_000)
        lock.start(120_000, 1)
        assertTrue(lock.locked)
        lock.confirm()
        lock.stop(120_000)
        lock.start(120_000, 0)
        assertTrue(lock.locked)
    }
}
