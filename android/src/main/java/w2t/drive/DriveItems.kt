package w2t.drive

import android.webkit.MimeTypeMap
import com.drdisagree.teledrive.domain.model.BackupState
import com.drdisagree.teledrive.domain.model.DriveFile
import com.drdisagree.teledrive.domain.model.DriveFolder
import com.drdisagree.teledrive.domain.model.FileCategory
import java.io.File

internal fun Node.asFile(file: File?): DriveFile {
    val mime = if (name.endsWith(".md", true)) "text/markdown" else
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    return DriveFile(
        id, parent, name, bytes, mime, FileCategory.fromMimeType(mime, name),
        file?.path, null, null, null, null, null, BackupState.NONE,
        hidden, archived, favorite, isAvailableOffline = pinned, isEncrypted = false,
        width = null, height = null, durationMs = null, trashedAt = trashed,
        createdAt = created, modifiedAt = modified, addedAt = created
    )
}

internal fun Node.asFolder(children: List<Node>) = DriveFolder(
    id, parent, name, hidden, archived, favorite, isAvailableOffline = pinned, icon = icon,
    trashedAt = trashed, createdAt = created, modifiedAt = modified,
    fileCount = children.count { it.blob != null }, folderCount = children.count { it.blob == null }
)
