package com.drdisagree.teledrive.presentation.onboarding.steps

import com.drdisagree.teledrive.presentation.onboarding.LocalAccountForm
import com.drdisagree.teledrive.resources.a_api_intro
import com.drdisagree.teledrive.resources.a_api_title
import com.drdisagree.teledrive.presentation.onboarding.components.InlineApiGuide
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.common.UiText
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.onboarding_action_continue
import com.drdisagree.teledrive.resources.onboarding_api_access
import com.drdisagree.teledrive.resources.onboarding_api_hash
import com.drdisagree.teledrive.resources.onboarding_api_id
import com.drdisagree.teledrive.resources.onboarding_one_time_setup_keys
import com.drdisagree.teledrive.resources.onboarding_where_i_get_these
import org.jetbrains.compose.resources.stringResource
import com.drdisagree.teledrive.presentation.onboarding.components.OnboardingPage
import com.drdisagree.teledrive.presentation.onboarding.components.ApiGuideDialog
import com.drdisagree.teledrive.presentation.onboarding.components.OnboardingField
import com.drdisagree.teledrive.presentation.onboarding.components.ErrorAndAction
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Key

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CredentialsStep(
    working: Boolean,
    error: UiText?,
    onSubmit: (String, String) -> Unit
) {
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var showGuide by remember { mutableStateOf(false) }

    val account = LocalAccountForm.current
    OnboardingPage(
        icon = Icons.Filled.Key,
        title = stringResource(if (account) Res.string.a_api_title else Res.string.onboarding_api_access),
        description = stringResource(if (account) Res.string.a_api_intro else Res.string.onboarding_one_time_setup_keys)
    ) {
        if (account) InlineApiGuide() else FilledTonalButton(
            onClick = { showGuide = true },
            shapes = ButtonDefaults.shapes()
        ) {
            Icon(
                Icons.AutoMirrored.Filled.HelpOutline,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.size(8.dp))
            Text(stringResource(Res.string.onboarding_where_i_get_these))
        }
        Spacer(Modifier.height(if (account) 8.dp else 20.dp))
        OnboardingField(
            value = apiId,
            onChange = { apiId = it },
            label = stringResource(Res.string.onboarding_api_id),
            keyboardType = KeyboardType.Number,
            enabled = !working
        )
        Spacer(Modifier.height(12.dp))
        OnboardingField(
            value = apiHash,
            onChange = { apiHash = it },
            label = stringResource(Res.string.onboarding_api_hash),
            keyboardType = KeyboardType.Password,
            password = true,
            enabled = !working
        )
        ErrorAndAction(
            working = working,
            error = error,
            actionLabel = stringResource(Res.string.onboarding_action_continue),
            enabled = apiId.isNotBlank() && apiHash.isNotBlank(),
            onAction = { onSubmit(apiId, apiHash) }
        )
    }

    if (showGuide) {
        ApiGuideDialog(onDismiss = { showGuide = false })
    }
}
