package w2t.archive

import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments

class ArchiveConflictTest {
    private val scratch = Files.createTempDirectory("conflict").toFile()
    @After fun cleanup() { scratch.deleteRecursively() }

    private val data = linkedMapOf<String, ByteArray>()
    private var reverse = false
    private var sends = 0
    private var listingError: Exception? = null
    private var downloadError: Exception? = null
    private val documents = object : CloudDocuments {
        override suspend fun labels() = data.keys.toList()
        override suspend fun snapshot(): List<CloudDocument> {
            listingError?.let { throw it }
            return labels().map { label ->
                CloudDocument(label, data.getValue(label).size.toLong(), "index-v1") { download(label, it) }
            }.let { if (reverse) it.reversed() else it }
        }
        override suspend fun download(label: String, destination: File) {
            downloadError?.let { throw it }
            destination.writeBytes(data.getValue(label))
        }
        override suspend fun upload(label: String, file: File) { sends++; data[label] = file.readBytes() }
    }
    private fun add(id: String, label: String, deleted: Boolean = false) {
        val bytes = JSONObject().put("magic", "W2T-INDEX-V1").put("conversationId", id)
            .put("deleted", deleted).put("currentArchiveLabel", label.takeUnless { deleted })
            .put("generation", 1).put("history", JSONArray(listOf(label))).toString().toByteArray()
        data[digestArchiveBytes(bytes)] = bytes
    }

    @Test fun divergentHeadsBlockRecoveryAndWritesInEitherOrder() = runBlocking {
        for (deleted in listOf(false, true)) {
            data.clear()
            add("other", "e".repeat(64))
            add("family", "a".repeat(64))
            add("family", "b".repeat(64), deleted)
            for (order in listOf(false, true)) {
                reverse = order
                val index = ConversationIndex(documents, scratch)
                assertNull(index.getLatest("family"))
                assertEquals("e".repeat(64), index.getLatest("other"))
                assertFalse(index.register("family", "c".repeat(64)))
                assertFalse(index.markDeleted("family"))
                assertEquals(0, sends)
            }
        }
    }

    @Test fun distantParentRequiresContinuousAncestry() = runBlocking {
        val index = ConversationIndex(documents, scratch)
        val labels = (1..15).map { it.toString().padStart(64, '0') }
        labels.forEach { assertTrue(index.register("family", it)) }
        val complete = index.catalog()
        assertEquals(labels.reversed(), complete.ancestry(complete.entries.getValue("family")))
        data.remove(data.keys.elementAt(12))
        val incomplete = ConversationIndex(documents, scratch).catalog()
        assertEquals(-1, incomplete.ancestry(incomplete.entries.getValue("family")).indexOf(labels.first()))
        assertTrue(index.catalog().blocked("family"))
    }

    @Test fun damagedKnownConversationDoesNotHideIndependentChat() = runBlocking {
        add("other", "e".repeat(64))
        add("family", "bad")
        val index = ConversationIndex(documents, scratch)
        assertEquals("e".repeat(64), index.getLatest("other"))
        assertFalse(index.register("family", "a".repeat(64)))
        assertEquals(0, sends)
    }

    @Test fun unknownDamageCannotHideDeletionThenHealthyRescanWorks() = runBlocking {
        add("family", "e".repeat(64))
        val valid = data.keys.single()
        for (label in listOf("x", "d".repeat(64), digestArchiveBytes("unsupported".toByteArray()))) {
            data[label] = "unsupported".toByteArray()
            val index = ConversationIndex(documents, scratch)
            assertNull(index.getLatest("family"))
            assertFalse(index.register("new", "a".repeat(64)))
            assertEquals(0, sends)
            data.remove(label)
            assertEquals(listOf(valid), data.keys.toList())
            assertEquals("e".repeat(64), index.getLatest("family"))
        }
    }

    @Test fun incompleteListingAndTransportFailuresNeverAuthorizeWrites() = runBlocking {
        add("family", "b".repeat(64))
        for (failure in listOf(IOException(), CancellationException(), TelegramException(429, "wait", 80))) {
            for (listing in listOf(true, false)) {
                listingError = failure.takeIf { listing }
                downloadError = failure.takeUnless { listing }
                val error = runCatching { ConversationIndex(documents, scratch).register("new", "c".repeat(64)) }
                    .exceptionOrNull()
                assertEquals(failure.javaClass, error?.javaClass)
                assertEquals(0, sends)
            }
        }
    }
}
