package w2t.account

import androidx.compose.foundation.layout.*
import w2t.local.ltrValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.runtime.saveable.rememberSaveable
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
    val enabled = networkEnabled && account.enabled
    val actions = account.controller
    val phase by actions.phase.collectAsStateWithLifecycle()
    val active by account.authenticated.collectAsStateWithLifecycle()
    val connection = chatConnection(enabled, phase, active != null)
    // Only a user action starts a client. Recomposition and recreation can mount the
    // existing session, including an automatic reconnect waiting for a code.
    var direct by rememberSaveable { mutableStateOf(false) }
    val entry = remember(account, enabled) {
        AccountEntry(open = {
            direct = enabled && actions.enterLogin()
            direct
        }, overlay = {
            if (direct) AccountSection(account, enabled, drive, direct = true)
        })
    }
    LaunchedEffect(phase, direct) {
        if (direct && actions.phase.value != Phase.CONNECTING) direct = false
    }
    val section: @Composable () -> Unit = { AccountSection(account, enabled, drive) }
    w2t.local.ui.ProvideConversationPhotos(account) {
        CompositionLocalProvider(
            LocalAccountSection provides section, LocalAccountEntry provides entry,
            LocalChatConnection provides connection, LocalLoginOnline provides loginOnline(enabled),
            content = content
        )
    }
}

@Composable
private fun AccountSection(
    account: AccountSession,
    enabled: Boolean,
    drive: @Composable (TdLibTelegramClient, TelegramUser) -> Unit,
    direct: Boolean = false
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val cloud = (context.applicationContext as? w2t.local.OfflineApplication)?.archive?.cloud
    val google = cloud?.google
    val activity = androidx.activity.compose.LocalActivity.current
    if (!direct && google != null && google.available && activity != null) {
        val user = google.store
        GoogleAccountRows(user?.email, google.busy, google.syncing, google.failed, google.missingAccount,
            google.mismatch, { google.login(activity) }, google::request, google::logout)
    }
    val actions = account.controller
    val phase by actions.phase.collectAsStateWithLifecycle()
    val form by actions.form.collectAsStateWithLifecycle()
    val active by account.authenticated.collectAsStateWithLifecycle()
    if (phase == Phase.CONNECTING) {
        val cancel = { if (actions.phase.value == Phase.CONNECTING) account.pause() }
        com.drdisagree.teledrive.presentation.SlidePage(cancel, secure = true, slide = !direct) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                TextButton(onClick = cancel) { Text(tr(android.R.string.cancel)) }
                key(form.step, form.qrMode) {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                        if (!LocalLoginOnline.current) Text(tr(R.string.a_network), Modifier.padding(horizontal = 16.dp))
                        if (form.working && form.step == com.drdisagree.teledrive.presentation.onboarding.OnboardingStep.API_CREDENTIALS) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(tr(R.string.a_connecting), Modifier.padding(16.dp))
                        } else AccountLogin(form, actions)
                    }
                }
            }
        }
    }
    if (direct) return
    var confirm by remember { mutableStateOf(false) }
    var editRoutes by remember { mutableStateOf(false) }
    var managing by rememberSaveable { mutableStateOf(false) }
    val previous = google?.hint?.caption().orEmpty()
    val current = active
    if (phase == Phase.AUTHENTICATED && current != null) {
        SettingsGroup(tr(R.string.v5_files)) {
            add {
                SettingsClickRow(
                    title = tr(R.string.account_connected),
                    subtitle = listOf(current.user.firstName, current.user.lastName).joinToString(" ").trim(),
                    onClick = null, icon = SettingsSectionType.ACCOUNT.icon
                )
            }
            add {
                SettingsClickRow(tr(R.string.v5_manage), { managing = !managing },
                    icon = Icons.Rounded.Settings, trailing = {
                        Icon(if (managing) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    })
            }
            add(visible = managing) {
                SettingsClickRow(tr(R.string.account_pause), account::pause, icon = Icons.Rounded.PauseCircle)
            }
            add(visible = managing) { SettingsClickRow(tr(R.string.account_logout), { confirm = true }, icon = Icons.AutoMirrored.Rounded.Logout) }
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
        SettingsGroup(tr(R.string.v5_files)) {
            add {
                SettingsClickRow(
                    title = tr(R.string.account_connect),
                    subtitle = listOfNotNull(form.error?.resolve() ?: status?.let { tr(it) },
                        previous.takeIf { it.isNotBlank() }?.let {
                            tr(R.string.v5_last, android.text.BidiFormatter.getInstance().unicodeWrap(it))
                        }).joinToString(" · ").ifBlank { tr(R.string.f_account_start) },
                    icon = SettingsSectionType.ACCOUNT.icon,
                    enabled = enabled && phase != Phase.LOCKED && phase != Phase.STOPPING,
                    onClick = { actions.enterLogin() }
                )
            }
            add { SettingsClickRow(tr(R.string.v5_offline), null, icon = Icons.Rounded.CloudOff) }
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
            message = tr(if (current == null) R.string.account_confirm_forget else R.string.f_account_exit),
            confirmLabel = action, destructive = true,
            onConfirm = { confirm = false; account.signOut() },
            onDismiss = { confirm = false }
        )
    }
}

@Composable
internal fun GoogleAccountRows(
    email: String?, busy: Boolean, syncing: Boolean, failed: Boolean, missing: Boolean,
    mismatch: Boolean, login: () -> Unit, retry: () -> Unit, logout: () -> Unit
) {
    var confirmExit by remember(email, busy) { mutableStateOf(false) }
    if (confirmExit && email != null && !busy) {
        ConfirmDialog(title = tr(R.string.google_exit_title), message = tr(R.string.google_exit_message, ltrValue(email)),
            confirmLabel = tr(R.string.v5_exit), destructive = true,
            onConfirm = { confirmExit = false; logout() }, onDismiss = { confirmExit = false })
    }
    val showFailure = failed && !busy && !syncing && !missing && !mismatch
    SettingsGroup(tr(R.string.v5_chats)) {
        add {
            SettingsClickRow(
                title = if (email == null) tr(R.string.google_connect) else android.text.BidiFormatter.getInstance().unicodeWrap(email),
                subtitle = if (showFailure) null else tr(when {
                    missing -> R.string.google_missing
                    failed && email == null -> R.string.google_sign_in_failed
                    mismatch -> R.string.google_mismatch
                    syncing -> R.string.google_progress
                    failed -> R.string.google_retry
                    email == null -> R.string.google_consent
                    else -> R.string.google_text
                }),
                enabled = !busy,
                icon = Icons.Rounded.AccountCircle,
                onClick = if (email == null && !showFailure) login else null
            )
        }
        add(visible = showFailure) {
            w2t.local.ArchiveError(tr(if (email == null) R.string.google_sign_in_failed else R.string.google_retry),
                tr(R.string.chat_retry), if (email == null) login else retry)
        }
        add(visible = email != null) {
            SettingsClickRow(tr(R.string.v5_exit), { confirmExit = true }, enabled = !busy,
                icon = Icons.AutoMirrored.Rounded.Logout)
        }
        add(visible = busy || syncing) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
    }
}
