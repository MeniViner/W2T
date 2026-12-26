package w2t.local

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.RandomAccess
import java.util.zip.CRC32
import w2t.chat.ChatMessage
import w2t.chat.Transcript

// Intake stays capped at 16 MiB by StreamImport. Merged and restored histories can be larger.
internal const val MAX_SOURCE_BYTES = 64L * 1024 * 1024
private const val MAX_ROW_BYTES = 1024 * 1024
private const val PAGE_BYTES = 192 * 1024
private const val PAGE_ROWS = 128
private const val CACHE_PAGES = 4

private data class Page(
    val first: Int, val count: Int, val offset: Long, val length: Int, val crc: Long
)

private fun ByteArray.crc() = CRC32().also { it.update(this) }.value

private fun DataOutputStream.field(value: String?) {
    if (value == null) {
        writeInt(-1)
    } else {
        require(value.length <= MAX_ROW_BYTES)
        val bytes = value.toByteArray()
        require(size() + 4 + bytes.size <= MAX_ROW_BYTES)
        writeInt(bytes.size)
        write(bytes)
    }
}

private fun DataInputStream.field(): String? {
    val size = readInt()
    if (size == -1) return null
    if (size !in 0..available()) throw IOException("Invalid message page field")
    return ByteArray(size).also { readFully(it) }.toString(Charsets.UTF_8)
}

private fun ChatMessage.encodeRow(): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).apply {
        field(sender)
        field(text)
        field(time)
        writeBoolean(epochMillis != null)
        epochMillis?.let { writeLong(it) }
        field(attachment)
    }
    return bytes.toByteArray().also { require(it.size <= MAX_ROW_BYTES) }
}

private class MessagePages(
    private val file: File,
    private val pages: List<Page>,
    override val size: Int
) : AbstractList<ChatMessage>(), RandomAccess {
    private val cache = LinkedHashMap<Int, List<ChatMessage>>(CACHE_PAGES, 0.75f, true)

    fun relocated(directory: File) = MessagePages(File(directory, file.name), pages, size)

    @Synchronized
    override fun get(index: Int): ChatMessage {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        val location = pages.binarySearchBy(index) { it.first }
        val page = pages[if (location < 0) -location - 2 else location]
        val rows = cache[page.first] ?: read(page).also {
            // One large record may exceed the target page size. Never pin it in the LRU.
            if (page.length <= PAGE_BYTES) {
                if (cache.size == CACHE_PAGES) cache.remove(cache.keys.first())
                cache[page.first] = it
            }
        }
        return rows[index - page.first]
    }

    private fun read(page: Page): List<ChatMessage> {
        val bytes = ByteArray(page.length)
        RandomAccessFile(file, "r").use {
            it.seek(page.offset)
            it.readFully(bytes)
        }
        if (bytes.crc() != page.crc) throw IOException("Damaged transcript page")
        val input = DataInputStream(ByteArrayInputStream(bytes))
        return List(page.count) {
            ChatMessage(
                input.field(),
                input.field() ?: throw IOException("Missing message body"),
                input.field() ?: throw IOException("Missing source time"),
                if (input.readBoolean()) input.readLong() else null,
                input.field()
            )
        }
    }
}

/** After the enclosing staging directory is moved, bind future reads to the retained directory. */
internal fun List<ChatMessage>.relocatePages(indexDir: File): List<ChatMessage> =
    (this as? MessagePages)?.relocated(indexDir) ?: this

/**
 * Supply an app-private index directory outside the imported entries. Rebuild from the original
 * on every open. One atomic publication includes every page; its offsets stay in memory only.
 * Different content or date interpretations cannot invalidate a still-open list.
 */
internal fun pageMessages(
    transcript: File, zone: String, dayFirst: Boolean, indexDir: File
): List<ChatMessage> {
    val sourceSize = transcript.length()
    require(transcript.isFile && sourceSize in 1..MAX_SOURCE_BYTES)
    val directory = indexDir.canonicalFile
    check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
    val temp = File.createTempFile("building-", ".part", directory)
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        val pages = ArrayList<Page>()
        var total = 0
        FileOutputStream(temp).use { raw ->
            val out = DigestOutputStream(raw, digest)
            val buffer = ByteArrayOutputStream()
            var offset = 0L
            var count = 0
            fun publishPage() {
                if (count == 0) return
                val bytes = buffer.toByteArray()
                out.write(bytes)
                pages.add(Page(total - count, count, offset, bytes.size, bytes.crc()))
                offset += bytes.size
                count = 0
                buffer.reset()
            }
            FileInputStream(transcript).use { source ->
                // A growing input must not bypass the source-size limit during decoding.
                val bounded = object : FilterInputStream(source) {
                    var remaining = sourceSize
                    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                        if (remaining == 0L) return -1
                        val n = super.read(bytes, off, minOf(len, remaining.toInt()))
                        if (n > 0) remaining -= n
                        return n
                    }
                    override fun read(): Int {
                        if (remaining == 0L) return -1
                        return super.read().also { if (it != -1) remaining-- }
                    }
                }
                val reader = InputStreamReader(bounded, Charsets.UTF_8.newDecoder()).buffered()
                val lines = reader.lineSequence().onEach {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    require(it.length <= MAX_ROW_BYTES && '\uFFFD' !in it)
                }
                for (message in Transcript.stream(lines, zone, dayFirst)) {
                    val row = message.encodeRow()
                    if (count == PAGE_ROWS || buffer.size() + row.size > PAGE_BYTES) publishPage()
                    buffer.write(row)
                    total++
                    count++
                }
                require(total > 0 && bounded.remaining == 0L && source.channel.size() == sourceSize)
            }
            publishPage()
            raw.fd.sync()
        }
        val id = digest.digest().joinToString("") { "%02x".format(it) }
        val target = File(directory, "v1-$id.pages")
        require(target.canonicalFile != transcript.canonicalFile)
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return MessagePages(target, pages, total)
    } finally {
        temp.delete()
    }
}
