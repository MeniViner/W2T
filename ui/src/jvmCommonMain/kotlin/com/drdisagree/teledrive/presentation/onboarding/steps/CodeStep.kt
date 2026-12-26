package com.drdisagree.teledrive.presentation.onboarding.steps

import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import com.drdisagree.teledrive.resources.a_resend
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.drdisagree.teledrive.core.telegram.CodeDeliveryChannel
import com.drdisagree.teledrive.presentation.common.UiText
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.onboarding_code
import com.drdisagree.teledrive.resources.onboarding_enter_code
import com.drdisagree.teledrive.resources.onboarding_resend_code
import com.drdisagree.teledrive.resources.onboarding_verify
import org.jetbrains.compose.resources.stringResource
import com.drdisagree.teledrive.presentation.onboarding.components.OnboardingPage
import com.drdisagree.teledrive.presentation.onboarding.components.OnboardingField
import com.drdisagree.teledrive.presentation.onboarding.components.ErrorAndAction
import androidx.compose.material.icons.filled.Sms

@Composable
internal fun CodeStep(
    working: Boolean,
    error: UiText?,
    phoneNumber: String,
    channel: CodeDeliveryChannel,
    codeLength: Int?,
    onSubmit: (String) -> Unit,
    onResend: () -> Unit,
    resendAtMillis: Long = 0L
) {
    val remaining by produceState(secondsUntilResend(resendAtMillis), resendAtMillis) {
        value = secondsUntilResend(resendAtMillis)
        while (value > 0) {
            delay(1000)
            value = secondsUntilResend(resendAtMillis)
        }
    }
    var code by remember(channel, phoneNumber) { mutableStateOf("") }
    val words = channel == CodeDeliveryChannel.SMS_WORD || channel == CodeDeliveryChannel.SMS_PHRASE
    OnboardingPage(
        icon = Icons.Filled.Sms,
        title = stringResource(Res.string.onboarding_enter_code),
        description = codeDeliveryText(channel, phoneNumber)
    ) {
        OnboardingField(
            value = code,
            onChange = { input ->
                code = if (words) input else input.filter(Char::isDigit).let {
                    if (codeLength != null) it.take(codeLength) else it
                }
            },
            label = stringResource(Res.string.onboarding_code),
            keyboardType = if (words) KeyboardType.Password else KeyboardType.NumberPassword,
            password = true,
            enabled = !working
        )
        ErrorAndAction(
            working = working,
            error = error,
            actionLabel = stringResource(Res.string.onboarding_verify),
            enabled = code.isNotBlank(),
            onAction = { onSubmit(code) }
        )
        TextButton(
            onClick = onResend,
            enabled = !working && remaining == 0,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text(if (remaining > 0) stringResource(Res.string.a_resend, remaining)
                else stringResource(Res.string.onboarding_resend_code))
        }
    }
}

internal fun secondsUntilResend(deadline: Long, now: Long = System.currentTimeMillis()): Int =
    ((deadline - now).coerceAtLeast(0) + 999L).div(1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
