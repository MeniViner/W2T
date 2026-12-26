package w2t.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptStateTest {
    @Test fun failureAndServerWaitDoNotMarkOtherChatsFailed() {
        assertTrue(failedAttempt(1, 10_000))
        assertFalse(failedAttempt(0, 10_000))
        assertFalse(failedAttempt(0, 0))
        assertTrue(failedAttempt(0, Long.MAX_VALUE))
    }
}
