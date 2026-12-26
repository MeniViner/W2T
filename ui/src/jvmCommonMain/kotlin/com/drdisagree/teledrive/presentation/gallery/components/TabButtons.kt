package com.drdisagree.teledrive.presentation.gallery.components

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Dp
import com.drdisagree.teledrive.presentation.components.glass.GlassBackdrop

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TabButtons(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    backdrop: GlassBackdrop?,
    compact: Boolean
) {
    if (backdrop == null) {
        TabButtonRow(labels, selected, onSelect, null, compact)
        return
    }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        TabButtonRow(labels, selected, onSelect, backdrop, compact)
    }
}
