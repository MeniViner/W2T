package w2t.local

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelProvider
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.cloud.CloudSession

/** Exercise the production header, paged results and draft sheet without writing an archive. */
@OptIn(ExperimentalTestApi::class)
class ReaderViewportTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun rtlNarrowDark() = reader(true, 360, 1.6f)
    @Test fun ltrPhoneLight() = reader(false, 411, 1f)

    private fun reader(rtl: Boolean, width: Int, scale: Float) {
        val activity = ui.activity
        check(activity.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(!activity.getSharedPreferences("media-sync", 0).contains("binding"))
        val locale = Locale.forLanguageTag(if (rtl) "he" else "en")
        val config = android.content.res.Configuration(activity.resources.configuration).apply { setLocale(locale) }
        val resources = activity.createConfigurationContext(config).resources
        val vm = ui.runOnIdle {
            val provider = ViewModelProvider(activity)
            provider[ChatSession::class.java].apply { cloud = provider[CloudSession::class.java] }
        }
        val dir = File(activity.cacheDir, "reader-viewport")
        val title = "משפחה Family 2018"
        val chat = Snapshot(dir, title, "Asia/Jerusalem", true, File(dir, "chat.txt"), emptyList(), "fixture",
            0, List(200) { i ->
                ChatMessage(if (i % 2 == 0) "דנה" else "Alex " + "long name ".repeat(12),
                    if (i == 5 || i == 105) "target $i" else "ordinary $i", "10:00", 1000L, null)
            }, paths = emptyList(), skipped = emptyList())
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, 680.dp))
                    then DeviceConfigurationOverride.FontScale(scale)) {
                TeleDriveTheme(darkTheme = rtl, themeColor = ThemeColor.AUTO) {
                    CompositionLocalProvider(LocalResources provides resources,
                        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                        LocalMediaSharing provides rememberMediaSharing(vm)) {
                        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = 14.dp)) {
                            Reader(vm, chat)
                        }
                    }
                }
            }
        }
        fun icon(id: Int) = ui.onNodeWithContentDescription(resources.getString(id))
        fun waitFor(text: String) {
            ui.waitUntil(15_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(text).assertIsDisplayed()
        }
        waitFor("ordinary 199")
        waitFor(resources.getString(R.string.reader_read_only))
        val target = ui.onNodeWithContentDescription(resources.getString(R.string.reader_details_target, title))
        target.assertHasClickAction().assertHeightIsAtLeast(48.dp)
        val bounds = target.getUnclippedBoundsInRoot()
        assertTrue(bounds.width >= 96.dp)
        icon(R.string.cf_search).performClick()
        val field = ui.onNode(hasSetTextAction())
        field.assertIsFocused().performTextInput("target")
        icon(R.string.w_filters_sort).assertDoesNotExist()
        icon(R.string.w_by_date).assertIsDisplayed()
        waitFor("target 5")
        icon(R.string.reader_match_next).performClick()
        waitFor("target 105")
        field.performImeAction()
        icon(R.string.w_back).performClick()
        waitFor("target 105")
        icon(R.string.w_filters_sort).performClick()
        ui.onNodeWithText(resources.getString(R.string.cf_order)).performClick()
        ui.onNodeWithText(resources.getString(R.string.cf_newest)).performClick()
        ui.onNodeWithText(resources.getString(R.string.reader_apply)).assertIsDisplayed().performClick()
        ui.waitForIdle()
        icon(R.string.w_filters_sort).assertIsSelected()
        icon(R.string.cf_search).performClick()
        ui.onNode(hasSetTextAction()).assertTextContains("target")
        icon(R.string.w_back).performClick()
        ui.onNodeWithText("target 105").performTouchInput { longClick() }
        icon(R.string.rc_copy).assertIsDisplayed()
        icon(R.string.w_clear).performClick()
        target.assertIsDisplayed()
    }
}
