package w2t.cloud

import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.media.MediaByteSource
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Inspects the two real OS windows, not screenshots. No account, preferences or personal media. */
@androidx.annotation.OptIn(UnstableApi::class)
class VideoWindowTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private var clip: File? = null
    @After fun cleanup() { clip?.delete() }
    private fun synthetic() = shortClip(File.createTempFile("viewer", ".mp4", ui.activity.cacheDir).also { clip = it })

    private val Window.isProtected get() = attributes.flags and FLAG_SECURE != 0

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        val group = this@tree as? ViewGroup ?: return@sequence
        for (i in 0 until group.childCount) yieldAll(group.getChildAt(i).tree())
    }

    private fun modal() = WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.tree() }
        .filterIsInstance<DialogWindowProvider>().singleOrNull()?.window
    private fun video() = modal()?.decorView?.tree()?.filterIsInstance<PlayerView>()?.singleOrNull()
    private fun verify(expected: Boolean) = ui.runOnIdle {
        assertEquals(expected, ui.activity.window.isProtected)
        assertEquals(expected, checkNotNull(modal()).isProtected)
    }
    private fun waitForVideo() {
        ui.waitUntil(15_000) { ui.runOnUiThread { (video()?.player?.duration ?: 0L) > 0L } }
        ui.runOnIdle { assertTrue(video()?.videoSurfaceView is TextureView) }
    }

    @Test fun localClipInheritsProtectionOnPlayPauseBackgroundRestoreAndExit() {
        val file = synthetic()
        var visible by mutableStateOf(true)
        var policy by mutableStateOf(false)
        val restore = StateRestorationTester(ui)
        restore.setContent {
            TeleDriveTheme(darkTheme = true) {
                CompositionLocalProvider(LocalVideoWindowSecure provides policy) {
                    if (visible) LocalVideoPlayer(file, { visible = false }, {}, {})
                }
            }
        }
        waitForVideo()
        verify(false)
        for ((block, lock, page) in listOf(
            Triple(true, false, false), Triple(false, false, false), Triple(false, true, false),
            Triple(false, false, true), Triple(false, false, false)
        )) {
            val secure = block || lock || page
            ui.runOnIdle {
                if (secure) ui.activity.window.addFlags(FLAG_SECURE)
                else ui.activity.window.clearFlags(FLAG_SECURE)
                policy = secure
                checkNotNull(video()?.player).apply { seekTo(0); play() }
            }
            verify(secure)
            ui.runOnIdle { checkNotNull(video()?.player).apply { pause(); seekTo(750L) } }
            verify(secure)
            if (lock || block) {
                restore.emulateSavedInstanceStateRestore()
                waitForVideo()
                ui.runOnIdle { assertTrue(checkNotNull(video()?.player).currentPosition >= 700L) }
                verify(secure)
            }
            ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            verify(secure)
            val old = ui.runOnIdle { checkNotNull(video()).also { assertFalse(checkNotNull(it.player).playWhenReady) } }
            ui.onNodeWithContentDescription(ui.activity.getString(R.string.w_back)).performClick()
            ui.onNode(isDialog()).assertDoesNotExist()
            ui.runOnIdle {
                assertNull(old.player)
                assertEquals(secure, ui.activity.window.isProtected)
                visible = true
            }
            waitForVideo()
            verify(secure)
        }
        // Inherit must also honor a secure parent independently of the W2T preference signal.
        ui.runOnIdle { visible = false }
        ui.waitForIdle()
        ui.runOnIdle { ui.activity.window.addFlags(FLAG_SECURE); visible = true }
        verify(true)
    }

    @Test fun failedRangeRetryAndDismissalInterruptBlockedRead() {
        val bytes = synthetic().readBytes()
        val offline = AtomicBoolean(true)
        val stalled = AtomicBoolean(false)
        val blocked = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        var visible by mutableStateOf(true)
        var secure by mutableStateOf(false)
        fun source() = object : MediaByteSource {
            override suspend fun size() = bytes.size.toLong()
            override suspend fun read(position: Long, count: Int): ByteArray {
                if (offline.get()) throw IOException("offline")
                if (stalled.get()) {
                    blocked.set(true)
                    try { awaitCancellation() } finally { cancelled.set(true) }
                }
                return bytes.copyOfRange(position.toInt(), minOf(bytes.size, position.toInt() + count))
            }
            override fun close() = Unit
        }
        ui.setContent {
            TeleDriveTheme {
                CompositionLocalProvider(LocalVideoWindowSecure provides secure) {
                    if (visible) StreamPlayer("synthetic.mp4", { source() }, { visible = false })
                }
            }
        }
        val retry = ui.activity.getString(R.string.chat_retry)
        ui.waitUntil(30_000) { ui.onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        verify(false)
        offline.set(false)
        ui.onNodeWithText(retry).performClick()
        waitForVideo()
        verify(false)
        ui.runOnIdle { visible = false }
        ui.waitForIdle()
        ui.runOnIdle {
            ui.activity.window.addFlags(FLAG_SECURE)
            secure = true
            stalled.set(true)
            visible = true
        }
        ui.waitUntil(10_000) { blocked.get() }
        val more = ui.activity.getString(R.string.cp_more)
        ui.onNodeWithContentDescription(more).assertIsDisplayed().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.rc_save)).assertIsNotEnabled()
        ui.onNodeWithText(ui.activity.getString(R.string.v5_info)).assertIsEnabled()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        assertFalse(cancelled.get())
        verify(true)
        ui.runOnIdle { assertEquals(Player.STATE_BUFFERING, checkNotNull(video()?.player).playbackState) }
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.w_back)).performClick()
        ui.waitUntil(5_000) { cancelled.get() }
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.runOnIdle { assertTrue(ui.activity.window.isProtected) }
    }
}
