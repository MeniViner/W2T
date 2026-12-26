package w2t.local

import com.drdisagree.teledrive.core.telegram.PHOTO_BYTES
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import w2t.archive.archiveConversationId
import w2t.archive.digestArchiveBytes

// ChatImport/StreamImport expose a transcript, media paths and digests. Neither Transcript.match
// nor TranscriptArchive defines an avatar relation. In particular, an unlinked image is still
// ordinary conversation media. This optional local choice is never a new archive attachment.
private val grapheme = Regex("""\X""")
internal fun conversationInitial(title: String): String =
    grapheme.find(title.trimStart { it.isWhitespace() || it in "\u200e\u200f\u2066\u2067\u2068\u2069" })
        ?.value?.uppercase()?.ifBlank { null } ?: "?"

/** Private alongside local page indexes, outside the manifest and its media, cache and backup
 * totals. The library retains this directory across merges and removes it with the conversation.
 * An old folder name can be used to locate the record, never to identify the choice. */
internal class ApprovedPhotos(
    private val library: File,
    private val owner: Long,
    private val active: () -> Boolean,
    private val legacyFolder: (String) -> String? = { null }
) {
    private fun target(id: String): File? {
        if (!active() || owner <= 0 || !archiveConversationId.matches(id)) return null
        val record = File(library, id).takeIf { File(it, "record.json").isFile }
            ?: legacyFolder(id)?.takeIf(archiveConversationId::matches)?.let { File(library, it) }
            ?: return null
        if (!File(record, "record.json").isFile || record.canonicalFile.parentFile != library.canonicalFile) return null
        val hash = digestArchiveBytes("$owner/$id".toByteArray())
        return File(record, ".w2t-pages/avatar-$hash").also {
            check(it.canonicalFile == it.absoluteFile)
        }
    }

    fun read(id: String): ByteArray? {
        val file = target(id) ?: return null
        if (!file.isFile || file.length() !in 1..PHOTO_BYTES.toLong()) return null
        return file.readBytes().takeIf { it.size in 1..PHOTO_BYTES && active() }
    }

    fun choose(id: String, bytes: ByteArray?) {
        val file = checkNotNull(target(id))
        if (bytes == null) {
            check(active())
            Files.deleteIfExists(file.toPath())
            return
        }
        require(bytes.size in 1..PHOTO_BYTES)
        val directory = requireNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdir())
        val temp = File.createTempFile("choice", ".tmp", directory)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(target(id) == file && active())
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
}
