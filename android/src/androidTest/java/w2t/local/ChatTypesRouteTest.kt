package w2t.local

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.R
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import w2t.chat.Transcript
import w2t.cloud.fullHash

class ChatTypesRouteTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    @Test fun tabsAndConversationOverrideUseDistinctSenders() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        check(app.packageName == "com.menis10tec.w2t.qa")
        val library = Library(app)
        check(library.records().isEmpty())
        val prefs = app.getSharedPreferences("media-sync", 0)
        check(!prefs.contains("binding") && !prefs.getBoolean("configured", false))
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatSession::class.java] }
        val prefix = UUID.randomUUID().toString().take(6)
        fun insert(title: String, last: String): Snapshot {
            val dir = File(app.noBackupFilesDir, "staging/${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
            val content = listOf("הודעת מערכת", "Dana: a", "Noa: b", "$last: c", "Dana: ")
                .mapIndexed { i, line -> "26/12/2026, 08:0$i - $line" }.joinToString("\n")
            val transcript = File(dir, "_chat.txt").apply { writeText(content) }
            return library.commitNew(Snapshot(dir, title, "Asia/Jerusalem", true, transcript, emptyList(),
                fullHash(transcript), System.currentTimeMillis(), Transcript.parse(content, "Asia/Jerusalem", true),
                paths = emptyList(), skipped = emptyList(), importBinding = ""))
        }
        fun waitFor(m: SemanticsMatcher) {
            ui.waitUntil(15000) { ui.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        fun click(text: String) {
            waitFor(hasText(text))
            ui.onNodeWithText(text).performClick()
        }
        val personal = insert("$prefix-person", "Noa")
        val group = insert("$prefix-group", "Oren")
        try {
            ui.runOnIdle { vm.refresh() }
            waitFor(hasText(personal.title))
            val label = ui.activity.getString(R.string.w_filters_sort)
            ui.onNodeWithText(label).assertDoesNotExist()
            val filter = ui.onNodeWithContentDescription(label).assertIsDisplayed()
            val search = ui.onNodeWithText(ui.activity.getString(R.string.cp_library_search))
            val bounds = filter.fetchSemanticsNode().boundsInRoot
            val field = search.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.right <= field.left && bounds.center.y in field.top..field.bottom)
            filter.performClick()
            waitFor(hasText(label))
            click(ui.activity.getString(R.string.v5_apply))
            ui.onNodeWithText(group.title).assertDoesNotExist()
            click(ui.activity.getString(R.string.chat_groups_tab, 1))
            waitFor(hasText(group.title))
            ui.onNodeWithText(personal.title).assertDoesNotExist()
            click(group.title)
            waitFor(hasTestTag("reader-details"))
            waitFor(hasText(ui.activity.getString(R.string.reader_empty_export)))
            ui.onNodeWithText(ui.activity.getString(R.string.reader_missing_row)).assertDoesNotExist()
            ui.onNodeWithTag("reader-details").performClick()
            click(ui.activity.getString(R.string.details_manage))
            val type = ui.activity.getString(R.string.chat_type)
            ui.onNodeWithTag("conversation-details-grid").performScrollToNode(hasText(type))
            click(type)
            click(ui.activity.getString(R.string.chat_person))
            ui.waitUntil(5000) { vm.groupOverride(group.conversationId) == false }
            assertFalse(app.getSharedPreferences("chat.import", 0).getBoolean("group/${group.conversationId}", true))
            repeat(2) { androidx.test.espresso.Espresso.pressBack(); ui.waitForIdle() }
            waitFor(hasText(ui.activity.getString(R.string.chat_people_tab, 2)))
            ui.onNodeWithText(group.title).assertIsDisplayed()
            ui.onNodeWithText(personal.title).assertIsDisplayed()
            ui.runOnIdle { vm.changeGroup(group.conversationId, null, true) }
            waitFor(hasText(ui.activity.getString(R.string.chat_groups_tab, 1)))
            ui.onNodeWithText(personal.title).assertDoesNotExist()
        } finally {
            listOf(personal, group).forEach {
                it.dir.deleteRecursively()
                prefs.edit().remove("before-setup/${it.conversationId}").commit()
                app.getSharedPreferences("chat.import", 0).edit().remove("group/${it.conversationId}").commit()
            }
        }
    }
}
