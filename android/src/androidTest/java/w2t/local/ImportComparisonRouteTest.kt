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

class ImportComparisonRouteTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    @Test fun restoredSevenRowComparisonCanBeConfirmedOnce() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "com.menis10tec.w2t.qa")
        val prefs = context.getSharedPreferences("media-sync", 0)
        check(!prefs.contains("binding") && !prefs.getBoolean("configured", false))
        val library = Library(context)
        val title = "Synthetic-" + UUID.randomUUID()
        fun chat(change: Boolean): Snapshot {
            val dir = File(context.noBackupFilesDir, "staging/${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
            val content = (0..6).joinToString("\n") { i ->
                val day = if (i < 3) 26 else 27
                val sender = if (i % 2 == 0) "Dana" else "+1 202-555-0147"
                val body = if (change && i == 3) "שינוי" else "טקסט $i"
                "$day/12/2026, 08:0$i - $sender: $body"
            }
            val transcript = File(dir, "_chat.txt").apply { writeText(content) }
            val zone = "Asia/Jerusalem"
            return Snapshot(dir, title, zone, true, transcript, emptyList(), fullHash(transcript),
                System.currentTimeMillis(), Transcript.parse(content, zone, true), paths = emptyList(),
                skipped = emptyList(), transcriptDigest = fullHash(transcript), importBinding = "")
        }
        val original = library.commitNew(chat(false))
        val pending = chat(true)
        try {
            val review = library.plan(pending) as ImportPlan.Review
            library.rememberReview(pending, review.candidates)
            val (input, candidates) = requireNotNull(library.restorePendingReview())
            val model = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatSession::class.java] }
            ui.runOnIdle { model.review = ReviewState(input, candidates, null) }
            val merge = ui.activity.getString(R.string.identity_merge)
            ui.waitUntil(10000) { ui.onAllNodesWithText(merge).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(ui.activity.getString(R.string.identity_overlap, 6)).assertExists()
            ui.onNodeWithText(merge).assertIsEnabled().performClick()
            ui.waitUntil(10000) { !model.busy && model.review == null }
            ui.onNodeWithText(merge).assertDoesNotExist()
            val saved = library.records().single { it.title == title }
            assertEquals(original.conversationId, saved.conversationId)
            assertEquals(8, library.open(saved).messages.size)
            assertFalse(pending.dir.exists())
        } finally {
            pending.dir.deleteRecursively()
            library.records().filter { it.title == title }.forEach {
                check(library.owner(it) == null)
                it.dir.deleteRecursively()
                prefs.edit().remove("before-setup/${it.conversationId}").commit()
            }
        }
    }
}
