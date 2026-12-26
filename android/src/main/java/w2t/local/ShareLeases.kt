package w2t.local

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.*
import w2t.cloud.fullHash

private val leases = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private fun Context.outgoing() = File(cacheDir, "w2t-share")
private fun File.expired() = System.currentTimeMillis() - lastModified() !in 0L until SHARE_TTL
private fun Context.uriFor(copy: File) = FileProvider.getUriForFile(this, "$packageName.attachment", copy)

private fun Context.reap(lease: File) {
    lease.listFiles()?.forEach {
        runCatching { revokeUriPermission(uriFor(it), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    lease.deleteRecursively()
}

private fun Context.scheduleCleanup(lease: File) {
    val app = applicationContext
    leases.launch {
        while (lease.isDirectory && !lease.expired()) {
            delay((lease.lastModified() + SHARE_TTL - System.currentTimeMillis()).coerceIn(1, SHARE_TTL))
        }
        if (lease.isDirectory) app.reap(lease)
    }
}

/** Only temporary copies can be opened. Already-open file descriptors survive unlink on expiry. */
class AttachmentProvider : FileProvider() {
    override fun onCreate(): Boolean {
        val ready = super.onCreate()
        val app = context ?: return ready
        leases.launch {
            app.outgoing().listFiles()?.forEach { app.scheduleCleanup(it) }
        }
        return ready
    }

    override fun getType(uri: Uri): String = mediaMime(uri.lastPathSegment.orEmpty())

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val segments = uri.pathSegments
        if (mode != "r" || segments.size != 3 || segments.first() != "outgoing" ||
            segments.any { '/' in it || it == ".." || it == "." }) throw FileNotFoundException()
        val lease = File(requireNotNull(context).outgoing(), segments[1])
        if (lease.expired()) throw FileNotFoundException()
        return super.openFile(uri, mode) ?: throw FileNotFoundException()
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

internal fun privateAttachment(context: Context, file: File): Boolean {
    val src = file.canonicalFile
    val root = context.noBackupFilesDir.canonicalFile
    val allowed = listOf(File(root, "library"), File(context.cacheDir,"chat-media"), File(root, "staging"),
        File(root, "archive-media"), File(context.filesDir, "drive/payloads"))
    return src.isFile && src.canRead() && allowed.any { src.path.startsWith(it.canonicalPath + File.separator) }
}

internal fun mediaMime(name: String): String = when (val ext = name.substringAfterLast('.', "").lowercase()) {
    "opus" -> "audio/opus"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "mp4" -> "video/mp4"
    "m4a" -> "audio/mp4"
    "m4v" -> "video/mp4"
    "mov" -> "video/quicktime"
    "3gp" -> "video/3gpp"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

internal fun shareMime(types: List<String>): String {
    val first = types.first()
    if (types.all { it == first }) return first
    val family = first.substringBefore('/')
    return if (types.all { it.substringBefore('/') == family }) "$family/*" else "*/*"
}

/** Stage only a complete, reopened copy. A failed attempt owns only its new file. */
internal suspend fun stageShareCopy(
    source: File, copy: File, expected: String?, available: Long
): Long {
    val context = currentCoroutineContext()
    context.ensureActive()
    val size = source.length()
    if (available - SHARE_RESERVE < size) throw ShareSpaceException()
    val digest = expected ?: fullHash(source)
    check(copy.createNewFile())
    try {
        source.inputStream().use { input ->
            copy.outputStream().use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
        context.ensureActive()
        check(copy.length() == size && fullHash(copy) == digest)
        context.ensureActive()
        return size
    } catch (error: Throwable) {
        copy.delete()
        throw error
    }
}

/** A single Android handoff. The caller owns cleanup until the chooser has opened. */
internal class ShareLeases(private val app: Context) {
    private val folders = mutableListOf<File>()
    private val staged = mutableMapOf<File, Long>()
    private val types = mutableListOf<String>()
    private val uris = arrayListOf<Uri>()
    private var delivered = false

    suspend fun add(file: File, name: String, expected: String? = null) = withContext(Dispatchers.IO) {
        require(!delivered && folders.size < SHARE_BATCH)
        require(name !in setOf("", ".", "..") && File(name).name == name && '\\' !in name)
        check(privateAttachment(app, file))
        val root = app.outgoing()
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        val lease = File(root, UUID.randomUUID().toString())
        check(lease.mkdir())
        folders.add(lease)
        val copy = File(lease, name)
        staged[copy] = stageShareCopy(file, copy, expected, lease.usableSpace)
        uris.add(app.uriFor(copy))
        types.add(mediaMime(name))
        Unit
    }

    fun intent(mime: String? = null, share: Boolean = true, text: String? = null): Intent {
        check(!delivered && uris.isNotEmpty() && uris.size == folders.size)
        val uri = uris.first()
        val type = mime ?: shareMime(types)
        val action = if (uris.size > 1) Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
            else if (share) Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        action.clipData = ClipData.newRawUri(null, uri).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        if (!text.isNullOrBlank()) action.putExtra(Intent.EXTRA_TEXT,text)
        return action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    suspend fun launch(context: Context, intent: Intent, checkScope: () -> Unit = {}) {
        withContext(Dispatchers.IO) {
            // Cache pressure may have evicted an early item while a later item downloaded.
            check(!delivered && staged.isNotEmpty() && staged.size == folders.size)
            check(staged.all { (file, bytes) -> file.isFile && file.length() == bytes })
            val now = System.currentTimeMillis()
            folders.forEach { check(it.setLastModified(now)) }
        }
        val chooser = Intent.createChooser(intent, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, WorkspaceActivity::class.java)))
        currentCoroutineContext().ensureActive()
        checkScope()
        context.startActivity(chooser)
        delivered = true
        folders.forEach { app.scheduleCleanup(it) }
    }

    suspend fun discardUnsent() {
        if (!delivered) withContext(NonCancellable + Dispatchers.IO) { folders.forEach(app::reap) }
    }
}

/** External document viewing and non-library fallback. Conversation shares use SharePlan. */
internal suspend fun sendCopies(context: Context, files: List<File>, mime: String = "*/*", share: Boolean = true,
                                displayName: String? = null, text: String? = null) {
    val batch = ShareLeases(context.applicationContext)
    try {
        for (file in files) batch.add(file, displayName ?: file.name)
        batch.launch(context, batch.intent(mime, share, text))
    } finally {
        batch.discardUnsent()
    }
}
