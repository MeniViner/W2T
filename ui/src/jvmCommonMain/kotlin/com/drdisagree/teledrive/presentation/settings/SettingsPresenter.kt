package com.drdisagree.teledrive.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drdisagree.teledrive.core.permissions.PermissionChecker
import com.drdisagree.teledrive.domain.model.UserPreferences
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

interface SignedOutSettingsRepository : SettingsRepository

abstract class SettingsPresenter : ViewModel() {
    abstract val uiState: StateFlow<SettingsUiState>
    abstract val permissionChecker: PermissionChecker
    abstract fun update(transform: (UserPreferences) -> UserPreferences)
}

class SignedOutSettingsViewModel(
    private val settings: SettingsRepository,
    override val permissionChecker: PermissionChecker
) : SettingsPresenter() {
    override val uiState = settings.preferences.map { SettingsUiState(preferences = it, loading = false) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    override fun update(transform: (UserPreferences) -> UserPreferences) {
        viewModelScope.launch { settings.update(transform) }
    }
}
