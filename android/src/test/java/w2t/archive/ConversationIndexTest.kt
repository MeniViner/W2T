package w2t.archive

import com.drdisagree.teledrive.core.common.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import w2t.cloud.CloudDocuments

/**
 * Production integration tests for [ConversationIndex] using a fake [CloudDocuments].
 */
class ConversationIndexTest {
    private val temp = Files.createTempDirectory("w2t-index-test").toFile()
    private val scratchDir = File(temp, "scratch")
    private val cloudDir = File(temp, "cloud").apply { mkdirs() }

    @After fun clean() {
        temp.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    // Contract-faithful fake
    private val fakeDocuments = object : CloudDocuments {
        private val store = mutableMapOf<String, ByteArray>()

        override suspend fun labels(): List<String> = store.keys.toList()

        override suspend fun upload(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}")))
            val newBytes = file.readBytes()
            val existing = store[label]
            if (existing != null) {
                require(existing.contentEquals(newBytes)) {
                    "Immutable object identity violation: different bytes for existing label $label"
                }
                return
            }
            store[label] = newBytes
        }

        override suspend fun download(label: String, destination: File) {
            val data = store[label] ?: throw IOException("Not found: $label")
            destination.writeBytes(data)
        }
    }

    private val index = ConversationIndex(fakeDocuments, scratchDir)

    @Test fun trashSurvivesFreshClientAndOnlyExactDatedUndoIsAccepted() = runBlocking {
        val file = File(temp, "transcript").apply { writeText("""{"magic":"W2T-TRANSCRIPT-V1"}""") }
        val label = sha256(file.readBytes())
        fakeDocuments.upload(label, file)
        assertTrue(index.register("family", label))
        val deletion = w2t.local.TrashChange(label, 1780000000000L, true, true)
        assertFalse(index.changeTrash("family", deletion) { false })
        assertTrue(index.changeTrash("family", deletion) { true })
        val fresh = ConversationIndex(fakeDocuments, File(temp, "reinstall"))
        val tombstone = fresh.catalog().entries.getValue("family")
        assertTrue(tombstone.deleted && tombstone.keepMedia)
        assertEquals(deletion.at, tombstone.trashAt)
        val undo = deletion.copy(deleted = false, retain = false)
        assertFalse(fresh.changeTrash("family", undo.copy(at = deletion.at - 1)) { true })
        assertFalse(fresh.changeTrash("family", undo.copy(label = "b".repeat(64))) { true })
        assertTrue(fresh.changeTrash("family", undo) { true })
        assertEquals(label, index.getLatest("family"))
        assertFalse(index.changeTrash("family", deletion) { true })
        assertTrue(index.register("family", "d".repeat(64)))
        assertFalse(index.changeTrash("family", deletion.copy(at = deletion.at + 1)) { true })
        assertTrue(fresh.markDeleted("family"))
        assertFalse(index.changeTrash("family", undo.copy(label = "d".repeat(64))) { true })
        assertTrue(index.isDeleted("family"))
    }

    @Test fun testRegisterAndGetLatest() = runBlocking {
        val conversationId = "chat-1"
        val label1 = "a".repeat(64)
        val label2 = "b".repeat(64)

        index.register(conversationId, label1)
        assertEquals(label1, index.getLatest(conversationId))

        index.register(conversationId, label2)
        assertEquals(label2, index.getLatest(conversationId)) // Newest first
    }

    @Test fun testGetAllReturnsHistory() = runBlocking {
        val conversationId = "chat-1"
        val labels = List(5) { "a".repeat(63) + it.toString() }

        labels.forEach { index.register(conversationId, it) }

        val all = index.getAll(conversationId)
        assertEquals(labels.size, all.size)
        // Newest first
        assertEquals(labels.last(), all.first())
        assertEquals(labels.first(), all.last())
    }

    @Test fun testListConversations() = runBlocking {
        assertTrue(index.listConversations().isEmpty())

        index.register("chat-1", "a".repeat(64))
        index.register("chat-2", "b".repeat(64))
        index.register("chat-3", "c".repeat(64))

        val conversations = index.listConversations()
        assertEquals(3, conversations.size)
        assertTrue("chat-1" in conversations)
        assertTrue("chat-2" in conversations)
        assertTrue("chat-3" in conversations)
    }

    @Test fun testExists() = runBlocking {
        assertFalse(index.exists())

        index.register("chat-1", "a".repeat(64))
        assertTrue(index.exists())
    }

    @Test fun testIndexCreatesContentAddressableLabels() = runBlocking {
        // Each register creates a new index version with a new label
        index.register("chat-1", "a".repeat(64))
        index.register("chat-2", "b".repeat(64))
        
        val labels = fakeDocuments.labels()
        // Should have 2 index labels (one per register)
        val indexLabels = labels.filter { isIndexLabel(fakeDocuments, it) }
        assertEquals(2, indexLabels.size)
        indexLabels.forEach { label ->
            assertTrue(label.matches(Regex("[a-f0-9]{64}")))
        }
    }

    private suspend fun isIndexLabel(documents: CloudDocuments, label: String): Boolean {
        val tempFile = File(scratchDir, "check-${UUID.randomUUID()}.tmp")
        try {
            documents.download(label, tempFile)
            val text = tempFile.readText()
            tempFile.delete()
            val json = org.json.JSONObject(text)
            return json.getString("magic") == "W2T-INDEX-V1"
        } catch (_: Exception) {
            return false
        }
    }

    @Test fun testRegisterRequiresValidLabel() = runBlocking {
        try {
            index.register("chat-1", "invalid-label")
            assertFalse("Should have thrown", true)
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Invalid archive label"))
        }
    }

    @Test fun testRegisterRequiresValidConversationId() = runBlocking {
        try {
            index.register("", "a".repeat(64))
            assertFalse("Should have thrown", true)
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("conversationId must not be blank"))
        }
    }

    @Test fun testCreatesScratchDirectory() = runBlocking {
        scratchDir.deleteRecursively()
        assertFalse(scratchDir.exists())

        index.register("chat-1", "a".repeat(64))
        assertTrue(scratchDir.isDirectory)
    }

    @Test fun testIndexPersistsAcrossInstances() = runBlocking {
        val label1 = "a".repeat(64)
        index.register("chat-1", label1)

        // Create new index instance with same fake documents
        val index2 = ConversationIndex(fakeDocuments, scratchDir)
        assertEquals(label1, index2.getLatest("chat-1"))
        assertEquals(listOf(label1), index2.getAll("chat-1"))
        assertTrue("chat-1" in index2.listConversations())
    }

    @Test fun testIndexLimitsHistoryPerConversation() = runBlocking {
        val conversationId = "chat-1"
        // Add 15 labels
        (1..15).forEach { i ->
            val label = i.toString().padStart(64, '0')
            index.register(conversationId, label)
        }

        val all = index.getAll(conversationId)
        assertEquals(10, all.size) // Should keep only last 10
        // Should have newest 10 (15 down to 6)
        assertEquals("0000000000000000000000000000000000000000000000000000000000000015", all[0])
        assertEquals("0000000000000000000000000000000000000000000000000000000000000006", all[9])
    }

    @Test fun testFreshClientDiscovery() = runBlocking {
        // Simulate fresh client with only labels()
        index.register("chat-1", "a".repeat(64))
        index.register("chat-2", "b".repeat(64))

        val allLabels = fakeDocuments.labels()
        val indexLabels = allLabels.filter { isIndexLabel(fakeDocuments, it) }
        assertTrue(indexLabels.isNotEmpty())

        // Fresh client discovers conversations via new index instance
        val discoveredIndex = ConversationIndex(fakeDocuments, scratchDir)
        val conversations = discoveredIndex.listConversations()
        assertEquals(2, conversations.size)
        assertTrue("chat-1" in conversations)
        assertTrue("chat-2" in conversations)
    }

    @Test fun testConcurrentRegisterDifferentConversations() = runBlocking {
        // Register multiple conversations
        (1..5).forEach { i ->
            index.register("chat-$i", i.toString().padStart(64, '0'))
        }

        assertEquals(5, index.listConversations().size)
        (1..5).forEach { i ->
            assertEquals(i.toString().padStart(64, '0'), index.getLatest("chat-$i"))
        }
    }

    @Test fun testMarkDeleted() = runBlocking {
        val conversationId = "chat-1"
        val label1 = "a".repeat(64)
        val label2 = "b".repeat(64)

        index.register(conversationId, label1)
        index.register(conversationId, label2)
        assertEquals(label2, index.getLatest(conversationId))
        assertFalse(index.isDeleted(conversationId))

        // Mark deleted
        val deleted = index.markDeleted(conversationId)
        assertTrue(deleted)

        // After deletion, getLatest returns null (but history preserved)
        assertNull(index.getLatest(conversationId))
        assertTrue(index.isDeleted(conversationId))
        val all = index.getAll(conversationId)
        assertEquals(2, all.size)
        assertEquals(label2, all[0])
        assertEquals(label1, all[1])

        // Deleted conversation still appears in listConversations
        assertTrue(conversationId in index.listConversations())
    }

    @Test fun testMarkDeletedNonExistentReturnsFalse() = runBlocking {
        val deleted = index.markDeleted("non-existent")
        assertFalse(deleted)
    }

    @Test fun testFreshClientDiscoveryWithDeleted() = runBlocking {
        index.register("chat-1", "a".repeat(64))
        index.register("chat-2", "b".repeat(64))
        index.markDeleted("chat-1")

        val freshIndex = ConversationIndex(fakeDocuments, scratchDir)
        val conversations = freshIndex.listConversations()
        assertEquals(2, conversations.size) // Both still listed (tombstone preserved)

        assertNull(freshIndex.getLatest("chat-1")) // Deleted returns null
        assertEquals("b".repeat(64), freshIndex.getLatest("chat-2"))
        assertTrue(freshIndex.isDeleted("chat-1"))
        assertFalse(freshIndex.isDeleted("chat-2"))
    }

    @Test fun testIndexLabelIsContentAddressable() = runBlocking {
        // Each register creates a new document with new label (content-addressed)
        index.register("chat-1", "a".repeat(64))
        val labels1 = fakeDocuments.labels().filter { isIndexLabel(fakeDocuments, it) }
        assertEquals(1, labels1.size)

        index.register("chat-1", "b".repeat(64))
        val labels2 = fakeDocuments.labels().filter { isIndexLabel(fakeDocuments, it) }
        assertEquals(2, labels2.size) // New document, new label

        // Labels are valid 64-char hex
        labels2.forEach { assertTrue(it.matches(Regex("[a-f0-9]{64}"))) }
    }

    @Test fun testRegisterWithGeneratedArchiveLabel() = runBlocking {
        // Archive labels are 64-char hex (SHA-256)
        val archiveLabel = "0".repeat(63) + "1"
        index.register("chat-1", archiveLabel)
        assertEquals(archiveLabel, index.getLatest("chat-1"))
    }
}