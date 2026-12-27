package w2t.local

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppUpdateTest {
    private val release = JSONObject("""{"tag_name":"v0.1.10","assets":[{"name":"W2T-android.apk",
        "size":42,"digest":"sha256:${"b".repeat(64)}"}]}""")
    @Test fun numericOrderAndFixedOrigin() {
        assertNull(availableUpdate(release, "0.1.10"))
        assertNull(availableUpdate(release, "0.2.0"))
        assertEquals("https://github.com/MeniViner/W2T/releases/download/v0.1.10/W2T-android.apk",
            availableUpdate(release, "0.1.9")!!.url)
    }
    @Test fun rejectUnverifiedOrPreviewAssets() {
        assertThrows(Exception::class.java) { availableUpdate(release.put("draft", true), "0.1.0") }
        release.put("draft", false).getJSONArray("assets").getJSONObject(0).remove("digest")
        assertThrows(Exception::class.java) { availableUpdate(release, "0.1.0") }
    }

    @Test fun automaticChecksAreThrottledAndSurviveClockRollback() {
        val interval = java.util.concurrent.TimeUnit.HOURS.toMillis(12)
        assertTrue(checkDue(0, 1))
        assertTrue(checkDue(2, 1))
        assertFalse(checkDue(1, interval))
        assertTrue(checkDue(1, interval + 1))
    }

    @Test fun cachedReleasesAreValidatedAgainstCurrentInstall() {
        val hash = "a".repeat(64)
        assertNull(validatedUpdate("0.1.5", "0.1.5", 42, hash))
        assertNull(validatedUpdate("0.1.4", "0.1.5", 42, hash))
        assertThrows(Exception::class.java) { validatedUpdate("0.1.6/other", "0.1.5", 42, hash) }
        assertThrows(Exception::class.java) { validatedUpdate("0.1.6", "0.1.5", 0, hash) }
        assertThrows(Exception::class.java) { validatedUpdate("0.1.6", "0.1.5", 42, "bad") }
        assertThrows(Exception::class.java) { availableUpdate(release.put("prerelease", true), "0.1.5") }
    }
}
