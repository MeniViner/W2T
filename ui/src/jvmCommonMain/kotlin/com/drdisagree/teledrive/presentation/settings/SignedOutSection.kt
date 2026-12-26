package com.drdisagree.teledrive.presentation.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.drdisagree.teledrive.presentation.platform.LocalAppVersion
import com.drdisagree.teledrive.presentation.settings.sections.AppearanceSection
import com.drdisagree.teledrive.presentation.settings.sections.LocalSecurityControls
import com.drdisagree.teledrive.presentation.settings.sections.PlaybackSection
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.about_version
import com.drdisagree.teledrive.resources.local_settings_about
import com.drdisagree.teledrive.resources.local_settings_access
import com.drdisagree.teledrive.resources.local_settings_connection
import com.drdisagree.teledrive.resources.local_settings_files
import org.jetbrains.compose.resources.stringResource

val LocalChatAbout = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
/** A foreground request from Chats. Keep its source destination mounted during login. */
class AccountEntry(val open: () -> Boolean, val overlay: @Composable () -> Unit)
val LocalAccountEntry = staticCompositionLocalOf<AccountEntry?> { null }
val LocalAccountSection = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** Account-only sections must never construct a Telegram client while signed out. */
@Composable
internal fun SignedOutSection(
    section: SettingsSectionType,
    state: SettingsUiState,
    presenter: SettingsPresenter
) {
    val about = LocalChatAbout.current
    if (section == SettingsSectionType.ABOUT && about != null) return about()
    val saving = com.drdisagree.teledrive.presentation.navigation.LocalChatSettings.current
    if (section == SettingsSectionType.STORAGE && saving != null) {
        saving()
        return
    }
    val connect = LocalAccountSection.current
    if (connect != null && section in setOf(SettingsSectionType.ACCOUNT, SettingsSectionType.BACKUP)) {
        connect()
        return
    }
    when (section) {
        SettingsSectionType.APPEARANCE -> return AppearanceSection(state, presenter)
        SettingsSectionType.PLAYBACK -> return PlaybackSection(state, presenter)
        SettingsSectionType.SECURITY -> return LocalSecurityControls(state, presenter)
        SettingsSectionType.PERMISSIONS -> PermissionsSection(presenter.permissionChecker)
        else -> Unit
    }
    val explanation = when (section) {
        SettingsSectionType.PERMISSIONS -> Res.string.local_settings_access
        SettingsSectionType.STORAGE -> Res.string.local_settings_files
        SettingsSectionType.ABOUT -> Res.string.local_settings_about
        else -> Res.string.local_settings_connection
    }
    SettingsGroup {
        add {
            SettingsClickRow(
                title = if (section == SettingsSectionType.ABOUT) {
                    stringResource(Res.string.about_version, LocalAppVersion.current)
                } else stringResource(section.titleRes),
                subtitle = if (com.drdisagree.teledrive.presentation.navigation.LocalChatSettings.current == null) stringResource(explanation) else null,
                icon = section.icon,
                onClick = null
            )
        }
    }
}
