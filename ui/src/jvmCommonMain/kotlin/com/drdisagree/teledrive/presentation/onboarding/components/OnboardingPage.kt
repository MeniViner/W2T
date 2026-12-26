package com.drdisagree.teledrive.presentation.onboarding.components

import com.drdisagree.teledrive.presentation.onboarding.LocalAccountForm
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.onboarding.PAGE_PADDING

@Composable
internal fun OnboardingPage(
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    title: String,
    description: String,
    content: @Composable ColumnScope.() -> Unit
) {
    val compact = LocalAccountForm.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 20.dp else PAGE_PADDING,
                vertical = if (compact) 8.dp else PAGE_VERTICAL_PADDING)
    ) {
        if (!compact) {
            HeroShape(icon = icon, iconPainter = iconPainter)
            Spacer(Modifier.height(24.dp))
        }
        StepTitle(title = title, description = description)
        Spacer(Modifier.height(if (compact) 14.dp else 28.dp))
        content()
    }
}

private val PAGE_VERTICAL_PADDING = 24.dp
