package w2t.local

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

/** Run on the English, signed-out QA sandbox. Verify the destinations, not just tab captions. */
class ShellRoutesTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    private fun visible(label: String) {
        ui.waitUntil(8000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.onAllNodesWithText(label).onFirst().assertIsDisplayed()
    }

    private fun tab(label: String) {
        val matcher = hasText(label) and hasClickAction() and SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsProperties.Selected)
        ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(matcher).performClick()
        ui.waitForIdle()
        ui.onNode(matcher).assertIsSelected()
    }

    @Test fun savingIsASectionAndDeviceColorsAreAvailable() {
        tab("Settings")
        visible("Saving and storage")
        ui.onNodeWithText("Source time zone").assertDoesNotExist()
        ui.onNodeWithText("Saving and storage").performClick()
        visible("Source time zone")
        visible("Save media to Downloads")
        ui.onNodeWithContentDescription("Back").performClick()
        visible("Appearance")
        ui.onNodeWithText("Appearance").performClick()
        if (android.os.Build.VERSION.SDK_INT >= 31) visible("Material You · Device colors")
        visible("Color style")
    }

    @Test fun hapticsCanBeTurnedOffAcrossRecreation() {
        tab("Settings")
        visible("Appearance")
        ui.onNodeWithText("Appearance").performClick()
        val label = ui.activity.getString(com.drdisagree.teledrive.R.string.v5_haptics)
        fun row() = ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        ui.waitUntil(8000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        row().assertIsOn().performClick().assertIsOff()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(8000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        row().assertIsOff().performClick().assertIsOn()
    }

    @Test fun filesHaveStorageSummarySearchAndSort() {
        tab("Files")
        visible("On device")
        ui.onNodeWithText("On device").performClick()
        visible("Storage by type")
        ui.onNodeWithText("Backed up", substring = true).assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("Filter and sort").performClick()
        visible("Largest first")
        ui.onNodeWithText("Largest first").performClick()
        ui.onNodeWithText("Apply").performClick()
        ui.onNodeWithContentDescription("Search files").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("synthetic")
        visible("No matching files")
        tab("Chats")
        visible("Import chat")
    }

    @Test fun actualTabsAndReaderEntry() {
        ui.onNodeWithText("Files").assertExists()
        ui.onNodeWithText("Gallery").assertDoesNotExist()
        tab("Chats")
        visible("Import chat")
        tab("Settings")
        visible("Security")
        ui.onNodeWithText("Security").performClick()
        visible("Block screenshots")
    }

    @Test fun backupIsNotPortableRecovery() {
        tab("Settings")
        ui.onNodeWithText("Account").performClick()
        visible("Connect to Telegram")
        ui.onNodeWithText("Connecting does not create", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Saving does not connect", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Local encrypted backup").assertDoesNotExist()
    }

    @Test fun missingWhatsAppLeavesFilePickerAvailable() {
        visible("Import chat")
        ui.onNodeWithText("Import chat").performClick()
        visible("Choose a file")
        ui.onNodeWithText("Open WhatsApp").performClick()
        visible("WhatsApp is unavailable. Choose an exported file.")
        ui.onNodeWithText("Choose a file").assertIsEnabled()
    }

    @Test fun importOpensWithoutDriveOrForm() {
        visible("Import chat")
        ui.onNodeWithText("Files").assertExists()
        ui.onNodeWithText("Gallery").assertDoesNotExist()
        ui.onNodeWithText("Trash is empty").assertDoesNotExist()
    }

    @Test fun accountAndChatsKeepTheirOwnNavigation() {
        tab("Settings")
        visible("Account")
        tab("Chats")
        visible("Import chat")
    }
}
