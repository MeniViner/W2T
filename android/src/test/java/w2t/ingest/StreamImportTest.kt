package w2t.ingest

// Characterization adapted from ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff:
// StreamingImportTest, WhatsAppShareIntakeTest and ZipIntegrityTest.
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val out get() = File(temp.root, "import")
    private val chat = "\uFEFF[13/12/2026, 09:17:32] Dana: שלום\r\nעוד שורה".toByteArray()
    private val androidChat = "2020-03-16, 15:15 - Alex: Test\n".toByteArray()
    private val media = byteArrayOf(7, 11, 1)
    private fun src(name: String, data: ByteArray) = Source(name, data.size.toLong()) { data.inputStream() }
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { archive ->
            for ((name, value) in files) {
                archive.putNextEntry(ZipEntry(name))
                archive.write(value)
                archive.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(data).joinToString("") { "%02x".format(it) }
    private fun readZip(bytes: ByteArray) = StreamImport(out).read(listOf(src("export.zip", bytes)))
    private fun fails(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(OperationFailure::class.java) { block() }.code)
        assertFalse(out.exists())
    }

    @Test fun preservesBytesAndHashesAndDuplicateBasenamesWithoutRecreatingPaths() {
        val bytes = zip("Chat/_chat.txt" to chat, "a/photo.jpg" to media,
            "b/photo.jpg" to media.reversedArray(), "../outside.pdf" to media,
            "app.exe" to media, "notes.txt" to "notes".toByteArray())
        val result = readZip(bytes)
        assertEquals(sha(bytes), result.hash)
        assertEquals(sha(chat), result.digests[result.transcript])
        assertArrayEquals(chat, result.transcript.readBytes())
        assertEquals(2, result.media.count { it.name == "photo.jpg" })
        assertEquals(3, result.media.toSet().size)
        assertEquals(setOf("a/photo.jpg","b/photo.jpg","notes.txt"), result.media.map { result.paths[it] }.toSet())
        assertEquals(setOf("unsafe-path", "unsupported-type"), result.skipped.map { it.reason }.toSet())
        assertFalse(File(temp.root, "outside.pdf").exists())
        assertEquals(4, out.walk().count { it.isFile })
    }

    @Test fun standaloneTextAndNestedArchivesAreNotExpanded() {
        val nested = zip("_chat.txt" to androidChat)
        val result = StreamImport(out).read(listOf(src("_chat.txt", chat), src("part.zip", nested)))
        assertArrayEquals(nested, result.media.single().readBytes())
        out.deleteRecursively()
        assertTrue(StreamImport(out).read(listOf(src("_chat.txt", chat))).media.isEmpty())
        out.deleteRecursively()
        assertArrayEquals(nested, readZip(zip("_chat.txt" to chat, "part.zip" to nested)).media.single().readBytes())
    }

    @Test fun rawShareFingerprintAndOrderingDoNotDependOnUriOrder() {
        fun hash(sources: List<Source>): String {
            val result = StreamImport(out).read(sources)
            val key = result.hash + result.media.map { result.digests[it] }.joinToString()
            out.deleteRecursively()
            return key
        }
        val batch = listOf(src("_chat.txt", chat), src("p.jpg", media), src("p.jpg", chat))
        assertEquals(hash(batch), hash(batch.reversed()))
        assertNotEquals(hash(batch), hash(batch.dropLast(1) + src("p.jpg", media)))
    }

    @Test fun rejectsTruncatedEndAndDamagedDescriptor() {
        val bytes = zip("_chat.txt" to chat)
        fails("ZIP_INVALID") { readZip(bytes.copyOf(bytes.size - 1)) }
        val start = bytes.toList().windowed(4).indexOf(listOf<Byte>(0x50,0x4b,7,8))
        assertTrue(start > 0)
        bytes[start+4] = (bytes[start+4].toInt() xor 1).toByte()
        fails("ZIP_INVALID") { readZip(bytes) }
    }

    @Test fun unselectedAndUnsupportedMembersCountAgainstLimits() {
        val bytes = zip("_chat.txt" to chat, "ignored.exe" to ByteArray(80))
        fails("ARCHIVE_LIMIT") {
            StreamImport(out, ArchiveLimits(maxTotalBytes = 100)).read(listOf(src("chat.zip", bytes)))
        }
        fails("ARCHIVE_LIMIT") {
            StreamImport(out, ArchiveLimits(maxEntries = 1)).read(listOf(src("chat.zip", bytes)))
        }
    }

    @Test fun noTranscriptUnsupportedBatchAndBrokenStreamLeaveNoOutput() {
        fails("NO_TRANSCRIPT") { StreamImport(out).read(listOf(src("p.jpg", media))) }
        fails("NO_TRANSCRIPT") { StreamImport(out).read(listOf(src("other.txt", media))) }
        fails("SHARE_INVALID") { StreamImport(out).read(listOf(src("a.zip", chat), src("b.zip", media))) }
        fails("PERMISSION_LOST") {
            StreamImport(out).read(listOf(src("_chat.txt", chat), Source("media.jpg", null) { throw SecurityException() }))
        }
        fails("IO_ERROR") {
            StreamImport(out).read(listOf(Source("_chat.txt", null) { object : InputStream() {
                override fun read(): Int = throw IOException()
            }}))
        }
    }

    @Test fun progressAndCancellationCleanUpAfterFirstPayloadChunk() {
        var progress = 0L
        assertThrows(CancellationException::class.java) {
            StreamImport(out, progress = { progress = it; throw CancellationException() })
                .read(listOf(src("_chat.txt", chat), src("p.jpg", media)))
        }
        assertEquals(chat.size.toLong(), progress)
        assertFalse(out.exists())
    }

    @Test fun lowSpaceAndChangedProviderLengthLeavePriorCommitUntouched() {
        val committed = File(temp.root, "committed").apply { writeBytes(chat) }
        fails("NO_SPACE") {
            StreamImport(out, freeBytes = { 1L }).read(listOf(src("_chat.txt", chat)))
        }
        val archive = zip("_chat.txt" to chat)
        fails("SOURCE_CHANGED") {
            StreamImport(out).read(listOf(Source("export.zip", archive.size + 1L) { archive.inputStream() }))
        }
        assertArrayEquals(chat, committed.readBytes())
    }

    @Test fun existingDestinationIsNeverOwnedOrRemoved() {
        out.mkdir()
        val existing = File(out, "existing").apply { writeBytes(media) }
        assertThrows(OperationFailure::class.java) { StreamImport(out).read(listOf(src("_chat.txt", chat))) }
        assertArrayEquals(media, existing.readBytes())
    }

    @Test fun ambiguousConversationRequiresExplicitChoice() {
        val batch = listOf(src("export.zip", zip("_chat.txt" to chat, "other.txt" to androidChat)))
        val choice = assertThrows(TranscriptChoice::class.java) { StreamImport(out).read(batch) }
        assertEquals(listOf("_chat.txt", "other.txt"), choice.paths)
        assertFalse(out.exists())
        val result = StreamImport(out).read(batch, 1, choice.hash)
        assertArrayEquals(androidChat, result.transcript.readBytes())
        assertArrayEquals(chat, result.media.single().readBytes())
    }
}
