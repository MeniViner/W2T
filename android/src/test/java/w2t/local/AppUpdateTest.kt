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
}
