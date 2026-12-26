package w2t.local

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.navigation.BottomBarHeight
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import w2t.chat.Transcript
import w2t.cloud.CloudSession
import w2t.cloud.fullHash

@OptIn(ExperimentalTestApi::class)
class FilesViewportTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs = context.getSharedPreferences("media-sync", 0)
    private val created = mutableSetOf<String>()

    @After fun cleanup() {
        if (created.isEmpty()) return
        val library = Library(context)
        for (record in library.records().filter { it.conversationId in created }) {
            check(library.owner(record) == null)
            record.dir.deleteRecursively()
            prefs.edit().remove("before-setup/${record.conversationId}").commit()
        }
    }

    @Test fun firstFolderAndBreakdownAt360dp() = exercise(1f)
    @Test fun scrollLastFolderAboveBarAtLargeText() = exercise(1.6f)

    private fun exercise(font: Float) {
        check(context.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!prefs.getBoolean("configured", false) && !prefs.contains("binding"))
        val library = Library(context)
        check(library.records().isEmpty())
        repeat(12) { i ->
            val id = UUID.randomUUID().toString()
            created += id
            val dir = File(context.noBackupFilesDir, "staging/$id").canonicalFile.apply { mkdirs() }
            val file = File(dir, "fixture.txt").apply { writeText("Synthetic attachment $i") }
            val content = "19/03/2018, 14:${10 + i} - Dana: fixture.txt (file attached)"
            val transcript = File(dir, "_chat.txt").apply { writeText(content) }
            val zone = "Asia/Jerusalem"
            library.commitNew(Snapshot(dir, "Folder $i", zone, true, transcript, listOf(file), fullHash(transcript),
                System.currentTimeMillis(), Transcript.parse(content, zone, true), paths = listOf(file.name),
                skipped = emptyList(), digests = listOf(fullHash(file)), importBinding = ""))
        }
        val model = ui.runOnIdle {
            val provider = ViewModelProvider(ui.activity)
            provider[ChatSession::class.java].apply { cloud = provider[CloudSession::class.java] }
        }
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))
                    then DeviceConfigurationOverride.FontScale(font)) {
                TeleDriveTheme(darkTheme = font > 1f) {
                    CompositionLocalProvider(LocalMediaSharing provides rememberMediaSharing(model),
                        LocalBottomBarInset provides BottomBarHeight) {
                        MediaLibrary(model, model.cloud)
                    }
                }
            }
        }
        val types = context.getString(R.string.rc_storage_types)
        ui.waitUntil(15_000) {
            ui.onAllNodesWithContentDescription(types).fetchSemanticsNodes().isNotEmpty() &&
                model.libraryLoaded && model.records.size == 12
        }
        val grid = ui.onNode(hasScrollToIndexAction())
        val barTop = grid.getUnclippedBoundsInRoot().bottom - BottomBarHeight
        if (font == 1f) {
            val first = ui.onNodeWithText("Folder 11").assertIsDisplayed()
            assertTrue(first.getUnclippedBoundsInRoot().bottom <= barTop)
            ui.onNodeWithContentDescription(types).performClick()
            ui.onNodeWithText(types).assertIsDisplayed()
        } else {
            grid.performScrollToIndex(12)
            val last = ui.onNodeWithText("Folder 0").assertIsDisplayed()
            assertTrue(last.getUnclippedBoundsInRoot().bottom <= barTop + 1.dp)
        }
    }
}
