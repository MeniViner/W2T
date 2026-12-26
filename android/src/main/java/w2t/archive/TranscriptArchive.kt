package w2t.archive

import com.drdisagree.teledrive.core.common.*
import java.io.File
import java.io.IOException
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import w2t.cloud.fullHash
import w2t.local.MAX_SOURCE_BYTES
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import w2t.cloud.CloudDocuments
import w2t.local.Snapshot
import w2t.local.participantsOf

/**
 * Portable conversation transcript archive. Contains only the transcript text and metadata,
 * no media files. Uses Telegram authentication only (standard archive mode, no additional password).
 *
 * Archive format: JSON with transcript text, metadata, and integrity hashes.
 * Each archive is stored as a CloudDocument with label = SHA-256 of the serialized archive content.
 * The index is maintained via CloudDocuments labels() enumeration.
 */
internal class TranscriptArchive(
    private val documents: CloudDocuments,
    private val scratch: File
) {
    private val MAGIC = "W2T-TRANSCRIPT-V1"
    private val MAX_SIZE = 32L * 1024 * 1024 // 32 MB max for transcript archive

    companion object {
        private const val V2 = 0x57325432 // W2T2
        private const val RECORD_LIMIT = 16 * 1024 * 1024
        private const val V2_LIMIT = MAX_SOURCE_BYTES + RECORD_LIMIT + 4096
        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        private suspend fun sha256File(file: File): String = withContext(Dispatchers.IO) {
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            hash.digest().joinToString("") { "%02x".format(it) }
        }
    }

    /**
     * Portable archive payload containing all metadata needed for recovery.
     * Excludes: device paths, cache state, account state, pending flags.
     * Includes: conversationId, title/aliases, participants, transcript order,
     * zone/parsing, message-attachment/occurrence relationships, digests, timestamp provenance.
     */
    internal data class ArchivePayload(
        val conversationId: String,
        val title: String,
        val aliases: List<String>,
        val participants: List<String>,
        val zone: String,
        val dayFirst: Boolean,
        val transcriptHash: String,
        val transcriptText: String,
        val transcriptFile: String,
        val recordHash: String,
        val recordJson: String,
        val revision: String,
        val digests: List<String>,
        val archivalDigests: List<String>,
        val archivalTimes: List<Long>,
        val archivalOrigins: List<String>,
        val archivalOccurrences: List<ArchivalOccurrence>,
        val mediaPaths: List<String>,
        val mediaCount: Int
    )

    /**
     * Archival occurrence for portable archive (serializable).
     */
    internal data class ArchivalOccurrence(
        val key: String,
        val attachment: Int,
        val sourceDigest: String,
        val archivalDigest: String,
        val epochMillis: Long,
        val origin: String,
        val precision: String,
        val zone: String,
        val embeddedMillis: Long?,
        val outcome: String,
        val verified: Boolean,
        val failure: String?,
        val policy: Int,
        val offsetPresent: Boolean
    )

    /**
     * Creates a portable transcript archive from a committed conversation snapshot.
     * Returns the archive label (SHA-256 of the serialized archive) if successful, null if transcript is missing.
     */
    internal data class Source(
        val snapshot: Snapshot, val transcriptText: String?, val recordText: String,
        val capturedHash: String? = null
    )

    suspend fun backup(snapshot: Snapshot): String? = withContext(Dispatchers.IO) {
        val transcriptFile = snapshot.transcript
        if (!transcriptFile.isFile) return@withContext null

        val recordFile = File(snapshot.dir, "record.json")
        if (!recordFile.isFile) return@withContext null

        backup(Source(snapshot, null, recordFile.readText(), fullHash(transcriptFile)))
    }

    suspend fun backup(source: Source, noteTranscript: suspend (String) -> Unit = {}): String? = withContext(Dispatchers.IO) {
        val (snapshot, text, recordText) = source
        val size = text?.toByteArray()?.size?.toLong() ?: snapshot.transcript.length()
        if (size > MAX_SOURCE_BYTES || recordText.length > RECORD_LIMIT) return@withContext null
        // A transcript with no parsed rows cannot be a large merged history.
        if (size > MAX_SIZE && snapshot.messages.isEmpty()) return@withContext null
        if (size > 2L * 1024 * 1024 || recordText.length > 256 * 1024 ||
            snapshot.archivalOccurrences.size > 256) return@withContext streamBackup(source, size, noteTranscript)
        val transcriptText = text ?: snapshot.transcript.readText()
        val transcriptHash = sha256(transcriptText.toByteArray())
        if (source.capturedHash != null && source.capturedHash != transcriptHash) return@withContext null
        val recordHash = sha256(recordText.toByteArray())

        // Build portable archive payload with full metadata
        val payload = ArchivePayload(
            conversationId = snapshot.conversationId,
            title = snapshot.title,
            aliases = snapshot.aliases,
            participants = participantsOf(snapshot.messages),
            zone = snapshot.zone,
            dayFirst = snapshot.dayFirst,
            transcriptHash = transcriptHash,
            transcriptText = transcriptText,
            transcriptFile = snapshot.transcript.name,
            recordHash = recordHash,
            recordJson = recordText,
            revision = snapshot.hash,
            digests = snapshot.digests,
            archivalDigests = snapshot.archival,
            archivalTimes = snapshot.archivalTimes,
            archivalOrigins = snapshot.archivalOrigins,
            archivalOccurrences = snapshot.archivalOccurrences.map { occurrence ->
                ArchivalOccurrence(
                    key = occurrence.key,
                    attachment = occurrence.attachment,
                    sourceDigest = occurrence.source,
                    archivalDigest = occurrence.archival,
                    epochMillis = occurrence.epochMillis,
                    origin = occurrence.origin,
                    precision = occurrence.precision,
                    zone = occurrence.zone,
                    embeddedMillis = occurrence.embedded,
                    outcome = occurrence.outcome,
                    verified = occurrence.verified,
                    failure = occurrence.failure,
                    policy = occurrence.policy,
                    offsetPresent = occurrence.offsetPresent
                )
            },
            mediaPaths = snapshot.paths,
            mediaCount = snapshot.media.size
        )

        // Serialize to JSON - fully deterministic (no timestamps in identity)
        val archiveJson = serializePayload(payload)
        val archiveBytes = archiveJson.toByteArray()
        if (archiveBytes.size > MAX_SIZE) return@withContext streamBackup(source, size, noteTranscript)

        // Label is SHA-256 of the serialized archive content (content-addressable)
        val label = sha256(archiveBytes)

        // Ensure scratch directory exists
        ensureScratchDir()

        noteTranscript(label)
        documents.writeAndVerify(label, archiveBytes, scratch)
        label
    }

    private fun serializePayload(payload: ArchivePayload): String {
        val json = org.json.JSONObject()
        json.put("magic", MAGIC)
        json.put("conversationId", payload.conversationId)
        json.put("title", payload.title)
        json.put("aliases", org.json.JSONArray(payload.aliases))
        json.put("participants", org.json.JSONArray(payload.participants))
        json.put("zone", payload.zone)
        json.put("dayFirst", payload.dayFirst)
        json.put("transcriptHash", payload.transcriptHash)
        json.put("transcript", payload.transcriptText)
        json.put("transcriptFile", payload.transcriptFile)
        json.put("recordHash", payload.recordHash)
        json.put("record", payload.recordJson)
        json.put("revision", payload.revision)
        json.put("digests", org.json.JSONArray(payload.digests))
        json.put("archivalDigests", org.json.JSONArray(payload.archivalDigests))
        json.put("archivalTimes", org.json.JSONArray(payload.archivalTimes))
        json.put("archivalOrigins", org.json.JSONArray(payload.archivalOrigins))
        json.put("mediaPaths", org.json.JSONArray(payload.mediaPaths))
        json.put("mediaCount", payload.mediaCount)

        val occurrencesArray = org.json.JSONArray()
        for (occ in payload.archivalOccurrences) {
            val o = org.json.JSONObject()
            o.put("key", occ.key)
            o.put("attachment", occ.attachment)
            o.put("sourceDigest", occ.sourceDigest)
            o.put("archivalDigest", occ.archivalDigest)
            o.put("epochMillis", occ.epochMillis)
            o.put("origin", occ.origin)
            o.put("precision", occ.precision)
            o.put("zone", occ.zone)
            occ.embeddedMillis?.let { o.put("embeddedMillis", it) }
            o.put("outcome", occ.outcome)
            o.put("verified", occ.verified)
            occ.failure?.let { o.put("failure", it) }
            o.put("policy", occ.policy)
            o.put("offsetPresent", occ.offsetPresent)
            occurrencesArray.put(o)
        }
        json.put("archivalOccurrences", occurrencesArray)

        return json.toString()
    }

    // V2 has one bounded UTF-8 record followed by the exact transcript bytes. Its content
    // address covers both. The encrypted cloud document and immutable index are unchanged.
    private suspend fun streamBackup(source: Source, size: Long, noteTranscript: suspend (String) -> Unit): String? {
        ensureScratchDir()
        val snapshot = source.snapshot
        val meta = source.recordText.toByteArray()
        if (meta.size !in 1..RECORD_LIMIT || size < 1) return null
        val staged = File.createTempFile("archive-", ".v2", scratch)
        try {
            val text = source.transcriptText
            val expected = source.capturedHash ?: text?.let { sha256(it.toByteArray()) }
                ?: fullHash(snapshot.transcript)
            DataOutputStream(staged.outputStream().buffered()).use { output ->
                output.writeInt(V2)
                output.writeUTF(snapshot.conversationId)
                output.writeUTF(snapshot.hash)
                output.writeUTF(snapshot.transcript.name)
                output.writeUTF(expected)
                output.writeInt(meta.size)
                output.write(meta)
                output.writeLong(size)
                val digest = MessageDigest.getInstance("SHA-256")
                val input = text?.byteInputStream() ?: snapshot.transcript.inputStream()
                java.security.DigestInputStream(input, digest).use {
                    if (it.copyTo(output, 128 * 1024) != size) return null
                }
                if (digest.digest().joinToString("") { "%02x".format(it) } != expected) return null
            }
            if (staged.length() > V2_LIMIT) return null
            val label = fullHash(staged)
            noteTranscript(label)
            documents.verifyStaged(label, staged, scratch, index = false, streamed = true)
            return label
        } finally {
            staged.delete()
        }
    }

    class RestoredRecord(
        private val text: String?, val name: String, val record: org.json.JSONObject, val recordText: String,
        private val file: File? = null, val transcriptDigest: String = sha256(requireNotNull(text).toByteArray())
    ) : java.io.Closeable {
        val transcript: String get() = text ?: requireNotNull(file).readText()
        fun copyTranscriptTo(output: OutputStream) {
            if (file != null) file.inputStream().use { it.copyTo(output, 128 * 1024) }
            else output.write(requireNotNull(text).toByteArray())
        }
        override fun close() { file?.delete() }
    }

    private fun readStream(input: DataInputStream, expectedId: String?): RestoredRecord? {
        val id = input.readUTF()
        if (!archiveConversationId.matches(id) || expectedId != null && expectedId != id) return null
        val revision = input.readUTF()
        val fileName = input.readUTF()
        val hash = input.readUTF()
        if (!archiveDigest.matches(hash)) return null
        val length = input.readInt()
        if (length !in 1..RECORD_LIMIT) return null
        val meta = ByteArray(length).also(input::readFully).toString(Charsets.UTF_8)
        val record = org.json.JSONObject(meta)
        if (record.optString("conversationId", id) != id || record.optString("hash") != revision) return null
        val path = if (expectedId == null) sanitizeFileName(fileName) else record.optString("transcript")
        if (!safeArchivePath(path) || path == "record.json" || path.substringAfterLast('/') != fileName) return null
        val size = input.readLong()
        if (size !in 1..MAX_SOURCE_BYTES) return null
        val file = File.createTempFile("recovery-", ".txt", scratch)
        var retained = false
        try {
            val count = file.outputStream().use { input.copyTo(it, 128 * 1024) }
            if (count != size || fullHash(file) != hash) return null
            return RestoredRecord(null, path, record, meta, file, hash).also { retained = true }
        } finally {
            if (!retained) file.delete()
        }
    }

    suspend fun readForInstall(
        conversationId: String, document: w2t.cloud.CloudDocument
    ): RestoredRecord? = if (document.bytes != null && document.bytes !in 1..V2_LIMIT) null
        else read(document.label, document.download, conversationId)

    private suspend fun read(
        label: String,
        download: suspend (File) -> Unit,
        expectedId: String? = null
    ): RestoredRecord? = withContext(Dispatchers.IO) {
        if (!archiveDigest.matches(label)) return@withContext null
        ensureScratchDir()
        val temp = File(scratch, "transcript-${UUID.randomUUID()}.tmp")
        try {
            download(temp)
            if (temp.length() !in 4..V2_LIMIT || fullHash(temp) != label) return@withContext null
            DataInputStream(temp.inputStream().buffered()).use {
                if (it.readInt() == V2) return@withContext readStream(it, expectedId)
            }
            if (temp.length() > MAX_SIZE) return@withContext null
            val bytes = temp.readBytes()
            val json = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
            if (json.optString("magic") != MAGIC) return@withContext null
            val id = json.getString("conversationId")
            val text = json.getString("transcript")
            val meta = json.getString("record")
            if (!archiveConversationId.matches(id) ||
                (expectedId != null && id != expectedId) ||
                sha256(text.toByteArray()) != json.getString("transcriptHash") ||
                sha256(meta.toByteArray()) != json.getString("recordHash")) return@withContext null
            val record = org.json.JSONObject(meta)
            if (record.optString("conversationId", id) != id) return@withContext null
            val name = json.optString("transcriptFile", "chat.txt")
            if (expectedId == null) return@withContext RestoredRecord(text, sanitizeFileName(name), record, meta)
            val path = record.optString("transcript")
            if (!safeArchivePath(path) || path == "record.json" ||
                (name != path && name != path.substringAfterLast('/')) ||
                record.optString("hash") != json.getString("revision")) return@withContext null
            RestoredRecord(text, path, record, meta)
        } catch (_: org.json.JSONException) {
            null
        } finally {
            temp.delete()
        }
    }

    suspend fun restore(label: String, targetDir: File): Boolean = withContext(Dispatchers.IO) {
        val restored = try {
            read(label, { documents.download(label, it) })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withContext false
        val stagingDir = File(targetDir, ".restore-${UUID.randomUUID()}")
        try {
            if (!stagingDir.mkdirs()) return@withContext false
            File(stagingDir, restored.name).outputStream().use(restored::copyTranscriptTo)
            val recordText = if (restored.record.has("transcript") &&
                restored.record.optString("transcript") != restored.name) {
                restored.record.put("transcript", restored.name).toString()
            } else restored.recordText
            File(stagingDir, "record.json").writeText(recordText)
            moveStagingToTarget(stagingDir, targetDir)
            true
        } finally {
            restored.close()
            stagingDir.deleteRecursively()
        }
    }

    /**
     * Lists all available transcript archive labels.
     */
    suspend fun listArchives(): List<String> = withContext(Dispatchers.IO) {
        documents.labels().filter { label ->
            // Filter for transcript archive labels (64-char hex)
            label.matches(Regex("[a-f0-9]{64}"))
        }
    }

    /**
     * Checks if a transcript archive exists for the given label.
     */
    suspend fun exists(label: String): Boolean = withContext(Dispatchers.IO) {
        ensureScratchDir()
        val tempFile = File(scratch, "transcript-${label}-check-${UUID.randomUUID()}.tmp")
        try {
            documents.download(label, tempFile)
            tempFile.delete()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureScratchDir() {
        if (!scratch.isDirectory) {
            if (!scratch.mkdirs()) {
                throw IOException("Failed to create scratch directory: $scratch")
            }
        }
        // Verify writable
        val testFile = File(scratch, ".write-test-${UUID.randomUUID()}")
        try {
            testFile.writeText("test")
            testFile.delete()
        } catch (e: Exception) {
            throw IOException("Scratch directory not writable: $scratch", e)
        }
    }

    private fun jsonEscape(text: String): String {
        return text.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }

    private fun sanitizeFileName(name: String): String {
        // Prevent path traversal and ensure safe filename
        val clean = name.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().trim('.', ' ')
            .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "chat.txt"
        return clean
    }

    private fun moveStagingToTarget(stagingDir: File, targetDir: File) {
        targetDir.mkdirs()
        stagingDir.listFiles().orEmpty().forEach { file ->
            val target = File(targetDir, file.name)
            // Prevent path traversal
            require(target.canonicalPath.startsWith(targetDir.canonicalPath + File.separator)) {
                "Path traversal attempt: ${file.name}"
            }
            // Use atomic move where possible
            try {
                Files.move(file.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                file.renameTo(target)
            }
        }
        stagingDir.deleteRecursively()
    }
}