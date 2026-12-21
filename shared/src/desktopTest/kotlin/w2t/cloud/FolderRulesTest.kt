package w2t.cloud

import org.junit.Assert.*
import org.junit.Test

class FolderRulesTest {
    private val uri = "content://com.android.externalstorage.documents/tree/primary%3APictures"
    private val rules = FolderRules(uri, 14, -101, enabled = true)
    private val state = FolderConditions(14, -101, uri, wifi = true, charging = true,
        metered = false, nowMillis = 1000000L, lastRunMillis = 0L)

    @Test fun noImplicitStartOrAccountFallback() {
        assertTrue(rules.ready(state, manual = true))
        assertFalse(rules.ready(state, manual = false))
        assertFalse(rules.copy(enabled = false).ready(state, true))
        val scheduled = rules.copy(intervalMinutes = 15)
        for (blocked in listOf(state.copy(account = null), state.copy(account = 13),
            state.copy(driveId = -102), state.copy(grantedUri = null), state.copy(grantedUri = uri + "2"),
            state.copy(wifi = false), state.copy(metered = true))) {
            assertFalse(scheduled.ready(blocked, true))
            assertFalse(scheduled.ready(blocked, false))
        }
    }

    @Test fun minimumIntervalAndClockReversal() {
        val rule = rules.copy(intervalMinutes = 15, chargingOnly = true)
        assertFalse(rule.copy(intervalMinutes = 14).ready(state, false))
        assertFalse(rule.ready(state.copy(lastRunMillis = 100001L), false))
        assertTrue(rule.ready(state.copy(lastRunMillis = 100000L), false))
        assertFalse(rule.ready(state.copy(lastRunMillis = Long.MAX_VALUE), false))
        assertFalse(rule.ready(state.copy(charging = false), true))
        assertTrue(rule.ready(state.copy(lastRunMillis = null), false))
    }

    @Test fun rejectUnsafeTreeEvenWithExactUriPermission() {
        for (value in listOf("file:///tree/Pictures", "content://provider/document/photos",
            "content://provider/tree/primary%3A", "content://provider/tree/primary%3ADownload%2FW2T",
            "content://provider/tree/primary%3A..%2Fstage", "content://com.menis10tec.w2t.qa/tree/files")) {
            assertFalse(rules.copy(treeUri = value).ready(state.copy(grantedUri = value), true))
        }
    }

    @Test fun optInDoesNotExposeChatStagingOrProtectedOutput() {
        for (path in listOf("/absolute", "x/../a", "x\\file", "w2t-share/a",
            "WhatsApp/Media/a", "Downloads/W2T/f.jpg", "Downloads/archive.W2T", "_chat.txt",
            "whatsapp chat with someone.zip", "a/%2f/b", "Ａｎｄｒｏｉｄ/data/a")) {
            assertFalse(path, rules.copy(includeHidden = true).includes(path, 10))
        }
        assertFalse(rules.includes("public.jpg", 10, protectedPath = true))
    }

    @Test fun boundedSelectionAndPathPatterns() {
        val rule = rules.copy(maxBytes = 50, exclusions = setOf("*.tmp", "private/", "shoot/**/raw?.png"))
        for (name in listOf("x/.nomedia", ".hidden/a", "private/files/x", "a/b.TMP",
            "shoot/raw1.png", "shoot/a/b/raw2.png")) assertFalse(name, rule.includes(name, 1))
        assertTrue(rule.includes("shoot/ים.png", 50))
        assertTrue(rule.copy(includeHidden = true).includes("x/.hidden", 0))
        assertFalse(rule.includes("a", 51))
        assertFalse(rule.includes("a", -1))
    }
}
