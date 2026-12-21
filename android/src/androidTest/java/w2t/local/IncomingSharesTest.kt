package w2t.local

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

/** English QA only. No user files and no writes to the drive. */
class IncomingSharesTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    private fun visible(text: String) {
        ui.waitUntil(8_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.onAllNodesWithText(text).onFirst().assertIsDisplayed()
    }

    private fun deliver(setup: Intent.() -> Unit) {
        ui.runOnIdle {
            val activity = ui.activity
            check(activity.packageName == (if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) "com.menis10tec.w2t.qa.cloud" else "com.menis10tec.w2t.qa"))
            val intent = Intent(activity, WorkspaceActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply(setup)
            activity.startActivity(intent)
        }
    }

    @Test fun textShareIsOfferedOnceAndRemainsANoteAfterRecreation() {
        visible("Import from WhatsApp")
        val text = "Synthetic W2T note"
        deliver {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        visible(text)
        ui.activityRule.scenario.recreate()
        visible(text)
        ui.onNodeWithContentDescription("Back").performClick()
        visible("Import from WhatsApp")
        ui.onNodeWithText(text).assertDoesNotExist()
    }

    @Test fun deniedUriDoesNotBecomeAnImportOrNote() {
        visible("Import from WhatsApp")
        deliver {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://w2t.invalid.sender/chat.zip"))
            putExtra(Intent.EXTRA_TEXT, "Synthetic caption")
        }
        visible(ui.activity.getString(com.drdisagree.teledrive.R.string.share_invalid))
        ui.onNodeWithText(ui.activity.getString(com.drdisagree.teledrive.R.string.w_done)).performClick()
        visible("Import from WhatsApp")
        ui.onNodeWithText("Synthetic caption").assertDoesNotExist()
    }
}
