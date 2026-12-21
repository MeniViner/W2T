package w2t.account

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.AppTheme
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import com.drdisagree.teledrive.presentation.applock.LockScreen
import com.drdisagree.teledrive.presentation.platform.DeviceOwnerGate
import com.drdisagree.teledrive.presentation.platform.LocalDeviceOwnerGate
import com.drdisagree.teledrive.presentation.settings.sections.LocalLockNow
import com.drdisagree.teledrive.presentation.theme.TeleDriveTheme
import org.koin.compose.koinInject

@Composable
fun ProtectedWorkspace(content: @Composable () -> Unit) {
    val repository = koinInject<SettingsRepository>()
    val prefs = repository.preferences.collectAsStateWithLifecycle(null).value ?: return
    val owner = LocalLifecycleOwner.current
    val lock = remember { WorkspaceLock() }
    var locked by remember { mutableStateOf(true) }
    val minutes by rememberUpdatedState(prefs.autoLockTimeoutMinutes)
    val gate = rememberStrictGate {
        lock.confirm()
        locked = false
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> lock.stop(SystemClock.elapsedRealtime())
                Lifecycle.Event.ON_START -> {
                    lock.start(SystemClock.elapsedRealtime(), minutes)
                    locked = lock.locked
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val lockNow: () -> Unit = { lock.lock(); locked = true }
    CompositionLocalProvider(LocalDeviceOwnerGate provides gate, LocalLockNow provides lockNow) {
        if (!prefs.appLockEnabled || !locked) {
            content()
        } else {
            val darkTheme = when (prefs.theme) {
                AppTheme.LIGHT -> false
                AppTheme.DARK -> true
                AppTheme.SYSTEM -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            TeleDriveTheme(darkTheme, prefs.themeColor, prefs.themeStyle, prefs.pureBlack) {
                LockScreen { lock.confirm(); locked = false }
            }
        }
    }
}

private class Challenge(val denied: (String?) -> Unit, val confirmed: () -> Unit)

/** The lock must fail closed on missing host, missing credential, cancellation or prompt errors. */
@Suppress("DEPRECATION")
@Composable
private fun rememberStrictGate(verified: () -> Unit): DeviceOwnerGate {
    val host = LocalContext.current as? FragmentActivity
    val unavailable = stringResource(R.string.account_lock_unavailable)
    var active by remember { mutableStateOf<Challenge?>(null) }
    val onVerified by rememberUpdatedState(verified)
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val challenge = active ?: return@rememberLauncherForActivityResult
        active = null
        if (it.resultCode == Activity.RESULT_OK) {
            onVerified()
            challenge.confirmed()
        } else challenge.denied(null)
    }
    return remember(host, unavailable) {
        DeviceOwnerGate { title, subtitle, deny, confirm ->
            if (host == null || host.isFinishing || host.isDestroyed) {
                deny(unavailable)
                return@DeviceOwnerGate
            }
            if (active != null) return@DeviceOwnerGate
            val challenge = Challenge(deny, confirm)
            active = challenge
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val methods = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    check(BiometricManager.from(host).canAuthenticate(methods) == BiometricManager.BIOMETRIC_SUCCESS)
                    val prompt = BiometricPrompt(host, ContextCompat.getMainExecutor(host),
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                if (active !== challenge || host.isDestroyed || host.isFinishing) return
                                active = null
                                onVerified()
                                confirm()
                            }
                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                if (active !== challenge) return
                                active = null
                                deny(errString.toString())
                            }
                        })
                    prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title)
                        .setSubtitle(subtitle).setAllowedAuthenticators(methods).build())
                } else {
                    val keyguard = checkNotNull(host.getSystemService(KeyguardManager::class.java))
                    check(keyguard.isDeviceSecure)
                    legacy.launch(checkNotNull(keyguard.createConfirmDeviceCredentialIntent(title, subtitle)))
                }
            } catch (_: Exception) {
                active = null
                deny(unavailable)
            }
        }
    }
}
