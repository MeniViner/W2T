package com.drdisagree.teledrive.presentation.gallery.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.components.glass.GlassBackdrop
import com.drdisagree.teledrive.presentation.components.glass.GlassStyles
import com.drdisagree.teledrive.presentation.components.glass.liquidGlass

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TabButtonRow(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    backdrop: GlassBackdrop?,
    compact: Boolean
) {
    Row(
        modifier = if (compact) Modifier else Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
    ) {
        labels.forEachIndexed { index, label ->
            val checked = index == selected
            ToggleButton(
                checked = checked,
                onCheckedChange = { onSelect(index) },
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    labels.lastIndex ->
                        ButtonGroupDefaults.connectedTrailingButtonShapes()

                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                contentPadding = PaddingValues(
                    horizontal = if (compact) COMPACT_TAB_PADDING else 4.dp,
                    vertical = 10.dp
                ),
                colors = if (backdrop != null) {
                    translucentToggleColors()
                } else {
                    ToggleButtonDefaults.toggleButtonColors()
                },
                modifier = (if (compact) Modifier else Modifier.weight(1f)).then(
                    if (backdrop != null && checked) {
                        Modifier.liquidGlass(
                            backdrop,
                            GlassStyles.indicator(MaterialTheme.colorScheme.secondaryContainer)
                        )
                    } else {
                        Modifier
                    }
                )
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = if (labels.size == 2) 2 else 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun translucentToggleColors(): ToggleButtonColors {
    val colors = ToggleButtonDefaults.toggleButtonColors()
    return colors.copy(
        containerColor = colors.containerColor.copy(alpha = TAB_ALPHA),
        checkedContainerColor = Color.Transparent,
        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer
    )
}

private val COMPACT_TAB_PADDING = 24.dp
private const val TAB_ALPHA = 0.4f
