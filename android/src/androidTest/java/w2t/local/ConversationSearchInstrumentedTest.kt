package w2t.local

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.R
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Rule
import org.junit.Test
import w2t.chat.Transcript
import w2t.cloud.fullHash

class ConversationSearchInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = app.getSharedPreferences("media-sync", 0)
    private val id = UUID.randomUUID().toString()
    private val title = "Family-${id.take(8)}"
    private val phrase = "רגע בים ${id.take(8)}"

    @Test fun searchHitOpensReaderAtMiddleMessageAndBackPreservesQuery() {
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!prefs.getBoolean("configured", false) && !prefs.contains("binding"))
        val dir = File(app.noBackupFilesDir, "staging/$id").canonicalFile.apply { mkdirs() }
        val content = (0..1999).joinToString("\n") { row ->
            "12/03/2018, 14:32 - Dana: " + when (row) {
                761 -> phrase
                else -> "Summer $row"
            }
        }
        val transcript = File(dir, "_chat.txt").apply { writeText(content) }
        Library(app).commitNew(Snapshot(dir, title, "Asia/Jerusalem", true, transcript, emptyList(),
            fullHash(transcript), 1_780_000_000_000, Transcript.parse(content, "Asia/Jerusalem", true),
            paths = emptyList(), skipped = emptyList(), importBinding = ""))
        ui.waitForIdle()
        ui.activityRule.scenario.onActivity { activity ->
            androidx.lifecycle.ViewModelProvider(activity)[ChatSession::class.java].refresh()
        }
        val search = ui.activity.getString(R.string.cp_library_search)
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription(search).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(search).performClick()
        ui.onNode(hasSetTextAction()).performTextInput(phrase)
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Dana · $phrase").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(title).performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Summer 762").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(phrase).assertIsDisplayed()
        ui.onNodeWithText("Summer 762").assertIsDisplayed()
        ui.onNodeWithText("Summer 1999").assertDoesNotExist()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(10_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasSetTextAction()).assertTextContains(phrase)
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.waitUntil(5000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(ui.activity.getString(R.string.chat_clear_recent)).performClick()
        ui.onNodeWithText(title).assertDoesNotExist()
    }

    @After fun removeOnlyThisFixture() {
        val record = Library(app).records().firstOrNull { it.title == title } ?: return
        check(Library(app).owner(record) == null)
        record.dir.deleteRecursively()
        prefs.edit().remove("before-setup/${record.conversationId}").commit()
    }
}
