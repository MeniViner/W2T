package w2t.account

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.drdisagree.teledrive.core.telegram.TelegramClient

internal enum class ChatConnection {
    DISABLED, LOCAL, RESUME, PAUSED, RETRY, LOCKED, CHANGING, CONNECTED
}

internal fun chatConnection(enabled: Boolean, phase: Phase, active: Boolean): ChatConnection = when {
    !enabled -> ChatConnection.DISABLED
    active && phase == Phase.AUTHENTICATED -> ChatConnection.CONNECTED
    active || phase == Phase.AUTHENTICATED || phase == Phase.STOPPING -> ChatConnection.CHANGING
    phase == Phase.CONNECTING -> ChatConnection.RESUME
    phase == Phase.PAUSED -> ChatConnection.PAUSED
    phase == Phase.LOCKED -> ChatConnection.LOCKED
    phase == Phase.FAILED -> ChatConnection.RETRY
    else -> ChatConnection.LOCAL
}

internal fun <C : TelegramClient> AccountController<C>.enterLogin(): Boolean {
    if (phase.value in setOf(Phase.LOCAL, Phase.PAUSED, Phase.FAILED)) connect()
    return phase.value == Phase.CONNECTING
}

internal val LocalChatConnection = compositionLocalOf { ChatConnection.DISABLED }
internal val LocalLoginOnline = compositionLocalOf { true }

// Display only. Backup's unmetered-network policy is separate from sign-in.
@Composable
internal fun loginOnline(enabled: Boolean): Boolean {
    val context = LocalContext.current
    if (!enabled) return false
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
    fun currentNetwork() = manager.getNetworkCapabilities(manager.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    val online by produceState(currentNetwork(), manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            override fun onLost(network: Network) { value = currentNetwork() }
        }
        manager.registerDefaultNetworkCallback(callback)
        awaitDispose { manager.unregisterNetworkCallback(callback) }
    }
    return online
}
