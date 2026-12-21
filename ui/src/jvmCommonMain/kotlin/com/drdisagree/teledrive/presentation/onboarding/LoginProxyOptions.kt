package com.drdisagree.teledrive.presentation.onboarding

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.core.telegram.ProxyLink
import com.drdisagree.teledrive.domain.model.ProxyServer
import com.drdisagree.teledrive.presentation.components.ConfirmDialog
import com.drdisagree.teledrive.presentation.proxy.components.*
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import com.drdisagree.teledrive.presentation.settings.SettingsGroup
import com.drdisagree.teledrive.resources.*
import java.util.UUID
import org.jetbrains.compose.resources.stringResource

/** Edit a draft without running a network probe or changing an active login. */
@Composable
fun LoginProxyOptions(
    servers: List<ProxyServer>,
    enabled: Boolean,
    onUpdate: (List<ProxyServer>, Boolean) -> Unit
) {
    var editing by remember { mutableStateOf<ProxyServer?>(null) }
    var editor by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<ProxyServer?>(null) }
    fun save(server: ProxyServer) {
        val selected = servers.firstOrNull { it.isActive }?.id ?: server.id
        onUpdate((servers.filterNot { it.id == server.id } + server).map {
            it.copy(isActive = selected == it.id)
        }, enabled)
    }
    RoutingCard(enabled, servers.isNotEmpty(), { use ->
        if (use && servers.isEmpty()) editor = true else onUpdate(servers, use)
    })
    Spacer(Modifier.height(12.dp))
    SettingsGroup {
        add {
            SettingsClickRow(stringResource(Res.string.proxy_add), {
                editing = null
                editor = true
            }, icon = Icons.Filled.Add)
        }
        add {
            SettingsClickRow(stringResource(Res.string.proxy_paste_link), {
                importing = true
                invalid = false
            }, icon = Icons.Filled.ContentPaste)
        }
    }
    if (invalid) Text(stringResource(Res.string.proxy_link_not_recognised),
        Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
    SettingsGroup(stringResource(Res.string.proxy_saved)) {
        servers.forEach { server ->
            add {
                SettingsClickRow(
                    title = server.label,
                    subtitle = stringResource(Res.string.proxy_endpoint, typeLabel(server.type), server.host, server.port),
                    icon = if (server.isActive) Icons.Filled.RadioButtonChecked else Icons.Filled.RadioButtonUnchecked,
                    onClick = { onUpdate(servers.map { it.copy(isActive = it.id == server.id) }, enabled) },
                    trailing = {
                        Row {
                            IconButton(onClick = { editing = server; editor = true }) {
                                Icon(Icons.Filled.Edit, stringResource(Res.string.proxy_edit))
                            }
                            IconButton(onClick = { removing = server }) {
                                Icon(Icons.Filled.Delete, stringResource(Res.string.proxy_delete_action))
                            }
                        }
                    }
                )
            }
        }
    }
    if (editor) ProxyEditorSheet(editing, {
        save(it)
        editor = false
    }, { editor = false; editing = null })
    if (importing) ImportLinkSheet({ link ->
        importing = false
        val proxy = ProxyLink.parse(link)
        if (proxy == null) invalid = true else save(ProxyServer(
            UUID.randomUUID().toString(), proxy.host, proxy.type, proxy.host, proxy.port,
            proxy.username, proxy.password, proxy.secret
        ))
    }, { importing = false })
    removing?.let { target ->
        ConfirmDialog(
            title = stringResource(Res.string.proxy_delete_title),
            message = stringResource(Res.string.proxy_delete_message, target.label),
            confirmLabel = stringResource(Res.string.proxy_delete_action),
            destructive = true,
            onConfirm = {
                val remaining = servers.filterNot { it.id == target.id }
                if (target.isActive) {
                    // Selecting a replacement never implicitly enables a different route.
                    onUpdate(remaining.mapIndexed { i, proxy -> proxy.copy(isActive = i == 0) }, false)
                } else onUpdate(remaining, enabled)
                removing = null
            },
            onDismiss = { removing = null }
        )
    }
}
