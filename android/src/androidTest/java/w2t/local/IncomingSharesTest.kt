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

    @Test fun plainTextWithoutATranscriptCannotOpenAGenericNoteOnRecreation() {
        visible("Import chat")
        val text = "Synthetic W2T note"
        deliver {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val rejected = ui.activity.getString(com.drdisagree.teledrive.R.string.share_invalid)
        visible(rejected)
        ui.onNodeWithText(text).assertDoesNotExist()
        ui.activityRule.scenario.recreate()
        visible(rejected)
        ui.onNodeWithText(text).assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(com.drdisagree.teledrive.R.string.w_done)).performClick()
        ui.onNodeWithText(rejected).assertDoesNotExist()
        visible("Import chat")
        ui.onNodeWithText(text).assertDoesNotExist()
    }

    @Test fun deniedUriDoesNotBecomeAnImportOrNote() {
        visible("Import chat")
        deliver {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://w2t.invalid.sender/chat.zip"))
            putExtra(Intent.EXTRA_TEXT, "Synthetic caption")
        }
        visible(ui.activity.getString(com.drdisagree.teledrive.R.string.share_invalid))
        ui.onNodeWithText(ui.activity.getString(com.drdisagree.teledrive.R.string.w_done)).performClick()
        visible("Import chat")
        ui.onNodeWithText("Synthetic caption").assertDoesNotExist()
    }
}
