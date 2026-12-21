package w2t.cloud

import com.drdisagree.teledrive.core.common.AppResult
import com.drdisagree.teledrive.core.telegram.*
import com.drdisagree.teledrive.domain.model.*
import com.drdisagree.teledrive.domain.repository.FileRepository
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.archive.CloudChatVaultTest.SyntheticChannel
import w2t.drive.*

class DriveQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val wire = SyntheticChannel()
    private val password get() = "Synthetic local test".toCharArray()
    private val key = ByteArray(32) { it.toByte() }
    private fun client(dir: File, remote: CloudWire = wire) =
        AccountWrites(19, remote, dir, key, alive = { true }, gapMillis = 1)

    @Test fun plainChannelSupportsOptInAndVerifiedDeletionWithoutTouchingOtherObjects() = runBlocking {
        val dir = tmp.newFolder()
        val remote = object : CloudWire by wire {
            override suspend fun remove(drive: CloudDrive, document: RemoteDocument) {
                wire.verify(drive)
                check(wire.rows.remove(document))
                wire.bytes.remove(document.messageId)
            }
        }
        val drive = client(dir,remote).open(charArrayOf(),true)
        assertTrue(drive.standard)
        val plain = tmp.newFile("example.pdf").apply { writeText("plain sample") }
        val secret = tmp.newFile().apply { writeText("protected sample") }
        drive.syncMedia(plain,fullHash(plain),originalMillis = 1700000000123L)
        assertEquals(1700000000123L,drive.inventory().single().date)
        assertArrayEquals(plain.readBytes(),wire.bytes[2L])
        assertEquals(plain.name,wire.rows.last().fileName)
        drive.checkMedia(fullHash(plain))
        drive.protect(password)
        drive.syncMedia(secret,fullHash(secret),true)
        assertFalse(wire.bytes.getValue(3L).contentEquals(secret.readBytes()))
        val items = drive.inventory()
        assertEquals(2,items.size)
        assertTrue(runCatching { client(dir).open(charArrayOf()) }.exceptionOrNull() is MediaPasswordRequired)
        assertTrue(runCatching { client(dir).open("incorrect password".toCharArray()) }.isFailure)
        val restored = client(dir,remote).open(password)
        restored.checkMedia(fullHash(secret))
        restored.checkMedia(fullHash(plain))
        val protected = items.single { it.encrypted }
        restored.remove(protected)
        assertEquals(listOf(plain.name),restored.inventory().map { it.file.name })
        assertTrue(plain.isFile && secret.isFile)
        restored.syncMedia(secret,fullHash(secret),true)
        assertEquals(2,restored.inventory().size)
        restored.close()
    }

    @Test fun mediaOnlyBackupSurvivesDeviceResumeAndRestoresExactBytes() = runBlocking {
        val dir = tmp.newFolder()
        File(dir,"creation-19").writeText("unsubmitted")
        val drive = client(dir).open(password,true)
        val source = tmp.newFile().apply { writeBytes(ByteArray(32769) { it.toByte() }) }
        val digest = fullHash(source)
        drive.syncMedia(source,digest)
        val wrapped = drive.wrapKey { it.copyOf() }
        drive.close()
        val resumed = client(dir).resume(drive.drive,wrapped)
        resumed.syncMedia(source,digest)
        assertEquals(2,wire.rows.size)
        assertTrue(resumed.files().isEmpty())
        val target = File(tmp.root,"restored")
        client(tmp.newFolder()).open(password).restoreMedia(digest,target)
        assertArrayEquals(source.readBytes(),target.readBytes())
        assertTrue(runCatching { client(dir).resume(drive.drive,ByteArray(32)) }.isFailure)
        resumed.close()
    }

    private fun repository(file: File): FileRepository {
        fun record() = DriveFile("local", null, "synthetic.pdf", file.length(), "application/pdf",
            FileCategory.DOCUMENT, file.path, null, null, null, null, null, BackupState.NONE,
            false, false, false, false, false, null, null, null, null, null, 0, 0, 0)
        val type = FileRepository::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "getFile" -> record()
                "importLocalFile" -> {
                    File(args[0] as String).copyTo(file)
                    AppResult.Success(record())
                }
                else -> error(method.name)
            }
        } as FileRepository
    }

    private suspend fun DriveQueue.expect(state: TransferState) {
        withTimeout(10000) { tasks.first { it.singleOrNull()?.state == state } }
    }

    @Test fun lostAcknowledgementRestartAndCleanRestoreThroughQueue() = runBlocking {
        val remote = object : CloudWire by wire {
            override suspend fun send(drive: CloudDrive, file: File, caption: String,
                onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit): RemoteDocument {
                val row = wire.send(drive, file, caption, onPending, progress)
                if (caption.startsWith("W2T2:")) throw IOException("lost acknowledgement")
                return row
            }
        }
        val dir = tmp.newFolder()
        val source = tmp.newFile().apply { writeBytes(ByteArray(1_048_611) { (it * 37).toByte() }) }
        val sha = fullHash(source)
        val sender = DriveQueue(repository(source))
        assertFalse(sender.automaticImports)
        assertFalse(sender.enqueueUpload("local").isSuccess)
        sender.attach(client(dir, remote).open(password, true), dir, key)
        val task = sender.enqueueUpload("local").getOrNull()!!
        sender.expect(TransferState.FAILED)
        sender.detach()
        assertEquals(2, wire.rows.size)
        assertFalse(wire.rows.last().caption.contains("synthetic.pdf"))
        assertFalse(File(dir, "transfers.bin").readText().contains("synthetic.pdf"))
        val restarted = DriveQueue(repository(source))
        restarted.attach(client(dir).open(password), dir, key)
        restarted.retry(task)
        restarted.expect(TransferState.COMPLETED)
        restarted.detach()
        assertEquals(2, wire.rows.size)
        assertTrue(source.delete())
        val fresh = tmp.newFolder()
        val restored = File(fresh, "restored")
        val receiver = DriveQueue(repository(restored))
        val reader = client(fresh).open(password)
        receiver.attach(reader, fresh, key)
        receiver.enqueueDownload(reader.files().single().label)
        receiver.expect(TransferState.COMPLETED)
        assertEquals(sha, fullHash(restored))
        receiver.detach()
    }

    @Test fun noBlindCreationAfterTimeoutOrUntrustedSearch() = runBlocking {
        val dir = tmp.newFolder()
        val remote = object : CloudWire by wire {
            override suspend fun create(account: Long, marker: String): CloudDrive {
                wire.create(account, marker)
                throw IOException("timeout")
            }
        }
        assertTrue(runCatching { client(dir, remote).open(password, true) }.isFailure)
        assertTrue(runCatching { client(dir).open(password, true) }.isFailure)
        client(dir).open(password).close()
        assertEquals(1, wire.created)
        for (found in listOf(Discovery.Ambiguous, Discovery.Inaccessible, null)) {
            val bad = object : CloudWire by wire {
                override suspend fun discover(account: Long) = found ?: error("search failed")
            }
            assertTrue(runCatching { client(tmp.newFolder(), bad).open(password, true) }.isFailure)
        }
        assertEquals(1, wire.created)
    }

    @Test fun duplicateSubmissionTamperAndStaleAccount() = runBlocking {
        val dir = tmp.newFolder()
        val source = tmp.newFile().apply { writeText("immutable content") }
        val drive = client(dir).open(password, true)
        val item = drive.uploadFile("doc.txt", source)
        assertEquals(item, drive.uploadFile("doc.txt", source))
        assertEquals(2, wire.rows.size)
        val target = File(dir,"bad")
        wire.bytes.getValue(2L)[3] = (wire.bytes.getValue(2L)[3].toInt() xor 1).toByte()
        assertTrue(runCatching { drive.downloadFile(item.label, target) }.isFailure)
        assertFalse(target.exists())
        drive.close()
        val stale = object : CloudWire by wire { override suspend fun account() = 27L }
        assertTrue(runCatching { client(dir, stale).open(password) }.isFailure)
        assertTrue(runCatching { client(dir).open("invalid passphrase".toCharArray()) }.isFailure)
        assertEquals(2, wire.rows.size)
    }

    @Test fun waitSurvivesRestartWithoutSecondSend() = runBlocking {
        var attempts = 0
        val dir = tmp.newFolder()
        val remote = object : CloudWire by wire {
            override suspend fun send(drive: CloudDrive, file: File, caption: String,
                onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit): RemoteDocument {
                if (!caption.startsWith("W2T2:")) return wire.send(drive,file,caption,onPending,progress)
                attempts++
                throw TelegramException(429,"simulated", 60)
            }
        }
        val source = tmp.newFile().apply { writeText("wait") }
        repeat(2) {
            val drive = client(dir,remote).open(password, it == 0)
            val result = runCatching { drive.uploadFile("file",source) }.exceptionOrNull()
            assertTrue(result is WritePaused)
            drive.close()
        }
        assertEquals(1, attempts)
    }

    @Test fun encryptedSeekValidatesOnlyRequestedFramesAndRejectsTamper() = runBlocking {
        val requests = mutableListOf<Int>()
        val remote = object : CloudWire by wire {
            override suspend fun range(drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int): ByteArray {
                requests.add(count)
                return wire.bytes.getValue(document.messageId).copyOfRange(offset.toInt(), offset.toInt()+count)
            }
        }
        val bytes = ByteArray(2_600_000) { (it % 197).toByte() }
        val file = tmp.newFile().apply { writeBytes(bytes) }
        val drive = client(tmp.newFolder(), remote).open(password, true)
        val item = drive.uploadFile("sample.mp4", file)
        val stream = drive.stream(item)
        assertArrayEquals(bytes.copyOfRange(2_400_000,2_400_120), stream.read(2_400_000,120))
        assertTrue(requests.sum() < 600_000)
        assertArrayEquals(bytes.copyOfRange(20,30),stream.read(20,10))
        val cipher = wire.bytes.getValue(2L)
        cipher[1_250_000] = (cipher[1_250_000].toInt() xor 1).toByte()
        assertTrue(runCatching { stream.read(1_200_000,10) }.isFailure)
        stream.close()
        drive.close()
    }

    @Test fun driveNameIsPartOfAuthentication() = runBlocking {
        val dir = tmp.newFolder()
        AccountWrites(19, wire, dir, key, { true }, gapMillis = 1, scope = "family").open(password, true).close()
        assertTrue(runCatching { client(dir).open(password) }.isFailure)
        assertEquals(1,wire.created)
    }

    @Test fun indexCannotRefreshBeforeUnlockOrAfterDisconnect() = runBlocking {
        val index = CloudIndex()
        assertFalse(index.fullResync().isSuccess)
        val writer = client(tmp.newFolder()).open(password, true)
        index.attach(writer, writer.files())
        val item = writer.uploadFile("name", tmp.newFile().apply { writeText("contents") })
        assertEquals(1, index.incrementalSync().getOrNull()!!.inserted)
        assertEquals(item,index.files.value!!.single())
        index.detach()
        assertFalse(index.syncOnStart().isSuccess)
        assertNull(index.files.value)
        writer.close()
    }
}
