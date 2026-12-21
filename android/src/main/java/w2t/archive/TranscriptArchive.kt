package w2t.archive

import com.drdisagree.teledrive.core.common.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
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
    suspend fun backup(snapshot: Snapshot): String? = withContext(Dispatchers.IO) {
        val transcriptFile = snapshot.transcript
        if (!transcriptFile.isFile) return@withContext null

        val recordFile = File(snapshot.dir, "record.json")
        if (!recordFile.isFile) return@withContext null

        // Read transcript text
        val transcriptText = transcriptFile.readText()
        val transcriptHash = sha256(transcriptText.toByteArray())

        // Read record.json
        val recordText = recordFile.readText()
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
            transcriptFile = transcriptFile.name,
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
        if (archiveBytes.size > MAX_SIZE) return@withContext null

        // Label is SHA-256 of the serialized archive content (content-addressable)
        val label = sha256(archiveBytes)

        // Ensure scratch directory exists
        ensureScratchDir()

        // Write to unique temporary file and upload
        val tempFile = File(scratch, "transcript-${label}-${UUID.randomUUID()}.tmp")
        try {
            tempFile.writeBytes(archiveBytes)
            documents.upload(label, tempFile)
            // Verify upload
            val verifyFile = File(scratch, "transcript-${label}-verify-${UUID.randomUUID()}.tmp")
            try {
                documents.download(label, verifyFile)
                require(verifyFile.readBytes().contentEquals(archiveBytes)) { "Upload verification failed" }
            } finally {
                verifyFile.delete()
            }
            label
        } finally {
            tempFile.delete()
        }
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

    private fun parsePayload(json: org.json.JSONObject): ArchivePayload? {
        return try {
            ArchivePayload(
                conversationId = json.getString("conversationId"),
                title = json.getString("title"),
                aliases = json.getJSONArray("aliases").toList(),
                participants = json.getJSONArray("participants").toList(),
                zone = json.getString("zone"),
                dayFirst = json.getBoolean("dayFirst"),
                transcriptHash = json.getString("transcriptHash"),
                transcriptText = json.getString("transcript"),
                transcriptFile = json.getString("transcriptFile"),
                recordHash = json.getString("recordHash"),
                recordJson = json.getString("record"),
                revision = json.getString("revision"),
                digests = json.getJSONArray("digests").toList(),
                archivalDigests = json.getJSONArray("archivalDigests").toList(),
                archivalTimes = json.getJSONArray("archivalTimes").toLongList(),
                archivalOrigins = json.getJSONArray("archivalOrigins").toList(),
                archivalOccurrences = (0 until json.getJSONArray("archivalOccurrences").length()).mapNotNull { i ->
                    try {
                        val o = json.getJSONArray("archivalOccurrences").getJSONObject(i)
                        ArchivalOccurrence(
                            key = o.getString("key"),
                            attachment = o.getInt("attachment"),
                            sourceDigest = o.getString("sourceDigest"),
                            archivalDigest = o.getString("archivalDigest"),
                            epochMillis = o.getLong("epochMillis"),
                            origin = o.getString("origin"),
                            precision = o.getString("precision"),
                            zone = o.getString("zone"),
                            embeddedMillis = o.optLong("embeddedMillis").takeIf { it > 0 },
                            outcome = o.getString("outcome"),
                            verified = o.getBoolean("verified"),
                            failure = o.optString("failure").takeIf { it.isNotBlank() },
                            policy = o.getInt("policy"),
                            offsetPresent = o.getBoolean("offsetPresent")
                        )
                    } catch (_: Exception) { null }
                },
                mediaPaths = json.getJSONArray("mediaPaths").toList(),
                mediaCount = json.getInt("mediaCount")
            )
        } catch (_: Exception) { null }
    }

    private fun org.json.JSONArray.toList(): List<String> = (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

    private fun org.json.JSONArray.toLongList(): List<Long> = (0 until length()).map { optLong(it) }

    /**
     * Restores a transcript archive to the target directory.
     * Returns true if restored, false if not found or validation fails.
     *
     * Restore process:
     * 1. Download archive from cloud
     * 2. Validate schema, magic, hashes, identity, safe paths
     * 3. Restore into isolated staging directory
     * 4. Validate restored content
     * 5. Atomically publish to target (only if valid)
     * 6. Failed restore leaves existing content intact
     */
    suspend fun restore(label: String, targetDir: File): Boolean = withContext(Dispatchers.IO) {
        ensureScratchDir()

        val tempFile = File(scratch, "transcript-${label}-restore-${UUID.randomUUID()}.tmp")
        try {
            documents.download(label, tempFile)
        } catch (_: Exception) {
            return@withContext false
        }

        val archiveText: String
        try {
            archiveText = tempFile.readText()
        } finally {
            tempFile.delete()
        }

        // Parse and validate schema
        val json: org.json.JSONObject
        try {
            json = org.json.JSONObject(archiveText)
        } catch (_: Exception) {
            return@withContext false
        }
        if (json.getString("magic") != MAGIC) return@withContext false

        // Validate transcript hash
        val expectedTranscriptHash = json.getString("transcriptHash")
        val transcriptText = json.getString("transcript")
        val actualTranscriptHash = sha256(transcriptText.toByteArray())
        if (actualTranscriptHash != expectedTranscriptHash) return@withContext false

        // Validate record hash
        val expectedRecordHash = json.getString("recordHash")
        val recordText = json.getString("record")
        val actualRecordHash = sha256(recordText.toByteArray())
        if (actualRecordHash != expectedRecordHash) return@withContext false

        // Verify label matches content (content-addressable integrity)
        val actualLabel = sha256(archiveText.toByteArray())
        if (actualLabel != label) return@withContext false

        // Parse full payload (backward compatible: old archives lack extended fields)
        val payload = parsePayload(json)
        val archiveConversationId = payload?.conversationId ?: json.optString("conversationId")
        if (archiveConversationId.isBlank()) return@withContext false

        // Validate conversation identity matches (label was derived from content, so any
        // conversation can theoretically share content; restore should validate the record)
        val recordJson = try {
            org.json.JSONObject(recordText)
        } catch (_: Exception) {
            return@withContext false
        }
        val recordConversationId = recordJson.optString("conversationId")
        if (recordConversationId.isNotBlank() && recordConversationId != archiveConversationId) {
            return@withContext false
        }

        // Write files to isolated staging area first (never touch target before validation)
        val stagingDir = File(targetDir, ".restore-${UUID.randomUUID()}")
        try {
            if (!stagingDir.mkdirs()) return@withContext false

            val transcriptFileName = payload?.transcriptFile
                ?: json.optString("transcriptFile", "chat.txt")
            // Prevent path traversal - sanitize filename
            val safeTranscriptFileName = sanitizeFileName(transcriptFileName)

            // Write transcript and record to staging
            File(stagingDir, safeTranscriptFileName).writeText(transcriptText)
            File(stagingDir, "record.json").writeText(recordText)

            // Validate restored record.json is well-formed and references the transcript
            val restoredRecord = org.json.JSONObject(recordText)
            val restoredTranscriptPath = restoredRecord.optString("transcript", "").trim()
            if (restoredTranscriptPath.isNotBlank()) {
                // Rewrite record.json to reference the actual restored transcript filename
                val updatedRecord = restoredRecord.put("transcript", safeTranscriptFileName)
                File(stagingDir, "record.json").writeText(updatedRecord.toString())
            }

            // Validate restored content before publishing
            if (!validateRestored(stagingDir, safeTranscriptFileName, transcriptHash = expectedTranscriptHash)) {
                stagingDir.deleteRecursively()
                return@withContext false
            }

            // Atomic publish to target (only after validation passes)
            moveStagingToTarget(stagingDir, targetDir)
            true
        } catch (_: Exception) {
            stagingDir.deleteRecursively()
            false
        }
    }

    /**
     * Validates that restored content in [stagingDir] is well-formed and matches expected hashes.
     * Returns false if anything is wrong, ensuring failed restore leaves existing target intact.
     */
    private fun validateRestored(
        stagingDir: File,
        transcriptFileName: String,
        transcriptHash: String
    ): Boolean {
        return try {
            val transcriptFile = File(stagingDir, transcriptFileName)
            if (!transcriptFile.isFile) return false

            val recordFile = File(stagingDir, "record.json")
            if (!recordFile.isFile) return false

            // Verify transcript content hash
            val actualTranscriptHash = sha256(transcriptFile.readBytes())
            if (actualTranscriptHash != transcriptHash) return false

            // Verify record.json is valid JSON and references the transcript safely
            val record = org.json.JSONObject(recordFile.readText())
            val transcriptPath = record.optString("transcript", "").trim()
            if (transcriptPath.isNotBlank()) {
                val resolved = File(stagingDir, transcriptPath).canonicalFile
                if (!resolved.path.startsWith(stagingDir.canonicalPath + File.separator)) {
                    return false // Path traversal attempt
                }
                if (!resolved.isFile) return false
            }

            true
        } catch (_: Exception) {
            false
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