package w2t.local

import android.content.ActivityNotFoundException
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Dedicated clean cloud QA profile only. Never submit a credential or open a real site. */
class FirstUseRouteTest {
    @get:Rule val ui = createAndroidComposeRule<WorkspaceActivity>()

    private fun clean() {
        val app = ui.activity.application
        check(app.packageName == "com.menis10tec.w2t.qa.cloud")
        val prefs = app.getSharedPreferences("media-sync", 0)
        check(!prefs.contains("binding") && !prefs.getBoolean("configured", false))
        check(!java.io.File(app.noBackupFilesDir, "w2t-session-v1").exists())
        check(!java.io.File(app.filesDir, "tdlib").exists())
        check(Library(app).records().isEmpty())
    }

    private fun visible(matcher: SemanticsMatcher) {
        ui.waitUntil(10000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(matcher).assertIsDisplayed()
    }

    @Test fun oneTapSecureLoginRecreationAndBackPreserveLocalImport() {
        clean()
        val launch = hasText("Connect to Telegram") or hasText("חיבור לטלגרם")
        val importAction = hasText("Import chat") or hasText("ייבוא שיחה")
        visible(launch)
        ui.onAllNodes(importAction).assertCountEquals(1)
        ui.onNode(launch).performClick()
        val site = hasText("my.telegram.org")
        visible(site)
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        ui.activityRule.scenario.recreate()
        visible(site)
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        ui.runOnIdle {
            assertTrue(ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            ui.activity.onBackPressedDispatcher.onBackPressed()
        }
        ui.waitUntil(10000) { ui.onAllNodes(site).fetchSemanticsNodes().isEmpty() }
        visible(importAction)
        visible(launch)
        clean()
    }

    @Test fun languageAppearsOnlyInAppearanceAndSurvivesRecreation() {
        clean()
        val tab = (hasText("Settings") or hasText("הגדרות")) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        visible(tab)
        ui.onNode(tab).performClick()
        val language = hasText("Language") or hasText("שפה")
        val appearance = hasText("Appearance") or hasText("מראה")
        visible(appearance)
        ui.onAllNodes(language).assertCountEquals(0)
        ui.onNode(appearance).performClick()
        visible(language)
        ui.activityRule.scenario.recreate()
        visible(language)
        ui.onNode(language).performClick()
        visible(hasText("עברית") or hasText("Hebrew"))
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(10000) { ui.onAllNodes(language).fetchSemanticsNodes().isEmpty() }
        visible(appearance)
        assertFalse(openAppLanguageSettings(33, ui.activity.packageName) { throw ActivityNotFoundException() })
        assertFalse(openAboutLink(AboutLink.PROJECT) { throw ActivityNotFoundException() })
    }
}
