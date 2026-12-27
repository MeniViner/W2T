package com.drdisagree.teledrive.presentation.theme

import androidx.compose.ui.graphics.luminance
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.domain.model.ThemeStyle
import com.materialkolor.rememberDynamicColorScheme

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TeleDriveTheme(
    darkTheme: Boolean = systemDarkTheme(),
    themeColor: ThemeColor? = null,
    themeStyle: ThemeStyle = ThemeStyle.VIBRANT,
    pureBlack: Boolean = false,
    content: @Composable () -> Unit
) {
    val useSystem = themeColor == null || themeColor == ThemeColor.AUTO
    val system = if (useSystem) platformColorScheme(darkTheme) else null
    val baseScheme = system?.takeIf { themeStyle == ThemeStyle.VIBRANT }
        ?: rememberDynamicColorScheme(
            seedColor = system?.primary ?: (themeColor ?: ThemeColor.BLUE).seedColor,
            isDark = darkTheme,
            style = themeStyle.paletteStyle
        )
    val colorScheme = if (darkTheme && pureBlack) baseScheme.toPureBlack() else baseScheme

    PlatformThemeSideEffects(darkTheme)

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        typography = TeleDriveTypography,
        shapes = TeleDriveShapes,
        content = content
    )
}

/** Prefer secondary text unless the selected palette loses contrast on an outgoing bubble. */
fun androidx.compose.material3.ColorScheme.outgoingTimeColor(): androidx.compose.ui.graphics.Color {
    val text = onSurfaceVariant.luminance() + 0.05f
    val background = primaryContainer.luminance() + 0.05f
    return if (maxOf(text, background) / minOf(text, background) >= 4.5f) onSurfaceVariant else onPrimaryContainer
}
