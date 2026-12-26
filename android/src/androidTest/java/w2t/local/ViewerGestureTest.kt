package w2t.local

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import w2t.chat.MediaKind
import w2t.local.ui.*

@OptIn(ExperimentalTestApi::class)
class ViewerGestureTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private fun image(): ByteArray = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        for (x in 16..48) for (y in 16..48) bitmap.setPixel(x, y, android.graphics.Color.CYAN)
        check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, out))
        bitmap.recycle()
        out.toByteArray()
    }

    @Test fun downwardExitAfterPagingInEnglish() = surface(false)
    @Test fun upwardExitAfterPagingInHebrew() = surface(true)

    private fun surface(rtl: Boolean) {
        val bytes = image()
        var page by mutableIntStateOf(2)
        var closed by mutableIntStateOf(0)
        var shared = -1
        var saved = -1
        var generation by mutableIntStateOf(0)
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))
                then DeviceConfigurationOverride.FontScale(if (rtl) 1.6f else 1f)) {
                TeleDriveTheme(darkTheme = rtl) {
                    CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                        key(generation, page) {
                            if (closed == 0) PhotoSurface("key/$page", "image-$page", bytes, 0, false, false,
                                remember { ViewerActions() }, { page-- }, { page++ }, { closed++ },
                                { shared = page }, { saved = page }, { error("fixture decode failed") }, {})
                        }
                    }
                }
            }
        }
        fun photo() = ui.onNodeWithContentDescription("image-$page").assertIsDisplayed()
        val more = ui.onNodeWithContentDescription(ui.activity.getString(R.string.cp_more))
        val share = ui.onNodeWithText(ui.activity.getString(R.string.w_attachment_share))
        val save = ui.onNodeWithText(ui.activity.getString(R.string.rc_save))
        photo().performTouchInput { swipe(center, center + Offset(0f, 20.dp.toPx()), 550) }
        photo().performTouchInput { if (rtl) swipeRight() else swipeLeft() }
        ui.runOnIdle { assertEquals(3, page) }
        more.performClick()
        val anchor = more.fetchSemanticsNode()
        val item = share.assertIsDisplayed().fetchSemanticsNode()
        val delta = item.positionOnScreen - anchor.positionOnScreen
        // Popup lives in its own window. Relative-to-root coordinates would mask a full-page anchor.
        assertTrue(delta.y >= 0 && delta.y < anchor.size.height * 2.5f)
        assertTrue(abs(delta.x) < item.size.width)
        Espresso.pressBack()
        share.assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, closed) }
        more.performClick()
        share.performClick()
        more.performClick()
        save.performClick()
        ui.runOnIdle { assertEquals(3, saved); assertEquals(3, shared) }
        photo().performTouchInput {
            pinch(start0 = Offset(width * .4f, centerY), end0 = Offset(width * .15f, centerY),
                start1 = Offset(width * .6f, centerY), end1 = Offset(width * .85f, centerY))
        }
        ui.onNode(hasText("%", substring = true)).assertIsDisplayed()
        photo().performTouchInput { swipeUp() }
        photo().performTouchInput { swipeLeft() }
        ui.runOnIdle { assertEquals(0, closed); assertEquals(3, page); generation++ }
        photo().performTouchInput { if (rtl) swipeUp() else swipeDown() }
        ui.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun messageTimeStaysInsidePreviewInBothDirections() {
        val bytes = image()
        var rtl by mutableStateOf(true)
        var video by mutableStateOf(true)
        ui.setContent {
            TeleDriveTheme {
                CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    val kind = if (video) MediaKind.VIDEO else MediaKind.PHOTO
                    MessageBubble(false, false, GroupPosition.SINGLE, true, "Cosmo", "14:37",
                        onClick = {}, onLongClick = {}, isSelected = false, mediaKind = kind) {
                        MessageMediaContent(File(ui.activity.cacheDir, if (video) "clip.mp4" else "photo.jpg"),
                            bytes, 6000L, null, {}, false, setOf(kind), {}, timestamp = "14:37")
                    }
                }
            }
        }
        for (direction in listOf(true, false)) for (clip in listOf(true, false)) {
            ui.runOnIdle { rtl = direction; video = clip }
            val description = ui.activity.getString(if (clip) R.string.reader_video else R.string.reader_photo)
            val tile = ui.onNodeWithContentDescription(description, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            for (label in if (clip) listOf("14:37", "0:06") else listOf("14:37")) {
                val stamp = ui.onNode(hasText(label, substring = true), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue(stamp.left >= tile.left && stamp.right <= tile.right &&
                    stamp.top >= tile.top && stamp.bottom <= tile.bottom)
            }
        }
    }

    @Test fun transparentStickerLongPressAndSelectionDoNotOpenViewer() {
        val preview = image()
        val sticker = File(ui.activity.cacheDir, "STK-20240102-WA0001.webp")
        var selected by mutableStateOf(false)
        var opened = 0
        val toggle = { selected = !selected }
        ui.setContent {
            TeleDriveTheme {
                Box(Modifier.fillMaxSize()) {
                    MessageBubble(false, false, GroupPosition.SINGLE, true, "דנה", "12:34",
                        onClick = { if (selected) toggle() else opened++ }, onLongClick = toggle,
                        isSelected = selected, mediaKind = MediaKind.STICKER) {
                        MessageMediaContent(sticker, preview, null, null, { opened++ }, selected,
                            setOf(MediaKind.STICKER), toggle, timestamp = "12:34")
                        Text("caption")
                    }
                }
            }
        }
        val tile = ui.onNodeWithContentDescription(ui.activity.getString(R.string.reader_sticker), useUnmergedTree = true)
        tile.assertIsDisplayed().performTouchInput { longClick() }
        ui.onNodeWithText("caption").assertIsSelected()
        ui.onNodeWithText("12:34", substring = true).assertIsDisplayed()
        tile.performTouchInput { click() }
        ui.runOnIdle { assertFalse(selected); assertEquals(0, opened) }
    }
}
