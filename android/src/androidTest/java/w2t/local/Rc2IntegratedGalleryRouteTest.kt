package w2t.local

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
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

/** The newest gallery tile and the March tile are the very same physical file. */
class Rc2IntegratedGalleryRouteTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("media-sync", 0)
    private val id = UUID.randomUUID().toString()
    private val title = "Gallery-${id.take(8)}"
    private val zone = "Asia/Jerusalem"
    private val filename = "family-${id.take(8)}.png"
    private val august = "באוגוסט ${id.take(8)}"
    private val march = "In March ${id.take(8)}"

    @After fun release() {
        val record = Library(context).records().singleOrNull { it.conversationId == id && it.title == title } ?: return
        check(Library(context).owner(record) == null)
        record.dir.deleteRecursively()
        prefs.edit().remove("before-setup/$id").commit()
    }

    private fun await(matcher: SemanticsMatcher) {
        ui.waitUntil(15_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    @Test fun filesGalleryLongPressJumpsToExactAugustOccurrenceAndBackPreservesSelection() {
        check(context.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!prefs.getBoolean("configured", false) && !prefs.contains("binding"))
        val dir = File(context.noBackupFilesDir, "staging/$id").canonicalFile.apply { mkdirs() }
        val content = buildString {
            appendLine("12/03/2018, 14:32 - Dana: <attached: $filename>")
            appendLine(march)
            repeat(75) { appendLine("12/04/2018, 10:00 - Dana: Between $it") }
            appendLine("12/08/2018, 00:03 - דנה: <attached: $filename>")
            appendLine(august)
            repeat(75) { appendLine("12/09/2018, 10:00 - Dana: Later $it") }
        }
        val transcript = File(dir, "_chat.txt").apply { writeText(content) }
        val photo = File(dir, filename)
        Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.CYAN)
            photo.outputStream().use { check(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        Library(context).commitNew(Snapshot(dir, title, zone, true, transcript, listOf(photo),
            fullHash(transcript), System.currentTimeMillis(), Transcript.parse(content, zone, true),
            paths = listOf(filename), skipped = emptyList(), digests = listOf(fullHash(photo)), importBinding = ""))
        ui.waitForIdle()
        ui.activityRule.scenario.onActivity { activity ->
            androidx.lifecycle.ViewModelProvider(activity)[ChatSession::class.java].refresh()
        }
        fun text(resource: Int) = ui.activity.getString(resource)
        val files = hasText(text(R.string.rc_files)) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        await(files)
        ui.onNode(files).performClick()
        await(hasText(title))
        ui.onNodeWithText(title).assertIsDisplayed().performClick()
        await(hasText(text(R.string.f_gallery)))
        ui.onNodeWithText(text(R.string.f_gallery)).performClick()
        val tile = hasContentDescription(filename) and hasClickAction()
        await(tile)
        ui.onAllNodes(tile).onFirst().performTouchInput { longClick() }
        val selected = ui.activity.getString(R.string.f_selected, 1)
        await(hasText(selected))
        ui.activityRule.scenario.recreate()
        await(hasText(selected))
        ui.onAllNodes(tile).onFirst().assertIsSelected()
        ui.onNodeWithContentDescription(text(R.string.f_more)).performClick()
        ui.onNodeWithText(text(R.string.w_filters_sort)).performClick()
        await(hasText(text(R.string.f_oldest)))
        ui.onNodeWithText(text(R.string.f_oldest)).performClick()
        ui.onAllNodes(tile).onFirst().assertIsSelected()
        ui.onNodeWithText(text(R.string.v5_apply)).performClick()
        ui.waitForIdle()
        ui.onAllNodes(tile).onFirst().assertIsNotSelected()
        ui.onAllNodes(tile).onLast().assertIsSelected()
        ui.onNodeWithContentDescription(text(R.string.f_more)).performClick()
        val jump = hasText(text(R.string.f_jump_to_message))
        await(jump)
        ui.onNode(jump).assertIsEnabled().performClick()
        await(hasText(august))
        ui.onNodeWithText(august).assertIsDisplayed()
        ui.onNodeWithText(march).assertDoesNotExist()
        ui.onNodeWithText("Later 74").assertDoesNotExist()
        val details = hasContentDescription(ui.activity.getString(R.string.reader_details_target, title))
        ui.onNode(details).assertHasClickAction().performClick()
        val state = hasText(text(R.string.backup_waiting)) or hasText(text(R.string.w_local))
        await(state)
        ui.onNode(state).performClick()
        // March and August captions continue their attachment lines.
        val summary = text(R.string.w_messages) + " · " + (2 + 75 + 75)
        val attachments = ui.activity.getString(R.string.cp_files, 1)
        await(hasText(summary))
        ui.onNodeWithText(summary).assertIsDisplayed()
        ui.onNodeWithText(attachments).assertIsDisplayed()
        ui.onNodeWithText(text(R.string.st_backup)).assertIsDisplayed()
        ui.onNodeWithText(text(R.string.f_account)).assertIsEnabled()
        ui.onNodeWithText(text(R.string.w_done)).performClick()
        ui.waitForIdle()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
        ui.onNodeWithText(august).assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(10_000) { ui.onAllNodesWithText(august).fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText(selected).assertIsDisplayed()
        ui.onAllNodes(tile).onLast().assertIsSelected().assertIsDisplayed()
    }
}
