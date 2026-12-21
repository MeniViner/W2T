package w2t.archive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.Transcript
import w2t.cloud.AccountWrites
import w2t.cloud.CloudDocuments
import w2t.cloud.fullHash
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery

class CloudChatVaultTest {
    @get:Rule val temp = TemporaryFolder()
    private val password get() = "Synthetic round trip 13".toCharArray()
    private val wire = SyntheticChannel()
    private val source get() = File(temp.root, "library")
    private val roots = mapOf("north" to "north", "south" to "south")

    // Each installation starts with an empty journal, no local index, and no cached payloads.
    private suspend fun installation(first: Boolean = false) =
        AccountWrites(19L, wire, temp.newFolder(), ByteArray(32) { it.toByte() },
            alive = { true }, gapMillis = 1L).open(password, create = first)

    private fun populate(id: String, count: Int, folder: String = id) {
        val dir = source.resolve(folder).apply { mkdirs() }
        dir.resolve("record.json").writeText("""{"title":"sensitive-$id"}""")
        dir.resolve("photo.jpg").writeBytes(ByteArray(410_000) { (it % 163).toByte() })
        dir.resolve("chat.txt").writeText((1..count).joinToString("\n") {
            val text = when (it) {
                1, 3 -> "<attached: photo.jpg>"
                7, 8 -> "duplicate"
                12 -> "hello\nשלום 🌊"
                21 -> "<attached: missing.jpg>"
                else -> "$id item $it"
            }
            "29/03/2026, 00:01 - Dana: $text"
        })
        dir.resolve(".w2t-pages").apply { mkdirs() }.resolve("cache").writeText("private page")
    }

    private suspend fun verifyFresh(north: Int, northSource: String = "north") {
        val drive = installation()
        val target = temp.newFolder().resolve("restored")
        try {
            CloudChatVault(drive.chats, drive.identity, temp.newFolder()).restore(target, password)
        } finally { drive.close() }
        assertEquals(roots.keys, target.list()!!.toSet())
        for (id in roots.keys) {
            val original = source.resolve(if (id == "north") northSource else id)
            val restored = target.resolve(id)
            fun parse(dir: File) = Transcript.parse(dir.resolve("chat.txt").readText(), "Asia/Jerusalem", true)
            val rows = parse(restored)
            assertEquals(if (id == "north") north else 30, rows.size)
            assertEquals(parse(original), rows)
            assertEquals(rows[6], rows[7])
            assertEquals("hello\nשלום 🌊", rows[11].text)
            val links = Transcript.match(rows, listOf("photo.jpg"), emptyList())
            assertEquals(mapOf(0 to 0, 2 to 0), links.linked)
            assertEquals(setOf(20), links.missing)
            for (file in listOf("photo.jpg", "chat.txt", "record.json")) {
                assertEquals(fullHash(original.resolve(file)), fullHash(restored.resolve(file)))
            }
            assertFalse(restored.resolve(".w2t-pages").exists())
        }
    }

    @Test fun cleanClientDedupAndInterruptedAppend() = runBlocking {
        roots.keys.forEach { populate(it, 30) }
        val writer = installation(first = true)
        try {
            val archive = CloudChatVault(writer.chats, writer.identity, temp.newFolder())
            // Key envelope + two metadata objects + two transcripts + one shared image + commit.
            assertEquals(7, archive.backup(source, roots, password))
            assertEquals(1, wire.created)
            assertTrue(writer.files().isEmpty())
            assertEquals(1, wire.bytes.values.count { it.size > 400_000 })
            assertTrue(wire.bytes.values.none { it.toString(Charsets.ISO_8859_1).contains("sensitive-") })
            assertTrue(wire.rows.none { it.caption.contains("photo.jpg") || it.caption.contains("north") })
            verifyFresh(30)
            val before = wire.rows.size
            assertEquals(0, archive.backup(source, roots, password))
            assertEquals(before, wire.rows.size)
            populate("north", 35, "newer")
            val latest = mapOf("newer" to "north") // Absence of South locally must not remove it.
            var sends = 0
            val interrupt = object : CloudDocuments by writer.chats {
                override suspend fun upload(label: String, file: File) {
                    if (++sends == 2) throw IOException("Interrupted before manifest")
                    writer.chats.upload(label, file)
                }
            }
            val interrupted = CloudChatVault(interrupt, writer.identity, temp.newFolder())
            assertTrue(runCatching { interrupted.backup(source, latest, password) }.exceptionOrNull() is IOException)
            assertEquals(before + 1, wire.rows.size)
            verifyFresh(30)
            assertEquals(1, archive.backup(source, latest, password))
            verifyFresh(35, "newer")
            assertEquals(before + 2, wire.rows.size)
            assertEquals(1, wire.bytes.values.count { it.size > 400_000 })
            assertEquals(1, wire.created)
        } finally { writer.close() }
    }

    @Test fun corruptCiphertextOrWrongRecoveryKeyNeverPublishes() = runBlocking {
        roots.keys.forEach { populate(it, 30) }
        val writer = installation(first = true)
        try {
            val archive = CloudChatVault(writer.chats, writer.identity, temp.newFolder())
            archive.backup(source, roots, password)
            val target = temp.newFolder().resolve("missing")
            val before = wire.rows.size
            assertTrue(runCatching { archive.restore(target, "incorrect test pass".toCharArray()) }.isFailure)
            assertFalse(target.exists())
            val image = wire.bytes.values.single { it.size > 400_000 }
            image[image.lastIndex] = (image.last().toInt() xor 1).toByte()
            assertTrue(runCatching { archive.restore(target, password) }.isFailure)
            assertFalse(target.exists())
            assertEquals(before, wire.rows.size)
        } finally { writer.close() }
    }

    /** Only this wire is synthetic. The production scheduler, binding and encryption all run. */
    internal class SyntheticChannel : CloudWire {
        val bytes = mutableMapOf<Long, ByteArray>()
        val rows = mutableListOf<RemoteDocument>()
        private var channel: CloudDrive? = null
        var created = 0
        override suspend fun account() = 19L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String): CloudDrive {
            check(channel == null)
            created++
            return CloudDrive(account, -910L, marker).also { channel = it }
        }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        override suspend fun documents(drive: CloudDrive) = rows.toList().asReversed()
        override suspend fun send(
            drive: CloudDrive, file: File, caption: String, onPending: suspend (Long) -> Unit,
            progress: (Long, Long) -> Unit
        ): RemoteDocument {
            verify(drive)
            val id = rows.size + 1L
            bytes[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { rows.add(it) }
        }
        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            verify(drive)
            target.writeBytes(bytes.getValue(document.messageId))
        }
    }
}
