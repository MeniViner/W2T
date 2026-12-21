package w2t.local

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.UUID
import w2t.drive.DriveInput
import w2t.drive.DriveStore

/**
 * 0.0.4 stored notes outside the local drive. Index a copy once, leaving originals untouched.
 * The source UUID makes a crash after index commit safe. Completion markers survive deletion
 * from the drive, so an intentionally removed note is never restored on the next launch.
 * Called on the local repository's IO dispatcher, never by an account or cloud worker.
 */
internal fun includeLegacyNotes(context: Context, store: DriveStore) {
    val directory = File(context.noBackupFilesDir, "notes")
    val markers = File(context.noBackupFilesDir, "notes-indexed")
    val notes = directory.listFiles()?.filter { it.isFile && it.extension == "md" } ?: return
    if (notes.isEmpty()) return
    if (!markers.isDirectory && !markers.mkdirs() && !markers.isDirectory) return
    for (file in notes) {
        val id = file.nameWithoutExtension
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) continue
        val marker = File(markers, id)
        if (marker.exists()) continue
        try {
            if (file.canonicalFile.parentFile != directory.canonicalFile) continue
            val input = DriveInput(file.name, file.length()) { AtomicFile(file).openRead() }
            store.addLegacyNote(id, input)
            marker.createNewFile()
        } catch (_: Exception) {
            // A bad note or low storage must not make the rest of the drive inaccessible.
            Log.w("W2T", "Local note indexing deferred")
        }
    }
}
