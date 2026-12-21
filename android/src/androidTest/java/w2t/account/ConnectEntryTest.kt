package w2t.account

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.drdisagree.teledrive.BuildConfig
import org.junit.Rule
import org.junit.Test
import w2t.local.WorkspaceActivity

/** Fresh English QA account state only. Never supply credentials or submit the login form. */
class ConnectEntryTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    private fun visible(label: String) {
        ui.waitUntil(8_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText(label).onFirst().assertIsDisplayed()
    }

    private fun settings(section: String) {
        visible("Settings")
        ui.onNodeWithText("Settings").performClick()
        visible(section)
        ui.onNodeWithText(section).performClick()
    }

    @Test fun accountRequiresConsentAndCanBeCancelledBeforeTransport() {
        settings("Account")
        visible("Connect to Telegram")
        val entry = ui.onNodeWithText("Connect to Telegram")
        if (BuildConfig.CLOUD_ENABLED) {
            entry.assertIsEnabled().performClick()
            visible("API access")
            ui.onNodeWithText("Continue").assertIsNotEnabled()
            ui.onNodeWithText("Cancel", ignoreCase = true).performClick()
            visible("Connect to Telegram")
            entry.assertIsEnabled()
        } else {
            entry.assertIsNotEnabled()
            ui.onNodeWithText("API access").assertDoesNotExist()
        }
    }

    @Test fun securityStartsWithLockOptIn() {
        settings("Security")
        visible("App lock")
        ui.onNodeWithText("App lock").assertIsOff()
    }
}
