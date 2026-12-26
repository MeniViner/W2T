package w2t.local

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.R
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Rule
import org.junit.Test
import w2t.chat.Transcript
import w2t.cloud.fullHash

/** Run only on a fresh, isolated QA installation. No external URL or Telegram request is opened. */
class ConversationDetailsRouteTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val id = UUID.randomUUID().toString()
    private val title = "Dana-${id.take(6)}"
    private val prefs = context.getSharedPreferences("media-sync", 0)
    private var created = false

    @After fun release() {
        if (!created) return
        val library = Library(context)
        val record = library.records().singleOrNull { it.conversationId == id && it.title == title } ?: return
        check(library.owner(record) == null)
        record.dir.deleteRecursively()
        prefs.edit().remove("before-setup/$id").commit()
    }

    private fun await(matcher: SemanticsMatcher) {
        ui.waitUntil(15_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    @Test fun jumpToOlderLinkAndBackRestoresTabAndNeverPromptsForPhoto() {
        check(context.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!prefs.getBoolean("configured", false) && !prefs.contains("binding"))
        val dir = File(context.noBackupFilesDir, "staging/$id").canonicalFile.apply { mkdirs() }
        val anchor = "קישור ישן $title"
        val content = buildString {
            appendLine("13/03/2018, 14:32 - $title: $anchor https://example.org/$id")
            repeat(420) { appendLine("14/04/2018, 09:00 - Dana: Later $it") }
        }
        val transcript = File(dir, "_chat.txt").apply { writeText(content) }
        val zone = "Asia/Jerusalem"
        Library(context).commitNew(Snapshot(dir, title, zone, true, transcript, emptyList(),
            fullHash(transcript), System.currentTimeMillis(), Transcript.parse(content, zone, true),
            paths = emptyList(), skipped = emptyList(), importBinding = ""))
        created = true
        ui.activityRule.scenario.onActivity { ViewModelProvider(it)[ChatSession::class.java].refresh() }
        fun label(resource: Int) = ui.activity.getString(resource)
        await(hasText(title))
        ui.onNodeWithText(title).performClick()
        await(hasTestTag("reader-details"))
        ui.onNodeWithText(label(R.string.details_confirm)).assertDoesNotExist()
        ui.onNodeWithTag("reader-details").assertHasClickAction().performClick()
        val grid = hasTestTag("conversation-details-grid")
        await(grid)
        ui.onNode(grid).performScrollToNode(hasText(label(R.string.details_links)))
        ui.onNodeWithText(label(R.string.details_links)).performClick()
        val open = hasText(label(R.string.details_open))
        val jump = hasText(label(R.string.f_jump_to_message))
        await(grid)
        ui.onNode(grid).performScrollToNode(jump)
        ui.onNode(open).assertHasClickAction()
        ui.activityRule.scenario.recreate()
        await(grid)
        ui.onNode(grid).performScrollToNode(jump)
        ui.onNode(jump).assertIsDisplayed().performClick()
        val exact = hasText(anchor, substring = true)
        await(exact)
        ui.onNode(exact).assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        await(grid)
        ui.onNode(open).assertIsDisplayed()
        ui.onNode(jump).assertIsDisplayed()
    }
}
