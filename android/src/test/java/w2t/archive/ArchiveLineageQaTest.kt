package w2t.archive

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments

/** Simulate independently written, digest-valid generations in a partially visible listing. */
class ArchiveLineageQaTest {
    private val scratch = Files.createTempDirectory("w2t-lineage").toFile()
    private val data = linkedMapOf<String, ByteArray>()
    private var sends = 0
    private val documents = object : CloudDocuments {
        override suspend fun labels() = data.keys.toList()
        override suspend fun snapshot() = labels().map { label ->
            CloudDocument(label, data.getValue(label).size.toLong(), "index-v1") { download(label, it) }
        }
        override suspend fun download(label: String, destination: File) = destination.writeBytes(data.getValue(label))
        override suspend fun upload(label: String, file: File) {
            sends++
            data[label] = file.readBytes()
        }
    }
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)
    private val third = "c".repeat(64)

    @After fun cleanup() { scratch.deleteRecursively() }

    private fun add(id: String, generation: Int, vararg history: String, deleted: Boolean = false): String {
        val bytes = JSONObject().put("magic", "W2T-INDEX-V1").put("conversationId", id)
            .put("deleted", deleted).put("currentArchiveLabel", history.first().takeUnless { deleted })
            .put("generation", generation).put("history", JSONArray(history.toList())).toString().toByteArray()
        return digestArchiveBytes(bytes).also { data[it] = bytes }
    }

    @Test fun laterLiveGenerationCannotUndoAnObservedTombstone() = runBlocking {
        // Writer 1 deleted at g2. Writer 2 saw another g2 and advanced. The live g2 is
        // currently missing from this listing. No supported API can restore a tombstone.
        add("family", 1, first)
        add("family", 2, first, deleted = true)
        val orphan = add("family", 3, third, second, first)
        add("unrelated", 1, second)
        val index = ConversationIndex(documents, scratch)
        assertEquals(second, index.getLatest("unrelated"))
        assertNull("A higher number alone cannot undo a deletion", index.getLatest("family"))
        assertFalse(index.register("family", "d".repeat(64)))
        assertEquals(0, sends)
        data.remove(orphan)
        val healthy = ConversationIndex(documents, scratch)
        assertTrue(healthy.isDeleted("family"))
        assertNull(healthy.getLatest("family"))
    }

    @Test fun adjacentLiveGenerationsWithIncompatibleParentsAreNotAChain() = runBlocking {
        add("family", 1, first)
        add("family", 2, third, second)
        add("other", 1, first)
        val index = ConversationIndex(documents, scratch)
        assertEquals(first, index.getLatest("other"))
        assertTrue("Known parent contradicts the next generation", index.catalog().blocked("family"))
        assertNull(index.getLatest("family"))
        assertFalse(index.register("family", "d".repeat(64)))
        assertEquals(0, sends)
    }

    @Test fun losingAPreviouslyObservedTombstoneCannotResurrectTheOlderHead() = runBlocking {
        add("family", 1, first)
        val tombstone = add("family", 2, first, deleted = true)
        val index = ConversationIndex(documents, scratch)
        assertTrue(index.isDeleted("family"))
        val hidden = data.remove(tombstone)!!
        assertNull(index.getLatest("family"))
        assertFalse(index.register("family", second))
        assertEquals(0, sends)
        data[tombstone] = hidden
        assertTrue(index.isDeleted("family"))
    }
}
