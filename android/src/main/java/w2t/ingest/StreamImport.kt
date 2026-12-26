package w2t.ingest

// ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff: StreamingZipImporter,
// SharedExportImporter, transcriptDetection.ts. JVM streams replace the Expo operation registry.
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

data class SkippedEntry(val path: String, val reason: String)
data class ImportResult(
    val transcript: File,
    val media: List<File>,
    val hash: String,
    val paths: Map<File, String>,
    val digests: Map<File, String>,
    val skipped: List<SkippedEntry>,
    val sourceName: String = ""
)

class TranscriptChoice(val paths: List<String>, val hash: String) : Exception("TRANSCRIPT_CHOICE")

internal data class Source(val name: String, val size: Long?, val open: () -> InputStream)
private data class Member(val path: String, val file: File, val digest: String, val candidate: Boolean)

private fun digest() = MessageDigest.getInstance("SHA-256")
private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
private fun String.extension() = substringAfterLast('.', "").lowercase(Locale.ROOT)

internal class StreamImport(
    private val target: File,
    private val limits: ArchiveLimits = ArchiveLimits(),
    private val progress: (Long) -> Unit = {},
    private val active: () -> Unit = {},
    private val freeBytes: () -> Long = { target.usableSpace }
) {
    private val entries = mutableListOf<Member>()
    private val skipped = mutableListOf<SkippedEntry>()
    private val buffer = ByteArray(128 * 1024)
    private var total = 0L
    private var sampled = 0L
    private var owned = false

    fun discard() {
        if (owned && target.exists() && !target.deleteRecursively()) fail("IO_ERROR")
        owned = false
    }

    fun read(sources: List<Source>, choice: Int? = null, expectedHash: String? = null): ImportResult {
        active()
        limits.checkEntryCount(sources.size)
        if (sources.isEmpty()) fail("NO_TRANSCRIPT")
        if (target.exists() || !(target.parentFile?.let { it.isDirectory || it.mkdirs() } ?: false) ||
            !target.mkdir()) fail("IO_ERROR")
        owned = true
        try {
            val hash = when {
                sources.any { it.name.extension() == "txt" } -> raw(sources)
                sources.size == 1 && (sources[0].name.extension() == "zip" ||
                    sources[0].name.extension() !in supported) -> archive(sources[0])
                sources.any { it.name.extension() == "zip" } -> fail("SHARE_INVALID")
                else -> fail("NO_TRANSCRIPT")
            }
            active()
            if (expectedHash != null && hash != expectedHash) fail("SOURCE_CHANGED")
            val options = entries.filter { it.candidate }
            if (options.isEmpty()) fail("NO_TRANSCRIPT")
            val picked = if (choice != null) options.getOrNull(choice) ?: fail("NO_TRANSCRIPT")
                else options.singleOrNull() ?: throw TranscriptChoice(options.map { it.path }, hash)
            if (picked.file.length() > MAX_TEXT_BYTES) fail("ARCHIVE_LIMIT")
            return ImportResult(picked.file, entries.filter { it !== picked }.map { it.file }, hash,
                entries.associate { it.file to it.path }, entries.associate { it.file to it.digest }, skipped.toList(), sources.singleOrNull()?.name.orEmpty())
        } catch (t: Throwable) {
            discard()
            active()
            throw when (t) {
                is SecurityException, is FileNotFoundException -> OperationFailure("PERMISSION_LOST", "Source unavailable", cause = t)
                is IOException -> OperationFailure("IO_ERROR", "Import failed", cause = t)
                else -> t
            }
        }
    }

    private fun archive(source: Source): String {
        val sha = digest()
        active()
        source.open().use { input ->
            val tail = ZipStreamTail(input)
            val raw = BufferedInputStream(DigestInputStream(tail, sha), buffer.size)
            ZipInputStream(raw).use { zip ->
                var count = 0
                while (true) {
                    active()
                    val entry = zipRead { zip.nextEntry } ?: break
                    limits.checkEntryCount(++count)
                    if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) fail("ZIP_INVALID")
                    val path = entry.name
                    val reason = skipReason(path)
                    if (reason != null) skipped.add(SkippedEntry(path, reason))
                    consume(path, count, entry.size, reason == null, zip, entry)
                }
                if (count == 0) fail("ZIP_INVALID")
                // Include unread central directory and archive comment in the raw fingerprint.
                while (true) {
                    active()
                    val read = raw.read(buffer)
                    if (read < 0) break
                    if (read == 0) fail("IO_ERROR")
                }
                tail.verifyEnd(count)
                if (source.size != null && source.size >= 0 && source.size != tail.consumed) fail("SOURCE_CHANGED")
            }
        }
        return sha.hex()
    }

    private inline fun <T> zipRead(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw OperationFailure("ZIP_INVALID", "Invalid ZIP entry", cause = e)
    } catch (e: IllegalArgumentException) {
        throw OperationFailure("ZIP_INVALID", "Invalid ZIP metadata", cause = e)
    }

    // Same order-independent descriptor encoding as ChatStamp SharedExportImporter.
    private fun raw(sources: List<Source>): String {
        val descriptors = mutableListOf<String>()
        val order = mutableMapOf<File, String>()
        sources.forEachIndexed { index, source ->
            active()
            val name = source.name
            val reason = skipReason(name)
            val item = if (reason == null) source.open().use {
                consume(name, index + 1, source.size ?: -1, true, it, null)
            } else {
                skipped.add(SkippedEntry(name, reason))
                null
            }
            val bytes = name.toByteArray()
            val key = digest().apply {
                update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                update(bytes)
                update(ByteBuffer.allocate(8).putLong(item?.file?.length() ?: 0L).array())
                update((item?.digest ?: "skipped:$reason").toByteArray(Charsets.US_ASCII))
            }.hex()
            descriptors += key
            if (item != null) order[item.file] = key
        }
        entries.sortBy { order.getValue(it.file) }
        return digest().apply {
            update("chatstamp-shared-files-v1\u0000".toByteArray())
            descriptors.sorted().forEach { update(it.toByteArray(Charsets.US_ASCII)) }
        }.hex()
    }

    private fun skipReason(path: String): String? {
        if (path.length > 4096) fail("ARCHIVE_LIMIT")
        val normalized = path.replace('\\', '/')
        return when {
            normalized.startsWith('/') || drivePrefix.containsMatchIn(normalized) ||
                normalized.split('/').any { it == ".." } || '\u0000' in normalized -> "unsafe-path"
            normalized.extension() !in supported -> "unsupported-type"
            else -> null
        }
    }

    private fun consume(
        path: String, ordinal: Int, declared: Long, keep: Boolean, input: InputStream, zip: ZipEntry?
    ): Member? {
        // Leave space for the transcript index, metadata commit and preference journals.
        fun space() = if (keep) (freeBytes() - 16L * 1024 * 1024).coerceAtLeast(0) else Long.MAX_VALUE
        if (declared >= 0) limits.checkWrite(0, total, declared, space())
        val base = path.replace('\\', '/').substringAfterLast('/')
        val file = if (!keep) null else {
            val directory = File(target, ordinal.toString())
            if (!directory.mkdir()) fail("IO_ERROR")
            // Every member has a distinct parent, including repeated names and case variants.
            File(directory, base.takeIf { it.toByteArray().size <= 240 && it.none(Char::isISOControl) }
                ?: "attachment.${base.extension()}")
        }
        val sample = if (keep && base.extension() == "txt") ByteArrayOutputStream() else null
        val crc = CRC32()
        val sha = digest()
        var size = 0L
        file?.outputStream().use { output ->
            while (true) {
                active()
                val n = if (zip == null) input.read(buffer) else zipRead { input.read(buffer) }
                if (n < 0) break
                if (n == 0) fail("IO_ERROR")
                active()
                limits.checkWrite(size, total, n.toLong(), space())
                output?.write(buffer, 0, n)
                crc.update(buffer, 0, n)
                if (keep) sha.update(buffer, 0, n)
                if (sample != null && sample.size() < SAMPLE_SIZE) {
                    val length = minOf(n, SAMPLE_SIZE - sample.size())
                    sampled += length
                    if (sampled > MAX_TEXT_BYTES) fail("ARCHIVE_LIMIT")
                    sample.write(buffer, 0, length)
                }
                total += n
                size += n
                progress(total)
            }
            output?.fd?.sync()
        }
        if (zip != null && (zip.size != size || zip.crc != crc.value)) fail("ZIP_INVALID")
        if (zip == null && declared >= 0 && size != declared) fail("SOURCE_CHANGED")
        if (file == null) return null
        val candidate = sample?.toString("UTF-8")?.replace(direction, "")?.replace('\u202f', ' ')
            ?.replace('\u00a0', ' ')?.lineSequence()?.any { header.containsMatchIn(it.trim()) } == true
        return Member(path, file, sha.hex(), candidate).also(entries::add)
    }

    private fun fail(code: String): Nothing = throw OperationFailure(code, code)

    companion object {
        private const val SAMPLE_SIZE = 64 * 1024
        private const val MAX_TEXT_BYTES = 16L * 1024 * 1024
        private val direction = Regex("[\u200e\u200f\u202a-\u202e\u2066-\u2069\ufeff]")
        private val drivePrefix = Regex("^[A-Za-z]:")
        private const val DATE = """(?:\d{4}[./-]\d{1,2}[./-]\d{1,2}|\d{1,2}[./-]\d{1,2}[./-]\d{2,4})"""
        private const val TIME = """\d{1,2}[:.]\d{2}(?:[:.]\d{2})?(?:\s*[AP]\.?\s*M\.?)?"""
        private val header = Regex("""^(?:\[$DATE,?\s*$TIME\]|$DATE,?\s*$TIME\s*-)\s*[^:]+:""", RegexOption.IGNORE_CASE)
        private val supported = setOf(
            "txt","jpg","jpeg","png","heic","webp","mp4","mov","m4v","3gp",
            "opus","ogg","m4a","mp3","aac","gif","pdf","doc","docx","vcf","xls","xlsx","ppt","pptx","zip"
        )
    }
}
