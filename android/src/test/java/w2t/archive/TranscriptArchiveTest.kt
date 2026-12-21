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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import w2t.cloud.CloudDocuments
import w2t.local.Snapshot

/**
 * Production integration tests for [TranscriptArchive] using a fake [CloudDocuments].
 * Tests cover: backup, restore, list, exists, deduplication, and integrity verification.
 */
class TranscriptArchiveTest {
    private val temp = Files.createTempDirectory("w2t-transcript-test").toFile()
    private val libraryDir = File(temp, "library/chat-1").apply { mkdirs() }
    private val scratchDir = File(temp, "scratch")
    private val cloudDir = File(temp, "cloud").apply { mkdirs() }

    @After fun clean() {
        temp.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun snapshot(
        transcriptText: String = "Sample chat transcript",
        recordJson: String = """{"title":"Test","conversationId":"chat-1","hash":"rev-1"}""",
        transcriptFileName: String = "chat.txt"
    ): Snapshot {
        val uniqueDir = File(temp, "library-${UUID.randomUUID()}").apply { mkdirs() }
        val transcriptFile = File(uniqueDir, transcriptFileName).apply { writeText(transcriptText) }
        val recordFile = File(uniqueDir, "record.json").apply { writeText(recordJson) }
        return Snapshot(
            dir = uniqueDir, title = "Test", zone = "UTC", dayFirst = false,
            transcript = transcriptFile,
            media = emptyList(), hash = "rev-1", created = 1L, messages = emptyList(),
            paths = emptyList(), skipped = emptyList(), digests = emptyList(),
            conversationId = "chat-1", aliases = listOf("Test")
        )
    }

    /** Contract-faithful CloudDocuments that rejects different bytes under an existing label. */
    private class ContractFakeDocuments : CloudDocuments {
        private val store = mutableMapOf<String, ByteArray>()

        override suspend fun labels(): List<String> = store.keys.toList()

        override suspend fun upload(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}"))) { "Label must be 64-char hex: $label" }
            val data = file.readBytes()
            val existing = store[label]
            if (existing != null) {
                require(existing.contentEquals(data)) {
                    "Immutable object identity violated: different bytes for existing label $label"
                }
                return // Idempotent re-upload of identical bytes
            }
            store[label] = data
        }

        override suspend fun download(label: String, destination: File) {
            val data = store[label] ?: throw IOException("Not found: $label")
            destination.writeBytes(data)
        }

        /** Test-only: inject corrupt/malicious data bypassing immutability check. */
        fun forcePut(label: String, data: ByteArray) {
            store[label] = data
        }
    }

    private val fakeDocuments = ContractFakeDocuments()
    private val archive = TranscriptArchive(fakeDocuments, scratchDir)

    @Test fun testBackupCreatesValidArchive() = runBlocking {
        val snap = snapshot(
            transcriptText = "Hello world\nThis is a test",
            recordJson = """{"title":"Test Chat","conversationId":"chat-1","hash":"rev-1"}"""
        )
        val label = archive.backup(snap)
        assertNotNull(label)
        assertTrue(label!!.matches(Regex("[a-f0-9]{64}")))
        assertTrue(label in fakeDocuments.labels())
    }

    @Test fun testBackupReturnsNullWhenTranscriptMissing() = runBlocking {
        val snap = snapshot()
        // Delete the transcript file
        snap.transcript.delete()
        val label = archive.backup(snap)
        assertEquals(null, label)
    }

    @Test fun testBackupReturnsNullWhenRecordMissing() = runBlocking {
        val snap = snapshot()
        // Delete the record.json
        File(snap.dir, "record.json").delete()
        val label = archive.backup(snap)
        assertEquals(null, label)
    }

    @Test fun testBackupDeduplicatesIdenticalContent() = runBlocking {
        val snap1 = snapshot(
            transcriptText = "Same content",
            recordJson = """{"title":"Test","conversationId":"chat-1"}"""
        )
        val snap2 = snapshot(
            transcriptText = "Same content",
            recordJson = """{"title":"Test","conversationId":"chat-1"}"""
        )
        val label1 = archive.backup(snap1)
        val label2 = archive.backup(snap2)
        assertNotNull(label1)
        assertNotNull(label2)
        assertEquals(label1, label2)
        // Only one upload should have occurred (idempotent)
        assertEquals(1, fakeDocuments.labels().size)
    }

    @Test fun testBackupDifferentContentProducesDifferentLabels() = runBlocking {
        val snap1 = snapshot(transcriptText = "Content A")
        val snap2 = snapshot(transcriptText = "Content B")
        val label1 = archive.backup(snap1)
        val label2 = archive.backup(snap2)
        assertNotNull(label1)
        assertNotNull(label2)
        assertNotEquals(label1!!, label2!!)
        assertEquals(2, fakeDocuments.labels().size)
    }

    @Test fun testBackupWithDynamicTranscriptFilename() = runBlocking {
        // Test with t-<UUID>.txt style transcript filename (merged transcripts)
        val mergedTranscriptName = "t-${UUID.randomUUID()}.txt"
        val snap = snapshot(
            transcriptText = "Merged transcript content",
            recordJson = """{"title":"Merged Chat","conversationId":"chat-1","hash":"rev-1","transcript":"$mergedTranscriptName"}""",
            transcriptFileName = mergedTranscriptName
        )
        val label = archive.backup(snap)
        assertNotNull(label)

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label!!, targetDir)
        assertTrue(restored)
        // Should restore with the correct transcript filename from the archive
        assertTrue(File(targetDir, mergedTranscriptName).isFile)
        assertEquals("Merged transcript content", File(targetDir, mergedTranscriptName).readText())
        assertTrue(File(targetDir, "record.json").isFile)
    }

    @Test fun testRestoreRecreatesFiles() = runBlocking {
        val originalTranscript = "Line 1\nLine 2\nLine 3"
        val originalRecord = """{"title":"Restored Chat","conversationId":"chat-1","hash":"rev-1"}"""
        val snap = snapshot(transcriptText = originalTranscript, recordJson = originalRecord)
        val label = archive.backup(snap)!!

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertTrue(restored)
        assertTrue(File(targetDir, "chat.txt").isFile)
        assertTrue(File(targetDir, "record.json").isFile)
        assertEquals(originalTranscript, File(targetDir, "chat.txt").readText())
        assertEquals(originalRecord, File(targetDir, "record.json").readText())
    }

    @Test fun testRestoreFailsForInvalidLabel() = runBlocking {
        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore("invalid-label", targetDir)
        assertFalse(restored)
    }

    @Test fun testRestoreFailsForTamperedArchive() = runBlocking {
        val snap = snapshot(transcriptText = "Original")
        val label = archive.backup(snap)!!

        // Tamper with the stored archive (test-only forcePut simulates malicious/corrupt remote)
        val tampered = """{"magic":"W2T-TRANSCRIPT-V1","conversationId":"chat-1","transcriptHash":"aaa","recordHash":"bbb","transcript":"tampered","record":"{}","revision":"rev-1","transcriptFile":"chat.txt"}"""
        fakeDocuments.forcePut(label, tampered.toByteArray())

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertFalse(restored) // Should fail due to hash mismatch
    }

    @Test fun testListArchivesReturnsAllLabels() = runBlocking {
        assertTrue(archive.listArchives().isEmpty())

        val snap1 = snapshot(transcriptText = "Content 1")
        val snap2 = snapshot(transcriptText = "Content 2")
        val label1 = archive.backup(snap1)!!
        val label2 = archive.backup(snap2)!!

        val labels = archive.listArchives()
        assertEquals(2, labels.size)
        assertTrue(label1 in labels)
        assertTrue(label2 in labels)
    }

    @Test fun testExistsReturnsTrueForStoredArchive() = runBlocking {
        val snap = snapshot()
        val label = archive.backup(snap)!!
        assertTrue(archive.exists(label))
        assertFalse(archive.exists("nonexistent" + "0".repeat(58)))
    }

    @Test fun testArchiveIntegrityVerificationOnUpload() = runBlocking {
        val snap = snapshot()
        val label = archive.backup(snap)!!

        // Verify the stored content matches what was uploaded
        val verifyFile = File(scratchDir, "verify")
        fakeDocuments.download(label, verifyFile)
        val storedText = verifyFile.readText()
        verifyFile.delete()

        val json = org.json.JSONObject(storedText)
        assertEquals("W2T-TRANSCRIPT-V1", json.getString("magic"))
        assertEquals("chat-1", json.getString("conversationId"))
        assertTrue(json.has("transcriptHash"))
        assertTrue(json.has("recordHash"))
        assertTrue(json.has("transcript"))
        assertTrue(json.has("record"))
        assertTrue(json.has("revision"))
        assertTrue(json.has("transcriptFile"))
        // Verify no timestamp field that would break deterministic identity
        assertFalse(json.has("created"))
    }

    @Test fun testRepeatedBackupWithTimeDifferenceProducesIdenticalBytes() = runBlocking {
        val snap = snapshot(
            transcriptText = "Content with time difference",
            recordJson = """{"title":"Test","conversationId":"chat-1","hash":"rev-1"}"""
        )
        val label1 = archive.backup(snap)!!

        // Simulate time passing
        Thread.sleep(10)

        val label2 = archive.backup(snap)!!
        assertEquals(label1, label2)

        // Verify the stored bytes are identical (deterministic serialization)
        val file1 = File(scratchDir, "verify1")
        val file2 = File(scratchDir, "verify2")
        fakeDocuments.download(label1, file1)
        fakeDocuments.download(label2, file2)
        assertTrue(file1.readBytes().contentEquals(file2.readBytes()))
    }

    @Test fun testMissingScratchDirectoryOnFirstUse() = runBlocking {
        // Use a fresh archive with a non-existent scratch directory
        val newScratch = File(temp, "new-scratch")
        assertFalse(newScratch.exists())
        val newArchive = TranscriptArchive(fakeDocuments, newScratch)

        val snap = snapshot()
        val label = newArchive.backup(snap)
        assertNotNull(label)
        assertTrue(newScratch.isDirectory)
    }

    @Test fun testRestorePreservesConversationIdentity() = runBlocking {
        val originalRecord = """{"title":"Test","conversationId":"chat-1","hash":"rev-1","transcript":"chat.txt"}"""
        val snap = snapshot(recordJson = originalRecord)
        val label = archive.backup(snap)!!

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertTrue(restored)

        val restoredRecord = File(targetDir, "record.json").readText()
        val json = org.json.JSONObject(restoredRecord)
        assertEquals("chat-1", json.getString("conversationId"))
        // Transcript field should be updated to the actual restored filename
        assertEquals("chat.txt", json.getString("transcript"))
    }

    @Test fun testRestoreFailsOnPathTraversal() = runBlocking {
        val maliciousRecord = """{"title":"Test","conversationId":"chat-1","hash":"rev-1","transcript":"../escape.txt"}"""
        val snap = snapshot(recordJson = maliciousRecord)
        val label = archive.backup(snap)!!

        val targetDir = File(temp, "restored").apply { mkdirs() }
        // Should not crash, should safely reject or sanitize
        val restored = archive.restore(label, targetDir)
        assertTrue(restored)
        // Should create chat.txt, not allow path traversal
        assertTrue(File(targetDir, "chat.txt").isFile)
        assertFalse(File(targetDir, "../escape.txt").exists())
    }

    @Test fun testRestoreFailsForMismatchedObjectIdentity() = runBlocking {
        val snap = snapshot(transcriptText = "Original content")
        val label = archive.backup(snap)!!

        // Replace with completely different content but same label (test-only forcePut)
        val differentContent = """{"magic":"W2T-TRANSCRIPT-V1","conversationId":"chat-1","transcriptHash":"different","recordHash":"different","transcript":"different content","record":"{}","revision":"rev-1","transcriptFile":"chat.txt"}"""
        fakeDocuments.forcePut(label, differentContent.toByteArray())

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertFalse(restored)
    }

    @Test fun testArchiveExceedsSizeLimit() = runBlocking {
        // Create a very large transcript (over 32MB)
        val largeTranscript = "x".repeat(33 * 1024 * 1024)
        val snap = snapshot(transcriptText = largeTranscript)
        val label = archive.backup(snap)
        assertEquals(null, label) // Should fail size check
    }

    /**
     * Synthetic round-trip test: fresh client discovers conversations via index,
     * gets latest archive label, and restores transcript.
     * This validates the complete PART 1-4 flow: backup -> index -> discover -> restore.
     */
    @Test fun testSyntheticRoundTripFreshClient() = runBlocking {
        // --- SETUP: Create original conversation data ---
        val originalTranscript = "User 1: Hello\nUser 2: Hi there\nUser 1: How are you?"
        val originalRecord = """{
            "title": "Test Chat",
            "conversationId": "chat-1",
            "hash": "rev-abc123",
            "transcript": "chat.txt",
            "zone": "UTC",
            "dayFirst": false,
            "participants": ["User 1", "User 2"],
            "media": [],
            "digests": [],
            "archival": [],
            "archivalTimes": [],
            "archivalOrigins": [],
            "archivalOccurrences": []
        }""".trimIndent()

        val snap = snapshot(
            transcriptText = originalTranscript,
            recordJson = originalRecord,
            transcriptFileName = "chat.txt"
        )

        // --- STEP 1: Backup transcript archive ---
        val archiveLabel = archive.backup(snap)
        assertNotNull(archiveLabel)
        assertTrue(archiveLabel!!.matches(Regex("[a-f0-9]{64}")))

        // --- STEP 2: Register with conversation index ---
        val index = ConversationIndex(fakeDocuments, scratchDir)
        val registered = index.register("chat-1", archiveLabel!!)
        assertTrue(registered)

        // --- STEP 3: Simulate fresh client (new instances, same fake documents) ---
        val freshScratch = File(temp, "fresh-scratch").apply { mkdirs() }
        val freshArchive = TranscriptArchive(fakeDocuments, freshScratch)
        val freshIndex = ConversationIndex(fakeDocuments, freshScratch)

        // Fresh client discovers conversations
        val conversations = freshIndex.listConversations()
        assertEquals(1, conversations.size)
        assertTrue("chat-1" in conversations)

        // Fresh client gets latest archive label for conversation
        val latestLabel = freshIndex.getLatest("chat-1")
        assertNotNull(latestLabel)
        assertEquals(archiveLabel, latestLabel)

        // Fresh client restores transcript
        val targetDir = File(temp, "restored-fresh").apply { mkdirs() }
        val restored = freshArchive.restore(latestLabel!!, targetDir)
        assertTrue(restored)

        // --- STEP 4: Validate restored content ---
        val restoredTranscriptFile = File(targetDir, "chat.txt")
        assertTrue(restoredTranscriptFile.isFile)
        assertEquals(originalTranscript, restoredTranscriptFile.readText())

        val restoredRecordFile = File(targetDir, "record.json")
        assertTrue(restoredRecordFile.isFile)
        val restoredRecord = org.json.JSONObject(restoredRecordFile.readText())
        assertEquals("chat-1", restoredRecord.getString("conversationId"))
        assertEquals("chat.txt", restoredRecord.getString("transcript")) // rewritten to actual filename

        // Validate hash integrity
        val restoredTranscriptHash = sha256(restoredTranscriptFile.readBytes())
        val expectedTranscriptHash = sha256(originalTranscript.toByteArray())
        assertEquals(expectedTranscriptHash, restoredTranscriptHash)
    }

    /**
     * Regression: Concurrent register with same conversation - later generation wins.
     * Verifies that register() with same conversationId produces new index document
     * and getLatest() returns the newest.
     */
    @Test fun testConcurrentRegisterNewestWins() = runBlocking {
        val index = ConversationIndex(fakeDocuments, scratchDir)
        val conversationId = "chat-1"
        val label1 = "a".repeat(64)
        val label2 = "b".repeat(64)
        val label3 = "c".repeat(64)

        index.register(conversationId, label1)
        index.register(conversationId, label2)
        index.register(conversationId, label3)

        // Latest should be label3
        assertEquals(label3, index.getLatest(conversationId))
        // History should have all 3 (newest first, capped at 10)
        val all = index.getAll(conversationId)
        assertEquals(3, all.size)
        assertEquals(label3, all[0])
        assertEquals(label2, all[1])
        assertEquals(label1, all[2])
    }

    /**
     * Regression: Transcript archive restore fails if record.json conversationId mismatches.
     * Prevents cross-conversation restore attacks.
     */
    @Test fun testRestoreFailsOnConversationIdMismatch() = runBlocking {
        val snap1 = snapshot(
            transcriptText = "Conversation A",
            recordJson = """{"title":"A","conversationId":"chat-A","hash":"rev-1"}"""
        )
        val label = archive.backup(snap1)!!

        // Tamper: change conversationId in record but keep transcript hash valid
        val tamperedRecord = """{"title":"A","conversationId":"chat-B","hash":"rev-1"}"""
        val tamperedRecordEscaped = tamperedRecord.replace("\"", "\\\"").replace("\n", "\\n")
        val tamperedArchive = """{
            "magic":"W2T-TRANSCRIPT-V1",
            "conversationId":"chat-A",
            "transcriptHash":"${sha256("Conversation A".toByteArray())}",
            "recordHash":"${sha256(tamperedRecord.toByteArray())}",
            "transcript":"Conversation A",
            "record":"$tamperedRecordEscaped",
            "revision":"rev-1",
            "transcriptFile":"chat.txt"
        }""".trimIndent()
        fakeDocuments.forcePut(label, tamperedArchive.toByteArray())

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertFalse(restored) // Should fail due to conversationId mismatch
    }

    /**
     * Regression: Transcript archive restore does not allow path traversal in transcript filename.
     * Validates that sanitizeFileName prevents directory escape.
     */
    @Test fun testRestoreSanitizesTranscriptFilename() = runBlocking {
        val maliciousTranscriptName = "../../escape.txt"
        val snap = snapshot(
            transcriptText = "Malicious content",
            recordJson = """{"title":"Test","conversationId":"chat-1","hash":"rev-1"}""",
            transcriptFileName = maliciousTranscriptName
        )
        val label = archive.backup(snap)!!

        val targetDir = File(temp, "restored").apply { mkdirs() }
        val restored = archive.restore(label, targetDir)
        assertTrue(restored)

        // Should create safe filename (sanitized)
        assertTrue(File(targetDir, "escape.txt").isFile)
        assertEquals("Malicious content", File(targetDir, "escape.txt").readText())
        // Should not create file outside target
        assertFalse(File(temp, "escape.txt").exists())
    }

    /**
     * Regression: Repeated backup of same conversation with media paths produces identical archive.
     * Ensures mediaPaths and archivalOccurrences are deterministic.
     */
    @Test fun testBackupWithMediaPathsDeterministic() = runBlocking {
        val recordJson = """{
            "title":"Test","conversationId":"chat-1","hash":"rev-1",
            "mediaPaths":["/path/to/image.jpg","/path/to/video.mp4"]
        }""".trimIndent()
        val snap = snapshot(
            transcriptText = "Content with media",
            recordJson = recordJson
        )

        val label1 = archive.backup(snap)!!
        Thread.sleep(10)
        val label2 = archive.backup(snap)!!

        assertEquals(label1, label2)

        // Verify stored bytes are identical
        val file1 = File(scratchDir, "verify1")
        val file2 = File(scratchDir, "verify2")
        fakeDocuments.download(label1, file1)
        fakeDocuments.download(label2, file2)
        assertTrue(file1.readBytes().contentEquals(file2.readBytes()))
    }

    /**
     * Regression: Restore into target with existing files does not leave partial state on failure.
     * Validates atomic move - failed restore leaves target intact.
     */
    @Test fun testRestoreFailedLeavesTargetIntact() = runBlocking {
        // First, create a valid backup and restore it
        val snap = snapshot(transcriptText = "Original content")
        val label = archive.backup(snap)!!

        val targetDir = File(temp, "restored").apply { mkdirs() }
        archive.restore(label, targetDir)
        assertEquals("Original content", File(targetDir, "chat.txt").readText())

        // Now tamper the archive to cause restore failure
        val tampered = """{"magic":"W2T-TRANSCRIPT-V1","conversationId":"chat-1","transcriptHash":"aaa","recordHash":"bbb","transcript":"tampered","record":"{}","revision":"rev-1","transcriptFile":"chat.txt"}"""
        fakeDocuments.forcePut(label, tampered.toByteArray())

        // Attempt restore - should fail
        val restored = archive.restore(label, targetDir)
        assertFalse(restored)

        // Original content should remain intact
        assertEquals("Original content", File(targetDir, "chat.txt").readText())
    }
}