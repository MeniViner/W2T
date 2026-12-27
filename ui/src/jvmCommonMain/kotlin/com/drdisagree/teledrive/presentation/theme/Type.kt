package com.drdisagree.teledrive.presentation.theme

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

private fun TextStyle.sized(size: Int): TextStyle = copy(fontSize = size.sp)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val TeleDriveTypography: Typography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.sized(28),
        displayLargeEmphasized = base.displayLargeEmphasized.sized(28),
        displayMedium = base.displayMedium.sized(28),
        displayMediumEmphasized = base.displayMediumEmphasized.sized(28),
        displaySmall = base.displaySmall.sized(28),
        displaySmallEmphasized = base.displaySmallEmphasized.sized(28),
        headlineLarge = base.headlineLarge.sized(28),
        headlineLargeEmphasized = base.headlineLargeEmphasized.sized(28),
        headlineMedium = base.headlineMedium.sized(28),
        headlineMediumEmphasized = base.headlineMediumEmphasized.sized(28),
        headlineSmall = base.headlineSmall.sized(20),
        headlineSmallEmphasized = base.headlineSmallEmphasized.sized(20),
        titleLarge = base.titleLarge.sized(20),
        titleLargeEmphasized = base.titleLargeEmphasized.sized(20),
        titleMedium = base.titleMedium.sized(16),
        titleMediumEmphasized = base.titleMediumEmphasized.sized(16),
        titleSmall = base.titleSmall.sized(14),
        titleSmallEmphasized = base.titleSmallEmphasized.sized(14),
        bodyLarge = base.bodyLarge.sized(16),
        bodyLargeEmphasized = base.bodyLargeEmphasized.sized(16),
        bodyMedium = base.bodyMedium.sized(14),
        bodyMediumEmphasized = base.bodyMediumEmphasized.sized(14),
        bodySmall = base.bodySmall.sized(12),
        bodySmallEmphasized = base.bodySmallEmphasized.sized(12),
        labelLarge = base.labelLarge.sized(14),
        labelLargeEmphasized = base.labelLargeEmphasized.sized(14),
        labelMedium = base.labelMedium.sized(12),
        labelMediumEmphasized = base.labelMediumEmphasized.sized(12),
        labelSmall = base.labelSmall.sized(12),
        labelSmallEmphasized = base.labelSmallEmphasized.sized(12)
    )
}
