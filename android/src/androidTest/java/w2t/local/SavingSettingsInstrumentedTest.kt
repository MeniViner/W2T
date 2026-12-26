package w2t.local

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.BuildConfig
import com.drdisagree.teledrive.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** English signed-out QA. Start in the real shell and restore only touched preferences. */
class SavingSettingsInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = app.getSharedPreferences("chat.import", 0)
    private val sync = app.getSharedPreferences("media-sync", 0)

    private fun saving() {
        val settings = hasText("Settings") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        val downloads = hasText(app.getString(R.string.chat_downloads))
        ui.waitUntil(10_000) { ui.onAllNodes(settings or downloads).fetchSemanticsNodes().isNotEmpty() }
        if (ui.onAllNodesWithText(app.getString(R.string.chat_downloads)).fetchSemanticsNodes().isNotEmpty()) return
        ui.onNode(settings).performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("Saving and storage").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Saving and storage").performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText(app.getString(R.string.w_type)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun switchesChangeOnceAndSurviveRecreation() {
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!sync.getBoolean("configured", false) && !sync.contains("binding"))
        val keys = listOf("downloads", "type", "combineVisuals", "keepFolders")
        val saved = keys.associateWith { prefs.all[it] as? Boolean }
        val network = sync.all[w2t.cloud.UNMETERED] as? Boolean
        fun row(id: Int) = ui.onNodeWithText(app.getString(id))
        try {
            check(prefs.edit().putBoolean("keepFolders", true).putBoolean("downloads", false).putBoolean("type", true)
                .putBoolean("combineVisuals", true).commit())
            check(sync.edit().putBoolean(w2t.cloud.UNMETERED, false).commit())
            saving()
            row(R.string.chat_downloads).assertIsOff().performClick().assertIsOn()
            row(R.string.f_combine_visuals).assertIsOn().performClick().assertIsOff()
            row(R.string.w_type).performClick().assertIsOff()
            row(R.string.f_combine_visuals).assertDoesNotExist()
            row(R.string.w_type).performClick().assertIsOn()
            row(R.string.f_combine_visuals).assertIsOff()
            if (BuildConfig.CLOUD_ENABLED) {
                row(R.string.backup_unmetered).assertIsOff().performClick().assertIsOn()
                assertEquals(true, sync.getBoolean(w2t.cloud.UNMETERED, false))
            }
            assertEquals(true, prefs.getBoolean("downloads", false))
            assertEquals(true, prefs.getBoolean("type", false))
            assertEquals(false, prefs.getBoolean("combineVisuals", true))
            row(R.string.st_folders).performScrollTo().assertIsOn().performClick().assertIsOff()
            assertEquals(false, prefs.getBoolean("keepFolders", true))
            row(R.string.st_auto).performScrollTo().assertIsDisplayed()
            row(R.string.chat_downloads).performScrollTo()
            ui.activityRule.scenario.recreate()
            saving()
            row(R.string.st_folders).performScrollTo().assertIsOff()
            row(R.string.chat_downloads).performScrollTo().assertIsOn()
            row(R.string.f_combine_visuals).assertIsOff()
            if (BuildConfig.CLOUD_ENABLED) row(R.string.backup_unmetered).assertIsOn()
        } finally {
            prefs.edit().apply {
                for ((key, prior) in saved) if (prior == null) remove(key) else putBoolean(key, prior)
            }.commit()
            sync.edit().apply {
                if (network == null) remove(w2t.cloud.UNMETERED) else putBoolean(w2t.cloud.UNMETERED, network)
            }.commit()
        }
    }
}
