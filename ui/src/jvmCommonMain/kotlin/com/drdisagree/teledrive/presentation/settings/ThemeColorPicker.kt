package com.drdisagree.teledrive.presentation.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.domain.model.ThemeStyle
import com.drdisagree.teledrive.presentation.components.HorizontalScrollbar
import com.drdisagree.teledrive.presentation.components.wheelToHorizontalScroll
import com.drdisagree.teledrive.presentation.settings.components.ThemeColorTile
import com.drdisagree.teledrive.presentation.theme.paletteStyle
import com.drdisagree.teledrive.presentation.theme.platformColorScheme
import com.drdisagree.teledrive.presentation.theme.seedColor
import com.materialkolor.rememberDynamicColorScheme

@Composable
fun ThemeColorPicker(
    colors: List<ThemeColor>,
    labels: Map<ThemeColor, String>,
    selected: ThemeColor,
    style: ThemeStyle,
    onSelect: (ThemeColor) -> Unit
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = colors.indexOf(selected).coerceAtLeast(0)
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val count = (maxWidth / 80.dp).toInt().coerceAtLeast(1)
            val width = (maxWidth - 4.dp * (count - 1)) / count
            LazyRow(
                state = listState,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth().wheelToHorizontalScroll(listState)
            ) {
                items(colors, key = { it.name }) { color ->
                    ThemeColorTile(
                        scheme = previewScheme(color, style),
                        label = labels[color].orEmpty(),
                        selected = color == selected,
                        tileWidth = width,
                        onClick = { onSelect(color) }
                    )
                }
            }
        }
        HorizontalScrollbar(listState)
    }
}

@Composable
internal fun previewScheme(color: ThemeColor, style: ThemeStyle): ColorScheme {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val system = if (color == ThemeColor.AUTO) platformColorScheme(dark) else null
    return system?.takeIf { style == ThemeStyle.VIBRANT }
        ?: rememberDynamicColorScheme(
            seedColor = system?.primary ?: color.seedColor,
            isDark = dark,
            style = style.paletteStyle
        )

}
