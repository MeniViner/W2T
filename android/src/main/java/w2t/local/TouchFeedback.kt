package w2t.local

import android.content.SharedPreferences
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.settings.SettingsSwitchRow

/** Keep this preference on the device. Compose delegates to the Android view,
 * so a system-level opt-out always wins. Long presses already give feedback
 * through combinedClickable; adding another pulse there would double it. */
internal class TouchFeedback(
    private val prefs: SharedPreferences,
    private val platform: HapticFeedback
) : HapticFeedback {
    var enabled by mutableStateOf(prefs.getBoolean("haptics", true))
        private set

    fun change(value: Boolean) {
        if (enabled == value) return
        enabled = value
        prefs.edit().putBoolean("haptics", value).apply()
        if (value) performHapticFeedback(HapticFeedbackType.ToggleOn)
    }

    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        if (enabled) platform.performHapticFeedback(hapticFeedbackType)
    }
}

@Composable
internal fun TouchFeedbackSetting(feedback: TouchFeedback) {
    SettingsSwitchRow(stringResource(R.string.v5_haptics), feedback.enabled, feedback::change,
        subtitle = stringResource(R.string.v5_haptics_detail), icon = Icons.Rounded.Vibration)
}

@Composable
internal fun rememberFilterTick(): (Boolean) -> Unit {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) {
        { changed -> if (changed) feedback.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    }
}
