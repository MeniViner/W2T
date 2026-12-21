package w2t.account

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.onboarding.LoginProxyOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LoginRouteDialog(store: LoginRouteStore, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<LoginRoutes?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(store) {
        try { draft = withContext(Dispatchers.IO) { store.read() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    com.drdisagree.teledrive.presentation.SlidePage({ if (!busy) dismiss() }, secure = true) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                val current = draft
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = dismiss, enabled = !busy) { Text(stringResource(android.R.string.cancel)) }
                    Button(enabled = current != null && !busy, onClick = {
                        if (current != null && !busy) {
                            busy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { store.write(current) }
                                    dismiss()
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { failed = true }
                                finally { busy = false }
                            }
                        }
                    }) { Text(stringResource(android.R.string.ok)) }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.account_proxy), Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.headlineMedium)
                    Text(stringResource(R.string.account_proxy_init), Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    if (failed) Text(stringResource(R.string.account_proxy_error), Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.error)
                    if (busy || (current == null && !failed)) LinearProgressIndicator()
                    if (current != null && !busy) LoginProxyOptions(current.servers, current.enabled) { servers, enabled ->
                        try {
                            draft = LoginRoutes(servers, enabled)
                            failed = false
                        } catch (_: IllegalArgumentException) { failed = true }
                    }
                }
            }
        }
    }
}
