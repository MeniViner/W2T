package com.drdisagree.teledrive.presentation.navigation

import org.jetbrains.compose.resources.StringResource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.nav_files
import com.drdisagree.teledrive.resources.nav_gallery
import com.drdisagree.teledrive.resources.nav_home
import com.drdisagree.teledrive.resources.nav_settings

import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.outlined.Forum
import com.drdisagree.teledrive.resources.nav_chats
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

val LocalOpenAccount = staticCompositionLocalOf<() -> Unit> { error("Account route unavailable") }
val LocalMediaLibrary = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
val LocalReadingChat = androidx.compose.runtime.compositionLocalOf { false }
val LocalChatSettings = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
val LocalChats = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

@Composable
internal fun visibleDestinations() = if (LocalChats.current == null)
    TopLevelDestination.entries.filterNot { it == TopLevelDestination.CHATS }
else listOf(TopLevelDestination.CHATS, TopLevelDestination.FILES, TopLevelDestination.SETTINGS)

enum class TopLevelDestination(
    val route: Route,
    val labelRes: StringResource,
    val icon: ImageVector,
    val selectedIcon: ImageVector
) {
    HOME(Route.Home, Res.string.nav_home, Icons.Outlined.Home, Icons.Filled.Home),
    FILES(
        Route.Files(),
        Res.string.nav_files,
        Icons.AutoMirrored.Outlined.InsertDriveFile,
        Icons.AutoMirrored.Filled.InsertDriveFile
    ),
    GALLERY(Route.Gallery, Res.string.nav_gallery, Icons.Outlined.Photo, Icons.Filled.Photo),
    CHATS(Route.Chats, Res.string.nav_chats, Icons.Outlined.Forum, Icons.Filled.Forum),
    SETTINGS(Route.Settings, Res.string.nav_settings, Icons.Outlined.Settings, Icons.Filled.Settings)
}
