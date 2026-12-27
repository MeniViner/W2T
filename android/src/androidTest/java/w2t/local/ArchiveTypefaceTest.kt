package w2t.local

import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ArchiveTypefaceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun hebrewTextUsesBundledWeights() {
        val resolved = mutableListOf<Typeface>()
        ui.setContent {
            TeleDriveTheme(darkTheme = false) {
                val resolver = LocalFontFamilyResolver.current
                val type = MaterialTheme.typography
                val faces = listOf(type.bodyLarge, type.titleMedium, type.titleLarge).map {
                    resolver.resolve(it.fontFamily, it.fontWeight ?: FontWeight.Normal).value as Typeface
                }
                SideEffect {
                    resolved.clear()
                    resolved.addAll(faces)
                }
            }
        }
        ui.runOnIdle {
            fun measure(face: Typeface) = Paint().apply {
                typeface = face
                textSize = 64f
            }.measureText("שיחות וקבצים • הגדרות החשבון")
            assertEquals(3, resolved.size)
            listOf("regular", "medium", "bold").forEachIndexed { i, name ->
                val expected = Typeface.createFromAsset(ui.activity.assets,
                    "composeResources/com.drdisagree.teledrive.resources/font/heebo_$name.ttf")
                assertEquals(measure(expected), measure(resolved[i]), 0.01f)
                if (android.os.Build.VERSION.SDK_INT >= 28)
                    assertEquals(listOf(400, 500, 700)[i], resolved[i].weight)
            }
        }
    }
}
