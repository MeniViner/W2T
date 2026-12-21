package w2t.ingest

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Takes only read grants and creates a fresh private staging directory. */
object ChatImport {
    suspend fun read(context: Context, sources: List<Uri>, target: File, progress: (Long) -> Unit) =
        read(context, sources, target, null, null, progress)

    suspend fun read(context: Context, sources: List<Uri>, target: File, choiceIndex: Int, progress: (Long) -> Unit) =
        read(context, sources, target, choiceIndex, null, progress)

    suspend fun read(
        context: Context, sources: List<Uri>, target: File,
        choiceIndex: Int?, expectedHash: String?, progress: (Long) -> Unit
    ): ImportResult {
        var operation: StreamImport? = null
        try {
            return withContext(Dispatchers.IO) {
                val privateRoots = listOf(context.cacheDir, context.filesDir, context.noBackupFilesDir)
                val dir = target.canonicalFile
                require(privateRoots.any { dir.path.startsWith(it.canonicalPath + File.separator) })
                ArchiveLimits().checkEntryCount(sources.size)
                val resolver = context.contentResolver
                val signal = CancellationSignal()
                val opened = AtomicReference<InputStream?>()
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation {
                        runCatching { signal.cancel() }
                        runCatching { opened.getAndSet(null)?.close() }
                    }
                    try {
                        val active = { continuation.context.ensureActive() }
                        val inputs = sources.distinct().map { uri ->
                            active()
                            if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
                                throw OperationFailure("PERMISSION_LOST", "A content URI is required")
                            }
                            describe(resolver, uri, signal, opened)
                        }
                        val reader = StreamImport(dir, progress = progress, active = active)
                        operation = reader
                        continuation.resume(reader.read(inputs, choiceIndex, expectedHash))
                    } catch (t: Throwable) {
                        continuation.resumeWithException(when (t) {
                            is SecurityException, is FileNotFoundException ->
                                OperationFailure("PERMISSION_LOST", "Read grant unavailable", cause = t)
                            else -> t
                        })
                    } finally {
                        opened.set(null)
                    }
                }
            }
        } catch (t: Throwable) {
            // Also handle cancellation between successful extraction and delivery to the caller.
            withContext(NonCancellable + Dispatchers.IO) { operation?.discard() }
            throw t
        }
    }

    private fun describe(
        resolver: ContentResolver, uri: Uri, signal: CancellationSignal, opened: AtomicReference<InputStream?>
    ): Source {
        var name: String? = null
        var bytes: Long? = null
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        resolver.query(uri, columns, null, null, null, signal)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val display = cursor.getColumnIndex(columns[0])
                val size = cursor.getColumnIndex(columns[1])
                if (display >= 0 && !cursor.isNull(display)) name = cursor.getString(display)
                if (size >= 0 && !cursor.isNull(size)) bytes = cursor.getLong(size).takeIf { it >= 0 }
            }
        }
        signal.throwIfCanceled()
        var label = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "export"
        if (label.length > 4096) throw OperationFailure("ARCHIVE_LIMIT", "Invalid display name")
        if ('.' !in label) {
            label += when (resolver.getType(uri)) {
                "text/plain" -> ".txt"
                "application/zip", "application/x-zip-compressed" -> ".zip"
                else -> ""
            }
        }
        return Source(label, bytes) {
            signal.throwIfCanceled()
            val descriptor = resolver.openAssetFileDescriptor(uri, "r", signal)
                ?: throw FileNotFoundException()
            try {
                val stream = descriptor.createInputStream()
                opened.set(stream)
                signal.throwIfCanceled()
                stream
            } catch (t: Throwable) {
                descriptor.close()
                throw t
            }
        }
    }
}
