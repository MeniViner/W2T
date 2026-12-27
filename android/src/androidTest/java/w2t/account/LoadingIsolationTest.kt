package w2t.account

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.presentation.settings.SettingsGroup
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import w2t.cloud.BackupRow
import w2t.cloud.LookupProgress

class LoadingIsolationTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun signOutAndRetryRemainSeparateAcrossPaletteChanges() {
        var color by mutableStateOf(ThemeColor.BLUE)
        var checking by mutableStateOf(true)
        var exits = 0
        var retries = 0
        val email = "oren@example.org"
        val app = ui.activity.applicationContext
        ui.setContent {
            TeleDriveTheme(themeColor = color, darkTheme = false) {
                Surface {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
                        GoogleAccountRows(email, false, false, false, false, false, {}, {}, { exits++ })
                        SettingsGroup(app.getString(R.string.v5_files)) {
                            add {
                                if (checking) LookupProgress()
                                else BackupRow(app.getString(R.string.chat_lookup_failed), null, Icons.Rounded.CloudOff,
                                    app.getString(R.string.v5_retry)) { retries++; checking = true }
                            }
                        }
                    }
                }
            }
        }
        fun shot(name: String): Bitmap {
            ui.waitForIdle()
            val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
            app.openFileOutput("qa-account-$name.png", 0).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        val blue = shot("blue")
        ui.runOnIdle { color = ThemeColor.TEAL }
        val teal = shot("teal")
        assertFalse(blue.sameAs(teal))
        ui.onNodeWithText(email, substring = true).performTouchInput { click() }
        ui.runOnIdle { assertEquals(0, exits) }
        ui.onNodeWithText(app.getString(R.string.v5_exit)).assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(0, exits) }
        ui.onNodeWithText(app.getString(R.string.google_exit_title)).assertIsDisplayed()
        ui.onNode(hasText(app.getString(R.string.v5_exit)) and hasAnyAncestor(isDialog())).performClick()
        ui.runOnIdle { assertEquals(1, exits); assertEquals(0, retries); checking = false }
        ui.onNodeWithText(app.getString(R.string.v5_retry)).performScrollTo().performClick()
        ui.onNodeWithText(app.getString(R.string.v5_check)).assertExists()
        ui.runOnIdle { assertEquals(1, retries); assertEquals(1, exits) }
    }
}
