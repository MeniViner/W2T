package w2t.local

import com.drdisagree.teledrive.domain.model.FileQuerySpec
import com.drdisagree.teledrive.domain.model.TransferState
import kotlinx.coroutines.Dispatchers
import java.io.File
import w2t.cloud.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drdisagree.teledrive.domain.repository.FileRepository
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import com.drdisagree.teledrive.presentation.common.UiText
import com.drdisagree.teledrive.presentation.home.*
import kotlinx.coroutines.flow.*

internal class DeviceHome(files: FileRepository, settings: SettingsRepository, index: CloudIndex, queue: DriveQueue) : ViewModel(), HomePresenter {
    override val sections = settings.preferences.map(HomeSections::of)
        .stateIn(viewModelScope, SharingStarted.Eagerly, HomeSections(true, true, true))
    private val matches = combine(index.files, files.observeFiles(FileQuerySpec())) { remote, local ->
        if (remote == null) return@combine null
        val byName = remote.groupBy { it.name }
        val count = local.count { item ->
            val sameSize = byName[item.name]?.filter { it.bytes == item.sizeBytes }.orEmpty()
            if (sameSize.isEmpty()) false else {
                val path = item.localPath ?: return@count false
                val hash = runCatching { fullHash(File(path)) }.getOrNull()
                sameSize.any { it.sha256 == hash }
            }
        }
        count to remote.sumOf { it.bytes }
    }.flowOn(Dispatchers.IO)

    private val local = combine(
        files.observeStorageByCategory(), files.observeRecent(12), files.observeFavoriteFolders(), sections
    ) { storage, recent, folders, options ->
        val count = storage.sumOf { it.fileCount }
        HomeUiState(
            loading = false, offline = true, totalFiles = count, localOnlyCount = count,
            offlineBytes = storage.sumOf { it.totalBytes }, storage = storage,
            recentFiles = recent, favoriteFolders = folders, backupFoldersSelected = false,
            showRecentSection = options.showRecent, showArchivedSection = options.showArchived,
            showHiddenSection = options.showHidden
        )
    }

    override val uiState = combine(local, matches, queue.tasks, index.connection) { state, cloud, tasks, connection ->
        val backed = (cloud?.first ?: 0).coerceAtMost(state.totalFiles)
        val active = tasks.count { it.state.isActive }
        state.copy(
            offline = cloud == null, connection = connection,
            backedUpCount = backed, localOnlyCount = state.totalFiles - backed,
            remoteBytes = cloud?.second ?: 0L, activeTransferCount = active,
            pendingCount = active, failedCount = tasks.count { it.state == TransferState.FAILED }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeUiState())

    // Manual drive changes and folder jobs are handled by the authenticated settings panel.
    override val scanning = MutableStateFlow(false)
    override val messages = MutableSharedFlow<UiText>()
    override val driveCount = MutableStateFlow(0)
    override val pendingSync = MutableStateFlow(PendingSync())
    override val lockedFilesPrompt = MutableStateFlow(0)
    override fun claimFirstConnect() = false
    override fun refreshPermissions() {}
    override fun dismissLockedFilesPrompt() {}
    override fun cycleDrive(direction: Int) {}
    override fun backUpPending() {}
    override fun syncNow() {}
    override fun scanNow() {}
    override fun pauseBackup(sessionId: String) {}
    override fun resumeBackup(sessionId: String) {}
    override fun cancelBackup(sessionId: String) {}
    override fun lockNow() {}
}
