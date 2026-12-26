package com.drdisagree.teledrive.presentation.onboarding

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.drdisagree.teledrive.presentation.platform.LocalTelegramLinkOpener
import com.drdisagree.teledrive.presentation.platform.TelegramLinkOpener
import com.drdisagree.teledrive.domain.model.Country
import com.drdisagree.teledrive.presentation.onboarding.steps.*

/** The Android session deliberately stops after authentication, before drive setup or backup. */
interface LoginActions {
    fun submitCredentials(id: String, hash: String)
    fun loadCountries()
    fun selectCountry(country: Country)
    fun submitPhone(number: String)
    fun requestQr()
    fun cancelQr()
    fun submitCode(code: String)
    fun resendCode()
    fun submitPassword(password: String)
    fun submitEmail(email: String)
    fun submitEmailCode(code: String)
}

// Do not dispatch an authentication token to an arbitrary app registered for tg: links.
private object ScanOnly : TelegramLinkOpener {
    override val canOpenTelegram = false
    override fun open(link: String) = false
}

internal val LocalAccountForm = staticCompositionLocalOf { false }

@Composable
fun AccountLogin(state: OnboardingUiState, actions: LoginActions) {
    CompositionLocalProvider(LocalAccountForm provides true) { LoginStep(state, actions) }
}

@Composable
private fun LoginStep(state: OnboardingUiState, actions: LoginActions) {
    val working = state.working
    val error = state.error
    when (state.step) {
        OnboardingStep.API_CREDENTIALS -> CredentialsStep(working, error, actions::submitCredentials)
        OnboardingStep.PHONE -> if (state.qrMode) {
            CompositionLocalProvider(LocalTelegramLinkOpener provides ScanOnly) {
                QrStep(working, error, state.qrLink, actions::cancelQr)
            }
        } else {
            PhoneStep(
                working, error, state.registrationRequired, state.countries, state.selectedCountry,
                state.countryLoadState, actions::loadCountries, actions::selectCountry,
                actions::requestQr, null, actions::submitPhone
            )
        }
        OnboardingStep.CODE -> CodeStep(
            working, error, state.codePhoneNumber, state.codeChannel, state.codeLength,
            actions::submitCode, actions::resendCode, state.resendAtMillis
        )
        OnboardingStep.EMAIL_ADDRESS -> EmailAddressStep(working, error, actions::submitEmail)
        OnboardingStep.EMAIL_CODE -> EmailCodeStep(
            working, error, state.codePhoneNumber, state.codeLength, actions::submitEmailCode
        )
        OnboardingStep.PASSWORD -> PasswordStep(working, error, state.passwordHint, actions::submitPassword)
        else -> Unit
    }
}
