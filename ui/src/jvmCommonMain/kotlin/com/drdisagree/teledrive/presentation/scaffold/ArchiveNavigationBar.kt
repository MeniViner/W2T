package com.drdisagree.teledrive.presentation.scaffold

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.drdisagree.teledrive.presentation.navigation.BottomBarHeight
import com.drdisagree.teledrive.presentation.navigation.TopLevelDestination
import com.drdisagree.teledrive.presentation.navigation.visibleDestinations
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ArchiveNavigationBar(selectedIndex: Int, navigate: (TopLevelDestination) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        NavigationBar(
            modifier = Modifier.navigationBarsPadding().height(BottomBarHeight),
            windowInsets = WindowInsets(0),
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            visibleDestinations().forEachIndexed { index, destination ->
                val selected = selectedIndex == index
                NavigationBarItem(
                    selected = selected,
                    onClick = { if (!selected) navigate(destination) },
                    icon = { Icon(if (selected) destination.selectedIcon else destination.icon, null) },
                    label = { Text(stringResource(destination.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }
    }
}
