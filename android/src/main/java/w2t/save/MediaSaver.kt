package w2t.save

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

data class SaveResult(
    val uri: Uri? = null,
    val embedded: String = "UNVERIFIED",
    val indexed: String = "UNVERIFIED",
    val status: String,
    val bytesVerified: Boolean = false,
    val gallery: String = "UNVERIFIED",
    val error: String? = null,
    val name: String = "",
    val modified: String = "UNVERIFIED",
    val receipt: String? = null
)

/**
 * W2T adapter for ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff ScopedMediaSaver.
 * Only derived copies are patched. A matching name alone never authorizes replacement.
 */
object MediaSaver {
    private val mutex = Mutex()

    private fun conversationFolder(context: Context, options: SaveOptions): SaveOptions {
        val id = options.conversationId ?: return options
        require(id.isNotBlank())
        val folders = context.getSharedPreferences("saved-conversation-folders", Context.MODE_PRIVATE)
        val name = folders.getString(id, null)
            ?: availableConversationName(options.folder, folders.all.values.filterIsInstance<String>()).also {
                check(folders.edit().putString(id, it).commit())
            }
        return options.copy(folder = name)
    }

    private fun keepFolders(context: Context) =
        context.getSharedPreferences("chat.import", 0).getBoolean("keepFolders", true)

    internal fun savedDirectory(context: Context, conversationId: String?): Uri {
        val name = conversationId?.takeIf { keepFolders(context) }?.let {
            context.getSharedPreferences("saved-conversation-folders", Context.MODE_PRIVATE).getString(it, null)
        }
        val root = "primary:" + Environment.DIRECTORY_DOWNLOADS + "/W2T"
        return DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
            if (name == null) root else "$root/${cleanSegment(name)}")
    }

    suspend fun save(
        context: Context, source: File, epochMillis: Long?, tree: Uri?, options: SaveOptions = SaveOptions()
    ): SaveResult = withContext(Dispatchers.IO) {
        val name = options.displayName ?: source.name
        if (Build.VERSION.SDK_INT < 30) return@withContext SaveResult(status = "UNSUPPORTED", name = name)
        try {
            mutex.withLock {
                require(name.isNotBlank() && name != "." && name != ".." &&
                    name.none { it == '/' || it == '\\' || it.isISOControl() })
                require(source.isFile && source.canonicalFile.toPath().startsWith(File(context.applicationInfo.dataDir).canonicalFile.toPath()))
                val zone = ZoneId.of(options.zoneId)
                val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val mime = extensionMime(extension).ifBlank {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                }
                val segments = if (tree == null && options.conversationId != null && !keepFolders(context))
                    listOf("W2T") else conversationFolder(context, options).segments(mime)
                val folder = destination(context, tree, segments)
                val sourceHash = source.inputStream().use { transfer(it) }
                val namespace = (tree?.toString() ?: "Downloads") + "/" + segments.joinToString("/")
                val key = receiptKey(namespace, name, sourceHash, epochMillis)
                val record = Receipt(context, key)
                val prior = record.read()
                val existing = folder.existing(name)
                val previous = prior?.let { saved ->
                    folder.existing(saved.name)?.takeIf {
                        !it.pending && !it.isDirectory && it.uri == saved.uri &&
                            (saved.identity == null || identity(context, it.uri) == saved.identity) &&
                            digest(context, it.uri) == saved.hash
                    }
                }
                if (previous != null && options.duplicate == DuplicatePolicy.SKIP) {
                    return@withLock SaveResult(previous.uri, status = "SKIPPED", name = previous.name, bytesVerified = true)
                }
                val replace = options.duplicate == DuplicatePolicy.SAFE_REPLACE
                if (replace && (existing != null || prior != null) &&
                    (previous == null || prior.identity == null || identity(context, previous.uri) != prior.identity)) {
                    return@withLock SaveResult(status = "REPLACE_REFUSED", name = name)
                }
                val chosen = if (existing == null) name else {
                    (1..10_000).asSequence().map { collisionName(name, it.toString()) }
                        .firstOrNull { folder.existing(it) == null } ?: throw IOException("Name limit")
                }
                val target = epochMillis?.takeIf { ArchiveTimestampPolicy.plausible(it) }?.let(Instant::ofEpochMilli)
                val format = MediaTimestamps.format(mime)
                // A reliable embedded capture date outranks the message date, and bytes that
                // already carry the selected date are reused instead of being rewritten again.
                val capture = ArchiveTimestampPolicy.credibleCapture(
                    embedded(source, zone, format)?.toEpochMilli(), target?.toEpochMilli()
                )?.let(Instant::ofEpochMilli)
                val selected = capture ?: target
                // An embedded capture date always wins, so only bytes without one are rewritten.
                val scratch = if (selected != null && capture == null &&
                    format != MediaTimestamps.Format.OTHER) prepare(context, source, selected, zone, format) else null
                try {
                    write(context, folder, chosen, mime, scratch ?: source, selected, zone, format, record,
                        if (replace && previous != null) prior else null).also { result ->
                        // Auto-save may correct a raw source before a later explicit save
                        // receives these exact archived bytes. Validate the same output on reuse.
                        if (result.bytesVerified) record.read()?.let { saved ->
                            val alias = receiptKey(namespace, name, saved.hash, selected?.toEpochMilli())
                            if (alias != key) runCatching { Receipt(context, alias).write(saved) }
                                .getOrNull() // The primary receipt already owns this verified file.
                        }
                    }
                } finally {
                    scratch?.delete()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            SaveResult(status = "FAILED", name = name, error = e.javaClass.simpleName)
        }
    }

    private fun destination(context: Context, tree: Uri?, segments: List<String>): SaveFolder {
        if (tree == null) {
            val relative = Environment.DIRECTORY_DOWNLOADS + "/" + segments.joinToString("/") + "/"
            return MediaStoreFolder(context, MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), relative)
        }
        require(tree.scheme == "content" && DocumentsContract.isTreeUri(tree))
        var directory = requireNotNull(DocumentFile.fromTreeUri(context, tree))
        for (segment in segments) {
            check(directory.isDirectory && directory.canWrite())
            directory = directory.findFile(segment) ?: requireNotNull(directory.createDirectory(segment))
            check(directory.isDirectory && directory.name == segment)
        }
        return DocumentFolder(context, tree, directory, segments.joinToString("/"))
    }

    private suspend fun prepare(
        context: Context, source: File, target: Instant, zone: ZoneId, format: MediaTimestamps.Format
    ): File? {
        val budget = (context.cacheDir.usableSpace - 16L * 1024 * 1024) /
            if (format == MediaTimestamps.Format.EXIF) 3 else 1
        if (source.length() > budget) return null
        val file = File.createTempFile("w2t-date-", ".tmp", context.cacheDir)
        try {
            file.outputStream().use { out -> source.inputStream().use { transfer(it, out) } }
            check(file.length() == source.length())
            when (format) {
                MediaTimestamps.Format.EXIF -> {
                    val orientation = ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
                    MediaTimestamps.writeExif(file, target, zone)
                    val result = ExifInterface(file)
                    check(orientation == result.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED))
                    check(MediaTimestamps.close(MediaTimestamps.readExif(result, zone, requireOffset = true), target))
                }
                MediaTimestamps.Format.CONTAINER -> {
                    Mp4Timestamps.rewrite(file, target)
                    check(MediaTimestamps.close(Mp4Timestamps.readCreation(file), target))
                }
                else -> error("Unexpected metadata format")
            }
            return file
        } catch (e: Exception) {
            file.delete()
            if (e is CancellationException) throw e
            return null
        }
    }

    private suspend fun write(
        context: Context, folder: SaveFolder, name: String, mime: String, input: File,
        target: Instant?, zone: ZoneId, format: MediaTimestamps.Format,
        record: Receipt, previous: OwnedOutput?
    ): SaveResult {
        currentCoroutineContext().ensureActive()
        val created = folder.create(name, mime)
        check(!folder.listedBeforeCreation(created) && created != previous?.uri)
        var keep = false
        try {
            val row = requireNotNull(folder.read(created))
            if (row.isDirectory || row.size > 0 || (folder.sharedMedia && !row.pending)) {
                // Never truncate or delete a provider result that might be an existing file.
                keep = true
                throw IOException("Unexpected destination")
            }
            val hash = requireNotNull(context.contentResolver.openOutputStream(created, "w")).use { out ->
                input.inputStream().use { transfer(it, out) }
            }
            if (target != null) runCatching { folder.trySetModified(created, target) }
            currentCoroutineContext().ensureActive()
            folder.publish(created)
            val gallery = mime.startsWith("image/") || mime.startsWith("video/")
            var indexed: Instant? = null
            var result: SavedItem? = null
            val supportsIndex = gallery && folder.supportsIndexedDates
            for (attempt in 0..12) {
                result = folder.read(created)
                if (result != null && !result.pending && (result.size < 0 || result.size == input.length())) {
                    if (target == null || !supportsIndex) break
                    indexed = result.taken ?: folder.indexedDateTaken(created)
                    if (MediaTimestamps.close(indexed, target)) break
                }
                if (attempt < 12) delay(200)
            }
            val output = requireNotNull(result)
            check(!output.pending && (output.size < 0 || output.size == input.length()))
            check(digest(context, created) == hash)
            val embeddedDate = if (target != null) readEmbedded(context, created, zone, format) else null
            fun state(actual: Instant?, supported: Boolean = true) = when {
                target == null -> "UNDATED"
                !supported -> "UNSUPPORTED"
                actual == null -> "UNVERIFIED"
                MediaTimestamps.close(actual, target) -> "VERIFIED"
                else -> "FAILED"
            }
            val embedded = state(embeddedDate, format != MediaTimestamps.Format.OTHER)
            val index = state(indexed, supportsIndex)
            val modified = state(output.modified)
            val verification = when {
                index == "VERIFIED" && embedded in setOf("UNSUPPORTED", "VERIFIED") -> "verified"
                modified == "VERIFIED" -> "mtime-only"
                else -> "unverified"
            }
            currentCoroutineContext().ensureActive()
            val identity = if (folder.sharedMedia) identity(context, created) else null
            val saved = OwnedOutput(created, output.name, hash, identity)
            val token = identity?.let {
                receiptKey(record.key, created.toString(), hash + it.version, it.generation)
            }
            if (token != null) Receipt(context, token).write(saved)
            record.write(saved)
            keep = true
            val replaced = previous != null && identity != null && previous.uri != created &&
                mayRemoveReplacedFile(true, target != null, verification, gallery) &&
                runCatching { remove(context, previous) }
                    .getOrElse { if (it is CancellationException) throw it else false }
            return SaveResult(created, embedded, index, if (replaced) "REPLACED" else "SAVED",
                bytesVerified = true, modified = modified, name = output.name, receipt = token,
                error = if (previous != null && !replaced) "PREVIOUS_KEPT" else null)
        } finally {
            if (!keep && !runCatching { folder.discardCreated(created) }.getOrDefault(false)) {
                throw IOException("Incomplete destination cleanup")
            }
        }
    }

    private fun embedded(file: File, zone: ZoneId, format: MediaTimestamps.Format): Instant? = runCatching {
        when (format) {
            MediaTimestamps.Format.EXIF -> MediaTimestamps.readExif(ExifInterface(file), zone)
            MediaTimestamps.Format.CONTAINER -> Mp4Timestamps.readCreation(file) ?: run {
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(file.absolutePath)
                    MediaTimestamps.readVideo(reader)
                } finally { reader.release() }
            }
            else -> null
        }
    }.getOrNull()

    private fun readEmbedded(
        context: Context, uri: Uri, zone: ZoneId, format: MediaTimestamps.Format
    ): Instant? = runCatching {
        when (format) {
            MediaTimestamps.Format.EXIF -> context.contentResolver.openInputStream(uri)?.use {
                MediaTimestamps.readExif(ExifInterface(it), zone, requireOffset = true)
            }
            MediaTimestamps.Format.CONTAINER -> context.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(fd.fileDescriptor)
                    MediaTimestamps.readVideo(reader)
                } finally { reader.release() }
            }
            else -> null
        }
    }.getOrNull()

    private suspend fun digest(context: Context, uri: Uri) =
        requireNotNull(context.contentResolver.openInputStream(uri)).use { transfer(it) }

    private suspend fun transfer(input: InputStream, output: OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(128 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buf)
            if (count < 0) break
            output?.write(buf, 0, count)
            digest.update(buf, 0, count)
        }
        return digest.digest().hex()
    }

    suspend fun deleteOwned(context: Context, uri: Uri, receipt: String): Boolean =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < 30 || !receipt.matches(Regex("[0-9a-f]{64}"))) return@withContext false
            mutex.withLock {
                try {
                    val record = Receipt(context, receipt)
                    val saved = record.read() ?: return@withLock false
                    if (saved.uri != uri || !remove(context, saved)) return@withLock false
                    record.clear()
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }

    private suspend fun remove(context: Context, saved: OwnedOutput): Boolean {
        val original = saved.identity ?: return false
        val current = identity(context, saved.uri) ?: return false
        if (original != current) return false
        val observed = digest(context, saved.uri)
        if (!original.authorizes(identity(context, saved.uri), context.packageName, saved.hash, observed)) return false
        currentCoroutineContext().ensureActive()
        // Repeat the ownership and row checks in the provider's delete, never fall back to unconstrained deletion.
        val where = "${MediaColumns.GENERATION_ADDED}=? AND ${MediaColumns.OWNER_PACKAGE_NAME}=? AND " +
            "${MediaColumns.RELATIVE_PATH}=? AND ${MediaColumns.DISPLAY_NAME}=? AND ${MediaColumns.IS_PENDING}=0"
        return context.contentResolver.delete(saved.uri, where, arrayOf(
            original.generation.toString(), original.owner, original.path, original.name
        )) == 1
    }

    private fun identity(context: Context, uri: Uri): OutputIdentity? = runCatching {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = MediaStore.Downloads.getContentUri(volume)
        val id = uri.lastPathSegment?.toLongOrNull() ?: return null
        if (android.content.ContentUris.withAppendedId(collection, id) != uri) return null
        val columns = arrayOf(MediaColumns.RELATIVE_PATH, MediaColumns.DISPLAY_NAME,
            MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.GENERATION_ADDED, MediaColumns.IS_PENDING)
        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(2) != context.packageName || cursor.getInt(4) != 0) return null
            OutputIdentity(uri.toString(), cursor.getString(0), cursor.getString(1), cursor.getString(2),
                cursor.getLong(3), requireNotNull(MediaStore.getVersion(context, volume)))
        }
    }.getOrNull()

    private data class OwnedOutput(val uri: Uri, val name: String, val hash: String, val identity: OutputIdentity?)

    private class Receipt(context: Context, val key: String) {
        private val file = AtomicFile(File(context.noBackupFilesDir, "w2t-saves/$key.json"))
        fun read(): OwnedOutput? = runCatching {
            val json = JSONObject(file.readFully().toString(Charsets.UTF_8))
            val uri = json.getString("uri")
            val name = json.getString("name")
            val identity = if (json.has("owner")) OutputIdentity(uri, json.getString("path"), name,
                json.getString("owner"), json.getLong("generation"), json.getString("version")) else null
            OwnedOutput(Uri.parse(uri), name, json.getString("digest"), identity)
        }.getOrNull()

        fun clear() = file.delete()

        fun write(output: OwnedOutput) {
            val json = JSONObject().put("uri", output.uri.toString()).put("name", output.name)
                .put("digest", output.hash)
            output.identity?.let {
                json.put("owner", it.owner).put("path", it.path).put("generation", it.generation).put("version", it.version)
            }
            val bytes = json.toString().toByteArray()
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
            check(read() == output)
        }
    }
}
