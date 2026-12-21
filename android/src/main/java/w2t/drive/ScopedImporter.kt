package w2t.drive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.drdisagree.teledrive.core.files.*
import java.io.File

/** A fresh, private stage for every granted URI, even when another pick has the same name and size. */
internal class ScopedImporter(private val context: Context) : FileImporter {
    private val root = File(context.cacheDir, "drive-stage")
    val stageCache = StageCache(root)
    private val resolver = context.contentResolver
    private val delegate = AndroidFileImporter(context)
    override fun expand(reference: String) = delegate.expand(reference)
    override fun import(reference: String): ImportedFile? {
        val uri = Uri.parse(reference)
        if (uri.scheme != "content") return delegate.import(reference)
        var temporary: File? = null
        return try {
            var label: String? = null
            var bytes: Long? = null
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (name >= 0 && !cursor.isNull(name)) label = cursor.getString(name)
                    if (size >= 0 && !cursor.isNull(size)) bytes = cursor.getLong(size).takeIf { it >= 0 }
                }
            }
            val name = FileNameUtils.fitBytes(FileNameUtils.sanitize(label ?: uri.lastPathSegment ?: "file"), 240)
            require(name != "." && name != "..")
            stageCache.beforeImport()
            check(root.isDirectory || root.mkdirs())
            check((bytes ?: 0L) <= root.usableSpace / 2)
            val stage = File(root, java.util.UUID.randomUUID().toString())
            check(stage.mkdir())
            val file = File(stage, name)
            temporary = file
            val count = requireNotNull(resolver.openInputStream(uri)).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            check(bytes == null || count == bytes)
            ImportedFile(file.path, name, count)
        } catch (_: Exception) {
            temporary?.let { it.delete(); it.parentFile?.delete() }
            null
        }
    }
    override fun isStaged(path: String) = File(path).canonicalFile.parentFile?.parentFile == root.canonicalFile
    override fun discard(imported: ImportedFile) {
        if (isStaged(imported.path)) {
            val file = File(imported.path)
            file.delete()
            file.parentFile?.delete()
        }
    }
    // Old cache entries are reviewed per file. Never sweep an unknown or active import.
    override fun sweepOrphans(referencedPaths: Set<String>) = Unit
}
