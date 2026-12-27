package com.drdisagree.teledrive.presentation.settings

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.FilterChip
import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.resources.language_hebrew
import com.drdisagree.teledrive.resources.language_english
import com.drdisagree.teledrive.resources.language_system
import com.drdisagree.teledrive.resources.settings_language
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.components.IconTooltip
import com.drdisagree.teledrive.presentation.components.VerticalScrollbar
import com.drdisagree.teledrive.presentation.components.glass.GlassScaffold
import com.drdisagree.teledrive.presentation.navigation.LocalBottomBarInset
import com.drdisagree.teledrive.presentation.platform.LocalPlatformCapabilities
import com.drdisagree.teledrive.presentation.settings.components.SectionRow
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.common_back
import com.drdisagree.teledrive.resources.settings
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: (() -> Unit)?,
    onOpenSection: (SettingsSectionType) -> Unit
) {
    val scrollState = rememberScrollState()
    val chatSettings = com.drdisagree.teledrive.presentation.navigation.LocalChatSettings.current

    GlassScaffold(
        topBar = {
            ArchiveTopBar(
                title = {
                    Text(stringResource(Res.string.settings), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
                actions = {
                    if (chatSettings != null) {
                        val about = SettingsSectionType.ABOUT
                        IconButton(onClick = { onOpenSection(about) }) {
                            Icon(about.icon, stringResource(about.titleRes))
                        }
                    }
                },
                navigationIcon = {
                    onBack?.let {
                        IconTooltip(label = stringResource(Res.string.common_back)) {
                            ArchiveNavigationButton(onClick = it) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(Res.string.common_back)
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Box {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = padding.calculateTopPadding())
                    .verticalScroll(scrollState)
            ) {
                Spacer(Modifier.height(8.dp))
                val capabilities = LocalPlatformCapabilities.current
                val hiddenSections = buildSet {
                    if (chatSettings != null) addAll(listOf(SettingsSectionType.BACKUP,
                        SettingsSectionType.PLAYBACK,
                        SettingsSectionType.ADVANCED, SettingsSectionType.NOTIFICATIONS,
                        SettingsSectionType.PERMISSIONS, SettingsSectionType.ABOUT))
                    if (!capabilities.supportsAutoBackup) add(SettingsSectionType.BACKUP)
                    if (!capabilities.requiresPermissions) add(SettingsSectionType.PERMISSIONS)
                }
                SECTION_GROUPS
                    .map { group -> group.filterNot { it in hiddenSections } }
                    .filter { it.isNotEmpty() }
                    .forEachIndexed { index, group ->
                        if (index > 0) Spacer(Modifier.height(GROUP_GAP))
                        SettingsGroup {
                            group.forEach { section ->
                                add { SectionRow(section = section, onClick = { onOpenSection(section) }) }
                            }
                        }
                    }
                Spacer(
                    Modifier.height(
                        24.dp + padding.calculateBottomPadding() + LocalBottomBarInset.current
                    )
                )
            }
            VerticalScrollbar(scrollState, PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()))
        }
    }
}

private val SECTION_GROUPS = listOf(
    listOf(SettingsSectionType.ACCOUNT, SettingsSectionType.BACKUP, SettingsSectionType.STORAGE),
    listOf(
        SettingsSectionType.APPEARANCE,
        SettingsSectionType.PLAYBACK,
        SettingsSectionType.NOTIFICATIONS
    ),
    listOf(
        SettingsSectionType.SECURITY,
        SettingsSectionType.PERMISSIONS,
        SettingsSectionType.ADVANCED
    ),
    listOf(SettingsSectionType.ABOUT)
)

private val GROUP_GAP = 16.dp

class AppLanguageRow(
    val effective: AppLanguage,
    val systemDefault: Boolean,
    val openSystem: () -> Boolean,
    val select: (AppLanguage) -> Unit
)

val LocalAppLanguageRow = staticCompositionLocalOf<AppLanguageRow?> { null }

@Composable
internal fun LanguageRow(language: AppLanguageRow, inline: Boolean = false) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val options = listOf(
        AppLanguage.HEBREW to stringResource(Res.string.language_hebrew),
        AppLanguage.ENGLISH to stringResource(Res.string.language_english)
    )
    val name = options.first { it.first == language.effective }.second
    val label = if (language.systemDefault) stringResource(Res.string.language_system) + " · " + name else name
    Column {
        SectionRow(Icons.Filled.Language, stringResource(Res.string.settings_language), if (inline) null else label) {
            expanded = !expanded && (inline || !language.openSystem())
        }
        if (expanded) FlowRow(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (choice, text) ->
                FilterChip(
                    selected = choice == language.effective,
                    onClick = { expanded = false; language.select(choice) },
                    label = { Text(text) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}
