package w2t.local

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import w2t.account.ChatConnection

@OptIn(ExperimentalTestApi::class)
class EmptyChatsViewportTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun narrowLargeDark() = exercise(360, 1.6f)
    @Test fun phoneLight() = exercise(411, 1f)

    private fun exercise(width: Int, scale: Float) {
        var imports = 0
        var starts = 0
        val connection = mutableStateOf(ChatConnection.LOCAL)
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, 600.dp))
                then DeviceConfigurationOverride.FontScale(scale)) {
                TeleDriveTheme(darkTheme = scale > 1f) {
                    EmptyChats(connection.value, true, connection.value == ChatConnection.CONNECTED, false, 0, { imports++ }, { starts++ })
                }
            }
        }
        val connect = hasText("Connect to Telegram") or hasText("חיבור לטלגרם")
        val picker = hasText("Import chat") or hasText("ייבוא שיחה")
        ui.onAllNodes(picker).assertCountEquals(1)
        ui.onNode(connect).performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle { connection.value = ChatConnection.CONNECTED }
        ui.onNode(connect).assertDoesNotExist()
        ui.onNode(picker).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, starts)
        assertEquals(1, imports)
    }
}
