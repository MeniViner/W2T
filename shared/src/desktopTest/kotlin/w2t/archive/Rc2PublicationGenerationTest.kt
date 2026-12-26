package w2t.archive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.AccountWrites
import w2t.cloud.WritePaused
import w2t.cloud.fullHash
import w2t.drive.CloudDrive
import w2t.drive.CloudWire

/** Exercise real account journal, bound drive, independent reads and frame cache. */
class Rc2PublicationGenerationTest {
    @get:Rule val temp = TemporaryFolder()
    private val remote = CloudChatVaultTest.SyntheticChannel()
    private val clock = AtomicLong(1000L)
    private var current = true
    private var disconnectOnVerification = false
    private var armOnDelta = false
    private var rateLimitOnDelta = false
    private var lostReceipt = false
    private var proofBlocked = false
    private var ambiguous = false
    private var attempts = 0
    private var switchAtDownloadVerification = false
    private var replaceAfterRead = false
    private var ranges = 0
    private var independent = 0
    private var switchDuringRange = false

    private val wire = object : CloudWire by remote {
        override suspend fun verify(drive: CloudDrive) {
            remote.verify(drive)
            if (disconnectOnVerification) current = false
        }
        override suspend fun documentsAfter(drive: CloudDrive, afterMessageId: Long): List<RemoteDocument> {
            if (armOnDelta) disconnectOnVerification = true
            if (rateLimitOnDelta) throw TelegramException(429, "retry after 90", 90)
            return remote.rows.filter { it.messageId > afterMessageId }
        }
        override suspend fun range(drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int): ByteArray {
            ranges++
            val bytes = remote.bytes.getValue(document.messageId)
            if (switchDuringRange) current = false
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        override suspend fun send(drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit): RemoteDocument {
            attempts++
            if (ambiguous) throw SocketTimeoutException("no response or pending id")
            val result = remote.send(drive, file, caption, onPending, progress)
            if (lostReceipt) {
                lostReceipt = false
                onPending(-55)
                throw SocketTimeoutException("synthetic acknowledgement lost")
            }
            return result
        }
        override suspend fun sendPhotoDocument(drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit) =
            send(drive, file, caption, onPending, progress)
        override suspend fun independentDownload(drive: CloudDrive, document: RemoteDocument,
            target: File, progress: (Long, Long) -> Unit) {
            independent++
            if (proofBlocked) throw java.io.IOException("No independent copy yet")
            remote.download(drive, document, target, progress)
            if (switchAtDownloadVerification) disconnectOnVerification = true
            if (replaceAfterRead) {
                val index = remote.rows.indexOf(document)
                remote.rows[index] = document.copy(uniqueFileId = "replaced")
            }
        }
    }

    private suspend fun open(dir: File, create: Boolean = false) =
        AccountWrites(19L, wire, dir, ByteArray(32), { current }, clock = clock::incrementAndGet, gapMillis = 1L).open(charArrayOf(), create)

    private fun source() = temp.newFile().apply { writeText("private synthetic media") }

    @Test fun cachedFrameCannotFollowASignedOutAccount() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            drive.syncMedia(file, fullHash(file))
            val item = drive.inventory().single()
            val player = drive.streamMedia(item)
            try {
                assertEquals(2, player.read(0, 2).size)
                current = false
                assertTrue("A cached frame escaped after sign-out", runCatching { player.read(2, 3) }.isFailure)
                assertEquals(1, ranges)
            } finally { player.close() }
        }
    }

    @Test fun resultOfInFlightRangeIsDiscardedAfterSwitch() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            drive.syncMedia(file, fullHash(file))
            val player = drive.streamMedia(drive.inventory().single())
            switchDuringRange = true
            try {
                assertTrue("Stale in-flight response", runCatching { player.read(0, 3) }.isFailure)
                assertEquals(1, ranges)
            } finally { player.close() }
        }
    }

    @Test fun signOutWhileReadingHeaderStopsBeforeProtectedPayload() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            drive.protect("synthetic-only".toCharArray())
            drive.syncMedia(file, fullHash(file), encrypted = true)
            val player = drive.streamMedia(drive.inventory().single())
            switchDuringRange = true
            try {
                assertTrue(runCatching { player.read(0, 2) }.isFailure)
                assertEquals("No request for a frame after sign-out", 1, ranges)
            } finally { player.close() }
        }
    }

    @Test fun staleInventoryCannotAuthorizeAfterSignOut() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            val digest = fullHash(file)
            drive.syncMedia(file, digest)
            assertNotNull(drive.mediaObject(digest))
            current = false
            assertTrue(runCatching { drive.mediaObject(digest) }.isFailure)
            assertTrue(runCatching { drive.inventory(fresh = false) }.isFailure)
        }
    }

    @Test fun switchDuringFinalVerificationStopsBeforeSubmission() = runBlocking {
        val dir = temp.newFolder()
        val file = source()
        open(dir, true).use { drive ->
            armOnDelta = true
            assertTrue(runCatching { drive.syncMedia(file, fullHash(file)) }.isFailure)
            assertFalse(current)
            assertEquals("Only the initial channel seal may be present", 1, remote.rows.size)
        }
        current = true
        armOnDelta = false
        disconnectOnVerification = false
        open(dir).use { drive ->
            drive.syncMedia(file, fullHash(file))
            assertEquals("Preparation failed before submission and must not strand the journal", 2, attempts)
            assertEquals(2, remote.rows.size)
        }
    }

    @Test fun preparationWaitPersistsAcrossRestartAndThenAllowsExactlyOneSend() = runBlocking {
        val dir = temp.newFolder()
        val file = source()
        val until = open(dir, true).use { drive ->
            rateLimitOnDelta = true
            val error = runCatching { drive.syncMedia(file, fullHash(file)) }.exceptionOrNull()
            assertTrue(error is WritePaused)
            checkNotNull((error as WritePaused).until)
        }
        rateLimitOnDelta = false
        open(dir).use { drive ->
            val error = runCatching { drive.syncMedia(file, fullHash(file)) }.exceptionOrNull()
            assertEquals(until, (error as WritePaused).until)
            assertEquals("Only the channel seal was sent", 1, attempts)
            clock.set(until + 1)
            drive.syncMedia(file, fullHash(file))
            assertEquals(2, attempts)
            assertEquals(2, remote.rows.size)
        }
    }

    @Test fun timeoutInsideSendWithoutTemporaryIdBlocksRetryEvenOnRestart() = runBlocking {
        val dir = temp.newFolder()
        val file = source()
        open(dir, true).use { drive ->
            ambiguous = true
            assertTrue(runCatching { drive.syncMedia(file, fullHash(file)) }.exceptionOrNull() is SocketTimeoutException)
            assertEquals(2, attempts)
        }
        ambiguous = false
        open(dir).use { drive ->
            assertTrue(runCatching { drive.syncMedia(file, fullHash(file)) }.isFailure)
            file.writeText("another")
            assertTrue(runCatching { drive.syncMedia(file, fullHash(file)) }.isFailure)
            assertEquals("No resubmission of an uncertain operation", 2, attempts)
            assertEquals(1, remote.rows.size)
        }
    }

    @Test fun inFlightIndependentReadCannotCommitAfterSignOut() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            val digest = fullHash(file)
            drive.syncMedia(file, digest)
            val dir = temp.newFolder()
            switchAtDownloadVerification = true
            assertTrue(runCatching { drive.restoreMedia(digest, File(dir, "restored"), independent = true) }.isFailure)
            assertFalse(current)
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test fun restartAfterAcceptedMediaReconcilesWithoutResubmission() = runBlocking {
        val dir = temp.newFolder()
        val file = source()
        val digest = fullHash(file)
        open(dir, true).use { drive ->
            lostReceipt = true
            assertTrue(runCatching { drive.syncMedia(file, digest) }.isFailure)
        }
        open(dir).use { drive ->
            drive.syncMedia(file, digest)
            drive.checkMedia(digest)
            assertEquals(1, independent)
            assertEquals(2, remote.rows.size)
            assertEquals(1, remote.created)
            file.writeText("next")
            drive.syncMedia(file, fullHash(file))
            assertEquals(3, remote.rows.size)
        }
    }

    @Test fun lostMediaReceiptRequiresStableLocatorBeforeNextPublication() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            val digest = fullHash(file)
            lostReceipt = true
            assertTrue(runCatching { drive.syncMedia(file, digest) }.isFailure)
            val accepted = remote.rows.last()
            assertEquals(digest, drive.inventory().single().file.sha256)
            replaceAfterRead = true
            assertTrue("A replaced locator cannot settle an uncertain send",
                runCatching { drive.checkMedia(digest) }.isFailure)
            assertEquals(2, remote.rows.size)
            replaceAfterRead = false
            remote.rows[remote.rows.lastIndex] = accepted
            drive.checkMedia(digest)
            assertEquals(2, independent)
            file.writeText("transcript")
            drive.chats.uploadTranscript(fullHash(file), file)
            assertEquals(3, remote.rows.size)
        }
    }

    @Test fun acceptedFamilyMediaWithDelayedProofDoesNotBlockWeekendTranscript() = runBlocking {
        val dir = temp.newFolder()
        val file = source()
        val digest = fullHash(file)
        open(dir, true).use { drive ->
            lostReceipt = true
            assertTrue(runCatching { drive.syncMedia(file, digest) }.exceptionOrNull() is SocketTimeoutException)
            assertEquals(digest, drive.inventory().single().file.sha256)
            proofBlocked = true
            assertTrue(runCatching { drive.checkMedia(digest) }.exceptionOrNull() is java.io.IOException)
            val weekend = temp.newFile().apply { writeText("Weekend") }
            drive.chats.uploadTranscript(fullHash(weekend), weekend)
            assertEquals(3, attempts)
        }
        open(dir).use { drive ->
            proofBlocked = false
            drive.checkMedia(digest)
            assertEquals(2, independent)
            assertEquals(3, attempts)
            assertEquals(1, drive.inventory().size)
        }
    }

    @Test fun lostReplyDuringWriterDelayCannotConsumeOnlyIndependentRead() = runBlocking {
        val dir = temp.newFolder()
        open(dir, true).close()
        val file = source()
        val label = fullHash(file)
        val account = AccountWrites(19L, wire, dir, ByteArray(32), { current },
            clock = clock::incrementAndGet, gapMillis = 90_000L)
        account.open(charArrayOf()).use { drive ->
            lostReceipt = true
            assertTrue(runCatching { drive.chats.uploadIndex(label, file) }.exceptionOrNull() is SocketTimeoutException)
            val target = temp.newFolder().resolve("index")
            val wait = runCatching { drive.chats.readBack(label, target) }.exceptionOrNull() as WritePaused
            assertEquals(0, independent)
            assertFalse(target.exists())
            clock.set(checkNotNull(wait.until) + 1)
            drive.chats.readBack(label, target)
            assertEquals(label, fullHash(target))
            assertEquals(1, independent)
            assertEquals(2, attempts)
        }
    }

    @Test fun sameSessionIndependentReadAfterLostAckUnblocksNextWrite() = runBlocking {
        open(temp.newFolder(), true).use { drive ->
            val file = source()
            val digest = fullHash(file)
            lostReceipt = true
            assertTrue(runCatching { drive.chats.uploadIndex(digest, file) }.isFailure)
            val recovered = File(temp.newFolder(), "recovered")
            drive.chats.readBack(digest, recovered)
            assertEquals(digest, fullHash(recovered))
            assertEquals(1, independent)
            file.writeText("next conversation")
            drive.chats.uploadTranscript(fullHash(file), file)
            assertEquals(3, remote.rows.size)
        }
    }
}
