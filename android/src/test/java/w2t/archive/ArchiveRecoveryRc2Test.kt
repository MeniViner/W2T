package w2t.archive

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.BackupObject
import w2t.cloud.CloudDocuments
import w2t.cloud.CloudFile
import w2t.cloud.fullHash
import w2t.local.MAX_SOURCE_BYTES
import w2t.local.Snapshot
import w2t.local.pageMessages

class ArchiveRecoveryRc2Test {
    @get:Rule val temp = TemporaryFolder()

    private fun media(char: Char, kind: String = "raw", bytes: Long = 631) =
        BackupObject(CloudFile("test", "photo", bytes, char.toString().repeat(64)), 22, 1, kind, "1".repeat(64))

    @Test fun authenticateAllOccurrencesWithoutFetchingOriginals() {
        val march = media('a')
        val august = media('b')
        val first = march.file.sha256
        val second = august.file.sha256
        val meta = JSONObject().put("digests", JSONArray(listOf("c".repeat(64))))
            .put("archival", JSONArray(listOf(first)))
            .put("archiveOccurrences", JSONArray(listOf(first, second).map {
                JSONObject().put("attachment", 0).put("archival", it)
            })).put("archiveObjects", JSONObject(mapOf(first to march.receipt(), second to august.receipt())))
            .put("skipped", JSONArray(listOf("missing-in-source.jpg")))
        assertEquals(setOf(first, second), requiredObjects(meta))
        for (bad in listOf(null, media('b', "media"), media('b', bytes = 630), august.copy(messageId = 21),
            august.copy(locator = "0".repeat(64)), august.copy(kind = "file"))) {
            val listing = listOfNotNull(march, bad).associateBy { it.file.sha256 }
            assertEquals(setOf(second), missingObjects(meta, listing) { null })
        }
        assertTrue(missingObjects(meta, mapOf(first to march, second to august)) { null }.isEmpty())
        assertTrue(requiredObjects(JSONObject().put("digests", JSONArray())).isEmpty())
    }

    @Test fun largeHistorySurvivesInterruptedPublicationAndCleanRecovery() = runBlocking {
        val source = temp.newFolder()
        val file = File(source, "chat.txt")
        val body = """quoted " שלום / \""".repeat(170)
        file.bufferedWriter().use { out ->
            repeat(11_000) { out.appendLine("12/03/2018, 14:32 - Dana: $it $body") }
        }
        assertTrue(file.length() > 32L * 1024 * 1024)
        val pages = pageMessages(file, "Asia/Jerusalem", true, temp.newFolder())
        assertEquals(11_000, pages.size)
        val snap = Snapshot(source, "Family", "Asia/Jerusalem", true, file, emptyList(), "rev", 0L, pages,
            paths = emptyList(), skipped = emptyList(), conversationId = "family")
        val record = snap.metadata().put("testNote", body)
        File(source, "record.json").writeText(record.toString())
        val remote = temp.newFolder()
        var refuse = true
        val docs = object : CloudDocuments {
            override suspend fun labels() = remote.list()!!.toList()
            override suspend fun upload(label: String, file: File) {
                val item = File(remote, label)
                if (item.exists()) check(fullHash(item) == fullHash(file)) else file.copyTo(item)
            }
            override suspend fun uploadIndex(label: String, file: File) {
                if (refuse) throw IOException("Synthetic interruption")
                upload(label, file)
            }
            override suspend fun download(label: String, destination: File) {
                File(remote, label).copyTo(destination)
            }
        }
        val scratch = temp.newFolder()
        val archive = TranscriptArchive(docs, scratch)
        val index = ConversationIndex(docs, scratch)
        val captured = TranscriptArchive.Source(snap, null, record.toString(), fullHash(file))
        suspend fun publish() = publishArchive(archive, index, captured) { true }
        assertTrue(runCatching { publish() }.exceptionOrNull() is IOException)
        assertNull(index.getLatest("family"))
        assertEquals(1, docs.labels().size)
        refuse = false
        val label = requireNotNull(publish())
        assertEquals(2, docs.labels().size)
        val clean = temp.newFolder()
        val catalog = ConversationIndex(docs, clean).catalog()
        assertEquals(label, catalog.entries.getValue("family").history.first())
        val destination = temp.newFile()
        val reader = TranscriptArchive(docs, clean)
        requireNotNull(reader.readForInstall("family", catalog.objects.getValue(label))).use {
            destination.outputStream().use(it::copyTranscriptTo)
            assertEquals(body, it.record.getString("testNote"))
        }
        assertEquals(fullHash(file), fullHash(destination))
        assertEquals(pages.last(), pageMessages(destination, "Asia/Jerusalem", true, temp.newFolder()).last())
        assertTrue(clean.listFiles()!!.isEmpty())
        println("source=${file.length()} encoded=${File(remote, label).length()} messages=${pages.size}")
        file.appendText("unexpected")
        assertNull(archive.backup(captured))
        assertEquals(2, docs.labels().size)
    }

    @Test fun acceptedIndexRequiresReadbackEvenOnRetry() = runBlocking {
        val remote = temp.newFolder()
        var unavailable = true
        var sends = 0
        val docs = object : CloudDocuments {
            override suspend fun labels() = remote.list()!!.toList()
            override suspend fun upload(label: String, file: File) {
                sends++
                file.copyTo(File(remote, label))
            }
            override suspend fun download(label: String, destination: File) {
                File(remote, label).copyTo(destination)
            }
            override suspend fun readBack(label: String, destination: File) {
                if (unavailable) throw IOException("Independent read required")
                download(label, destination)
            }
        }
        val label = "8".repeat(64)
        suspend fun register() = ConversationIndex(docs, temp.newFolder()).register("chat", label)
        repeat(2) { assertTrue(runCatching { register() }.exceptionOrNull() is IOException) }
        unavailable = false
        assertTrue(register())
        assertEquals(1, sends)
    }

    @Test fun beyondMergedLimitFailsBeforeCreatingPages() {
        val file = temp.newFile()
        RandomAccessFile(file, "rw").use { it.setLength(MAX_SOURCE_BYTES + 1) }
        val dir = temp.newFolder()
        assertThrows(IllegalArgumentException::class.java) { pageMessages(file, "UTC", false, dir) }
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
