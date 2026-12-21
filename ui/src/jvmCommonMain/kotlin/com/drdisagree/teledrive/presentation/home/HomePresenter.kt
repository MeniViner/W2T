package com.drdisagree.teledrive.presentation.home

import com.drdisagree.teledrive.presentation.common.UiText
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

interface HomePresenter {
    val scanning: StateFlow<Boolean>
    val messages: SharedFlow<UiText>
    val driveCount: StateFlow<Int>
    fun cycleDrive(direction: Int)
    val uiState: StateFlow<HomeUiState>
    fun backUpPending()
    val pendingSync: StateFlow<PendingSync>
    fun syncNow()
    val sections: StateFlow<HomeSections>
    fun claimFirstConnect(): Boolean
    val lockedFilesPrompt: StateFlow<Int>
    fun dismissLockedFilesPrompt()
    fun scanNow()
    fun pauseBackup(sessionId: String)
    fun resumeBackup(sessionId: String)
    fun cancelBackup(sessionId: String)
    fun lockNow()
    fun refreshPermissions()
}

val LocalHomePresenter = androidx.compose.runtime.staticCompositionLocalOf<HomePresenter?> { null }
