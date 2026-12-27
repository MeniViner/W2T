package com.drdisagree.teledrive.presentation.components.glass

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
fun GlassToolbarTitle(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier) { content() }
}
