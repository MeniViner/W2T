package com.drdisagree.teledrive.presentation.preview

import com.drdisagree.teledrive.domain.model.BackupState
import com.drdisagree.teledrive.domain.model.DriveFile
import com.drdisagree.teledrive.domain.model.FileCategory
import java.io.File
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPreviewResolverTest {
    @get:Rule val folder = TemporaryFolder()

    private fun row(file: File, type: String) = DriveFile(
        id = "fixture", folderId = null, name = file.name, sizeBytes = file.length(),
        mimeType = type, category = FileCategory.fromMimeType(type, file.name),
        localPath = file.path, contentHash = null, chatId = null, messageId = null,
        remoteFileId = null, remoteUniqueId = null, backupState = BackupState.NONE,
        isHidden = false, isArchived = false, isFavorite = false, isEncrypted = false,
        width = null, height = null, durationMs = null, trashedAt = null,
        createdAt = 1, modifiedAt = 1, addedAt = 1
    )

    @Test
    fun localNotePreservesBidirectionalTextAndLineBreaks() = runBlocking {
        val note = folder.newFile("note.md")
        val body = "# כותרת\n\nLine two"
        note.writeText(body)
        assertEquals(
            PreviewContent.PlainText(body, false),
            LocalPreviewResolver.resolve(row(note, "text/markdown")).single()
        )
    }

    @Test
    fun missingLocalMediaNeverFallsBackToStreaming() = runBlocking {
        val missing = row(File(folder.root, "missing.mp4"), "video/mp4")
            .copy(chatId = 1, messageId = 1, remoteFileId = "fixture")
        assertTrue(LocalPreviewResolver.resolve(missing).single() is PreviewContent.Failed)
    }

    @Test
    fun localVideoUsesFilePlayer() = runBlocking {
        val file = folder.newFile("clip.mp4")
        assertEquals(
            PreviewContent.LocalMedia(file.path, isAudio = false),
            LocalPreviewResolver.resolve(row(file, "video/mp4")).single()
        )
    }
}
