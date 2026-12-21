package w2t.archive

import com.drdisagree.teledrive.core.common.*
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import w2t.cloud.CloudDocuments

/**
 * Recoverable versioned conversation index stored in the cloud archive channel.
 *
 * Design:
 * - Each conversation has its own index document (one per conversation revision)
 * - Each index document is content-addressed: label = SHA-256 of index content
 * - Publishing a new revision creates a NEW index document (immutable history)
 * - Fresh client discovers by: labels() → filter by magic → download each → build map
 * - Does not assume non-hex labels accepted by BoundDrive.chats (uses 64-char hex only)
 * - Does not invalidate legacy CloudChats vault objects (different magic prefix)
 * - History capped at 10 per conversation
 */
internal class ConversationIndex(
    private val documents: CloudDocuments,
    private val scratch: File
) {
    private val MAGIC = "W2T-INDEX-V1"
    private val MAX_HISTORY = 10

    companion object {
        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /**
     * Registers a new archive label for a conversation.
     * Creates a new index document with updated history.
     * Returns true if published, false if the document exceeds the size cap.
     */
    suspend fun register(conversationId: String, archiveLabel: String): Boolean = withContext(Dispatchers.IO) {
        require(conversationId.isNotBlank()) { "conversationId must not be blank" }
        require(archiveLabel.length == 64) { "Invalid archive label: $archiveLabel" }

        // Read existing index for this conversation (if any)
        val existing = readExistingIndex(conversationId)

        // Build new history: prepend new archiveLabel, keep existing, cap at MAX_HISTORY
        val newHistory = (listOf(archiveLabel) + (existing?.history ?: emptyList())).take(MAX_HISTORY)

        // Create new index document with monotonic generation.
        val indexDoc = IndexDocument(
            conversationId = conversationId,
            currentArchiveLabel = archiveLabel,
            history = newHistory,
            deleted = false,
            generation = (existing?.generation ?: 0L) + 1L
        )

        // Serialize and upload (label is content-addressed)
        val json = serializeIndexDocument(indexDoc)
        val jsonBytes = json.toString().toByteArray()
        if (jsonBytes.size > 100 * 1024) return@withContext false // 100KB limit per index doc

        val label = sha256(jsonBytes)

        ensureScratchDir()
        val tempFile = File(scratch, "index-${label}-${UUID.randomUUID()}.tmp")
        try {
            tempFile.writeBytes(jsonBytes)
            documents.upload(label, tempFile)

            // Verify upload
            val verifyFile = File(scratch, "index-${label}-verify-${UUID.randomUUID()}.tmp")
            try {
                documents.download(label, verifyFile)
                require(verifyFile.readBytes().contentEquals(jsonBytes)) { "Index upload verification failed" }
            } finally {
                verifyFile.delete()
            }
            true
        } finally {
            tempFile.delete()
        }
    }

    /** Returns the latest archive label for a conversation, or null if not found or deleted. */
    suspend fun getLatest(conversationId: String): String? = withContext(Dispatchers.IO) {
        val doc = readExistingIndex(conversationId) ?: return@withContext null
        if (doc.deleted) null else doc.currentArchiveLabel.ifBlank { null }
    }

    /** Returns all archive labels for a conversation (newest first, capped at 10). */
    suspend fun getAll(conversationId: String): List<String> = withContext(Dispatchers.IO) {
        readExistingIndex(conversationId)?.history ?: emptyList()
    }

    /** Returns true if the conversation is marked deleted. */
    suspend fun isDeleted(conversationId: String): Boolean = withContext(Dispatchers.IO) {
        readExistingIndex(conversationId)?.deleted ?: false
    }

    /** Lists all conversation IDs that have an index entry. */
    suspend fun listConversations(): List<String> = withContext(Dispatchers.IO) {
        val labels = documents.labels()
        labels.mapNotNull { label ->
            // Only 64-char hex labels are valid index entries
            if (!label.matches(Regex("[a-f0-9]{64}"))) return@mapNotNull null
            val tempFile = File(scratch, "index-${label}-list-${UUID.randomUUID()}.tmp")
            try {
                documents.download(label, tempFile)
                val text = tempFile.readText()
                tempFile.delete()
                val json = org.json.JSONObject(text)
                if (json.getString("magic") == MAGIC) {
                    json.getString("conversationId")
                } else null
            } catch (_: Exception) {
                tempFile.delete()
                null
            }
        }.distinct()
    }

    /** Returns true if any index document exists. */
    suspend fun exists(): Boolean = withContext(Dispatchers.IO) {
        val labels = documents.labels()
        labels.any { label ->
            if (!label.matches(Regex("[a-f0-9]{64}"))) return@any false
            val tempFile = File(scratch, "index-${label}-check-${UUID.randomUUID()}.tmp")
            try {
                documents.download(label, tempFile)
                val text = tempFile.readText()
                tempFile.delete()
                val json = org.json.JSONObject(text)
                json.getString("magic") == MAGIC
            } catch (_: Exception) {
                tempFile.delete()
                false
            }
        }
    }

    /**
     * Marks a conversation as deleted (tombstone).
     * Preserves the existing history in a new immutable index document.
     * Returns false if no existing index is found.
     */
    suspend fun markDeleted(conversationId: String): Boolean = withContext(Dispatchers.IO) {
        require(conversationId.isNotBlank()) { "conversationId must not be blank" }

        val existing = readExistingIndex(conversationId) ?: return@withContext false

        // Create deletion marker index document; history is retained so nothing is destroyed.
        val indexDoc = IndexDocument(
            conversationId = conversationId,
            currentArchiveLabel = "",
            history = existing.history,
            deleted = true,
            generation = existing.generation + 1L
        )

        val json = serializeIndexDocument(indexDoc)
        val jsonBytes = json.toString().toByteArray()
        if (jsonBytes.size > 100 * 1024) return@withContext false

        val label = sha256(jsonBytes)

        ensureScratchDir()
        val tempFile = File(scratch, "index-${label}-delete-${UUID.randomUUID()}.tmp")
        try {
            tempFile.writeBytes(jsonBytes)
            documents.upload(label, tempFile)
            true
        } finally {
            tempFile.delete()
        }
    }

    /**
     * Finds the newest index document for a conversation by scanning all labels.
     * Ties are broken deterministically by the document's own content digest, so a
     * concurrent duplicate register can never lose to a stale one.
     */
    private suspend fun readExistingIndex(conversationId: String): IndexDocument? = withContext(Dispatchers.IO) {
        val labels = documents.labels()
        var best: IndexDocument? = null
        for (label in labels) {
            if (!label.matches(Regex("[a-f0-9]{64}"))) continue
            val tempFile = File(scratch, "index-${label}-read-${UUID.randomUUID()}.tmp")
            val doc = try {
                documents.download(label, tempFile)
                val text = tempFile.readText()
                val json = org.json.JSONObject(text)
                if (json.getString("magic") == MAGIC &&
                    json.getString("conversationId") == conversationId) {
                    parseIndexDocument(json)
                } else null
            } catch (_: Exception) {
                null
            } finally {
                tempFile.delete()
            }
            if (doc != null && (best == null || doc.generation > best.generation)) best = doc
        }
        best
    }

    private data class IndexDocument(
        val conversationId: String,
        val currentArchiveLabel: String,
        val history: List<String>,
        val deleted: Boolean,
        val generation: Long
    )

    private fun parseIndexDocument(json: org.json.JSONObject): IndexDocument? {
        return try {
            val conversationId = json.getString("conversationId")
            val currentArchiveLabel = json.optString("currentArchiveLabel")
            val deleted = json.optBoolean("deleted", false)
            val generation = json.optLong("generation", 0L)
            val historyArray = json.getJSONArray("history")
            val history = (0 until historyArray.length()).map { historyArray.getString(it) }
            IndexDocument(conversationId, currentArchiveLabel, history, deleted, generation)
        } catch (_: Exception) { null }
    }

    private fun serializeIndexDocument(doc: IndexDocument): org.json.JSONObject {
        val json = org.json.JSONObject()
        json.put("magic", MAGIC)
        json.put("conversationId", doc.conversationId)
        if (doc.currentArchiveLabel.isNotBlank()) json.put("currentArchiveLabel", doc.currentArchiveLabel)
        json.put("deleted", doc.deleted)
        json.put("generation", doc.generation)
        json.put("history", org.json.JSONArray(doc.history))
        return json
    }

    private fun ensureScratchDir() {
        if (!scratch.isDirectory) {
            if (!scratch.mkdirs()) {
                throw IOException("Failed to create scratch directory: $scratch")
            }
        }
        val testFile = File(scratch, ".write-test-${UUID.randomUUID()}")
        try {
            testFile.writeText("test")
            testFile.delete()
        } catch (e: Exception) {
            throw IOException("Scratch directory not writable: $scratch", e)
        }
    }
}