package w2t.local

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.drdisagree.teledrive.R
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ExternalShareQaTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val library = Library(app)
    private val titles = List(2) { "QA-" + UUID.randomUUID().toString().take(8) }
    private val prefs = app.getSharedPreferences("media-sync", 0)

    private fun visible(value: String) {
        // The external sender briefly owns the only resumed window. Querying
        // Compose during that transition can fail before SEND reaches our task.
        ui.waitUntil(15_000) {
            try {
                ui.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
            } catch (e: IllegalStateException) {
                if (e.message?.startsWith("No compose hierarchies found") != true) throw e
                false
            }
        }
        ui.onAllNodesWithText(value).onFirst().assertIsDisplayed()
    }

    private fun send(file: String) {
        ui.runOnIdle {
            val sender = InstrumentationRegistry.getInstrumentation().context.packageName
            ui.activity.startActivity(Intent().setClassName(sender, "w2t.local.QaShareSender").putExtra("file", file))
        }
        visible(ui.activity.getString(R.string.share_chat))
        ui.onNode(isDialog()).assertIsDisplayed()
        visible(ui.activity.getString(R.string.share_local, 1))
        visible(ui.activity.getString(R.string.share_import_effect))
        val choose = ui.activity.getString(R.string.w_choose)
        ui.onNode(hasText(choose) and hasClickAction() and hasAnyAncestor(isDialog())).assertIsEnabled().performClick()
        val title = file.substringBeforeLast('.')
        ui.waitUntil(15_000) {
            ui.onAllNodesWithText(ui.activity.getString(R.string.share_chat)).fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
        visible(title)
        visible(ui.activity.getString(R.string.w_chats))
    }

    @Test fun externalReadGrantImportsZipAndClipOnlyTextWithoutOpeningReader() {
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!prefs.getBoolean("configured", false) && !prefs.contains("binding"))
        visible(ui.activity.getString(R.string.w_chats))
        send("${titles[0]}.zip")
        val first = library.records().single { it.title == titles[0] }
        val saved = library.openForReading(first)
        assertEquals(5, saved.messages.size)
        assertTrue(saved.messages.first().text.contains("שלום\nMixed text"))
        assertEquals(listOf("OK", "OK"), saved.messages.subList(1, 3).map { it.text })
        assertEquals(mapOf(3 to 0), saved.links.linked)
        assertTrue(saved.media.single().isFile)
        assertTrue(prefs.getBoolean("before-setup/${first.conversationId}", false))
        send("${titles[1]}.txt")
        val text = library.records().single { it.title == titles[1] }
        assertEquals(2, library.openForReading(text).messages.size)
        assertTrue(prefs.getBoolean("before-setup/${text.conversationId}", false))
        ui.activityRule.scenario.recreate()
        visible(titles[1])
        assertEquals(2, library.records().count { it.title in titles })
        ui.onNodeWithText(titles[1]).performClick()
        visible("text only")
    }

    @After fun cleanup() {
        for (record in library.records().filter { it.title in titles }) {
            check(library.owner(record) == null)
            record.dir.deleteRecursively()
            prefs.edit().remove("before-setup/${record.conversationId}").commit()
        }
    }
}
