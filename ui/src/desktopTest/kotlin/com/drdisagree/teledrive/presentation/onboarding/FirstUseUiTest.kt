package com.drdisagree.teledrive.presentation.onboarding

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.presentation.onboarding.steps.secondsUntilResend
import com.drdisagree.teledrive.presentation.platform.LocalPlatformCapabilities
import com.drdisagree.teledrive.presentation.platform.PlatformCapabilities
import com.drdisagree.teledrive.presentation.settings.AppLanguageRow
import com.drdisagree.teledrive.presentation.settings.LanguageRow
import com.drdisagree.teledrive.resources.*
import com.drdisagree.teledrive.testing.unused
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class FirstUseUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun countdownRoundsUpAndNeverEnablesResendEarly() {
        assertEquals(2, secondsUntilResend(1002, 1))
        assertEquals(1, secondsUntilResend(1002, 1001))
        assertEquals(0, secondsUntilResend(1002, 1002))
        assertEquals(0, secondsUntilResend(1002, 1003))
    }

    @Test fun browserRoundTripLeavesTheCredentialFormMountedWithAnInlineGuide() {
        val links = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { links.add(uri) }
        }
        val capabilities = object : PlatformCapabilities by unused() {
            override val usesRemoteControl = false
        }
        val actions = object : LoginActions by unused() {}
        val guide = runBlocking { getString(Res.string.a_api_new) }
        val create = runBlocking { getString(Res.string.a_api_create) }
        val id = runBlocking { getString(Res.string.onboarding_api_id) }
        ui.setContent {
            CompositionLocalProvider(LocalPlatformCapabilities provides capabilities, LocalUriHandler provides handler) {
                MaterialTheme {
                    Column(Modifier.width(360.dp).verticalScroll(rememberScrollState())) {
                        AccountLogin(OnboardingUiState(step = OnboardingStep.API_CREDENTIALS), actions)
                    }
                }
            }
        }
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        ui.onNodeWithText(id).performTextInput("42")
        ui.onNodeWithText("my.telegram.org").performClick()
        ui.onNodeWithText(guide).performClick()
        ui.onNodeWithText(create).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("42").performScrollTo().assertIsDisplayed()
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        assertEquals(listOf("https://my.telegram.org"), links)
    }

    @Test fun languageOpensTheSystemOnceOrExpandsInlineAndReflectsTheSelection() {
        var requests = 0
        val selected = mutableStateOf(AppLanguage.ENGLISH)
        val language = runBlocking { getString(Res.string.settings_language) }
        val hebrew = runBlocking { getString(Res.string.language_hebrew) }
        ui.setContent {
            MaterialTheme {
                LanguageRow(AppLanguageRow(selected.value, false, { ++requests == 1 }, { selected.value = it }))
            }
        }
        ui.onNodeWithText(language).performClick()
        ui.onNodeWithText(hebrew).assertDoesNotExist()
        ui.onNodeWithText(language).performClick()
        ui.onNodeWithText(hebrew).performClick()
        ui.onNodeWithText(language).assertTextContains(hebrew)
        assertEquals(2, requests)
        assertEquals(AppLanguage.HEBREW, selected.value)
    }
}
