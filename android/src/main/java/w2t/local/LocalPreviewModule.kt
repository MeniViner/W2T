package w2t.local

import android.content.Context
import com.drdisagree.teledrive.core.media.PipController
import com.drdisagree.teledrive.data.local.dao.PlaybackPositionDao
import com.drdisagree.teledrive.data.local.entity.PlaybackPositionEntity
import com.drdisagree.teledrive.data.repository.PlaybackPositionRepositoryImpl
import com.drdisagree.teledrive.domain.repository.PlaybackPositionRepository
import com.drdisagree.teledrive.presentation.note.NoteEditorViewModel
import com.drdisagree.teledrive.presentation.preview.LocalPreviewResolver
import com.drdisagree.teledrive.presentation.preview.PreviewViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

internal val localPreviewModule = module {
    single { PipController(get()) }
    single<PlaybackPositionRepository> {
        PlaybackPositionRepositoryImpl(LocalPositions(get()), get())
    }
    viewModelOf(::NoteEditorViewModel)
    viewModel {
        PreviewViewModel(
            savedStateHandle = get(),
            fileRepository = get(),
            trashRepository = get(),
            transferRepository = get(),
            settingsRepository = get(),
            contentResolver = LocalPreviewResolver,
            mediaSourceFactory = null,
            localStreamServer = null,
            notices = get(),
            playbackPositions = get()
        )
    }
}

// Keep the upstream resume policy, without starting TeleDrive's account database.
private class LocalPositions(context: Context) : PlaybackPositionDao {
    private val prefs = context.getSharedPreferences("local_playback", Context.MODE_PRIVATE)

    override suspend fun upsert(position: PlaybackPositionEntity) {
        prefs.edit().putLong(position.fileId, position.positionMs).apply()
    }

    override suspend fun positionOf(fileId: String): Long? =
        prefs.getLong(fileId, -1L).takeIf { it >= 0L }

    override suspend fun delete(fileId: String) {
        prefs.edit().remove(fileId).apply()
    }
}
