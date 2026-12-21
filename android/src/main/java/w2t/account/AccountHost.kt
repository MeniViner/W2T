package w2t.account

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.telegram.TdLibTelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.presentation.components.ConfirmDialog
import com.drdisagree.teledrive.presentation.common.resolve
import com.drdisagree.teledrive.presentation.onboarding.AccountLogin
import com.drdisagree.teledrive.presentation.settings.*

@Composable
fun AccountHost(
    account: AccountSession,
    networkEnabled: Boolean,
    drive: @Composable (TdLibTelegramClient, TelegramUser) -> Unit,
    content: @Composable () -> Unit
) {
    val section: @Composable () -> Unit = {
        AccountSection(account, networkEnabled && account.enabled, drive)
    }
    CompositionLocalProvider(LocalAccountSection provides section, content = content)
}

@Composable
private fun AccountSection(
    account: AccountSession,
    enabled: Boolean,
    drive: @Composable (TdLibTelegramClient, TelegramUser) -> Unit
) {
    val actions = account.controller
    val phase by actions.phase.collectAsStateWithLifecycle()
    val form by actions.form.collectAsStateWithLifecycle()
    val active by account.authenticated.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    var editRoutes by remember { mutableStateOf(false) }
    val current = active
    if (phase == Phase.AUTHENTICATED && current != null) {
        SettingsGroup {
            add {
                SettingsClickRow(
                    title = tr(R.string.account_connected),
                    subtitle = listOf(current.user.firstName, current.user.lastName).joinToString(" ").trim(),
                    onClick = null, icon = SettingsSectionType.ACCOUNT.icon
                )
            }
            add {
                SettingsClickRow(tr(R.string.account_pause), account::pause, icon = Icons.Rounded.PauseCircle)
            }
            add { SettingsClickRow(tr(R.string.account_logout), { confirm = true }, icon = Icons.Rounded.Logout) }
        }
        key(current) { drive(current.client, current.user) }
    } else {
        val status = when {
            !enabled -> R.string.account_offline
            phase == Phase.PAUSED -> R.string.account_paused
            phase == Phase.LOCKED -> R.string.account_locked
            phase == Phase.FAILED -> R.string.account_failed
            phase == Phase.STOPPING -> R.string.account_closing
            else -> null
        }
        SettingsGroup {
            add {
                SettingsClickRow(
                    title = tr(R.string.account_connect),
                    subtitle = form.error?.resolve() ?: status?.let { tr(it) } ?: tr(R.string.w_connect_backup),
                    icon = SettingsSectionType.ACCOUNT.icon,
                    enabled = enabled && phase != Phase.LOCKED && phase != Phase.STOPPING,
                    onClick = actions::connect
                )
            }
            add(visible = enabled && phase in setOf(Phase.LOCAL, Phase.PAUSED, Phase.FAILED)) {
                SettingsClickRow(tr(R.string.account_proxy), { editRoutes = true }, icon = Icons.Rounded.Public)
            }
            add(visible = phase in setOf(Phase.PAUSED, Phase.LOCKED, Phase.FAILED)) {
                SettingsClickRow(tr(R.string.account_forget), { confirm = true })
            }
        }
    }
    if (editRoutes && enabled) LoginRouteDialog(account.routes) { editRoutes = false }
    if (confirm) {
        val action = tr(if (current == null) R.string.account_forget else R.string.account_logout)
        ConfirmDialog(
            title = action,
            message = tr(if (current == null) R.string.account_confirm_forget else R.string.account_confirm_logout),
            confirmLabel = action, destructive = true,
            onConfirm = { confirm = false; account.signOut() },
            onDismiss = { confirm = false }
        )
    }
    if (phase == Phase.CONNECTING) {
        com.drdisagree.teledrive.presentation.SlidePage(account::pause, secure = true) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().imePadding()) {
                    TextButton(onClick = account::pause) { Text(tr(android.R.string.cancel)) }
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                        AccountLogin(form, actions)
                    }
                }
            }
        }
    }
}
