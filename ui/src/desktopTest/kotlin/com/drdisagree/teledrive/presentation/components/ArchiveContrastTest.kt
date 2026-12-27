package com.drdisagree.teledrive.presentation.components

import com.drdisagree.teledrive.presentation.theme.outgoingTimeColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.domain.model.ThemeStyle
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import org.junit.Rule
import org.junit.Test

class ArchiveContrastTest {
    @get:Rule val ui = createComposeRule()

    @Test fun archiveTextPairsMeetNormalTextContrast() {
        val failures = mutableSetOf<String>()
        ui.setContent {
            for (color in ThemeColor.entries) {
                for (style in ThemeStyle.entries) {
                    for (mode in 0..2) {
                        TeleDriveTheme(mode != 0, color, style, mode == 2) {
                            with(MaterialTheme.colorScheme) {
                                listOf(onSurface to surface, onSurface to surfaceContainer,
                                    onSurfaceVariant to surfaceContainerHigh, outgoingTimeColor() to primaryContainer,
                                    onPrimaryContainer to primaryContainer, onErrorContainer to errorContainer,
                                    onPrimary to primary, inverseOnSurface to inverseSurface
                                ).forEachIndexed { index, (text, background) ->
                                    val a = text.luminance() + 0.05f
                                    val b = background.luminance() + 0.05f
                                    if (maxOf(a,b) / minOf(a,b) < 4.5f) failures.add("$color/$style/$mode pair $index")
                                }
                            }
                        }
                    }
                }
            }
        }
        ui.runOnIdle { check(failures.isEmpty()) { failures.take(8).toString() } }
    }
}
