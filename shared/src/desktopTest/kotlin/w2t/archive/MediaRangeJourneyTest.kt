package w2t.archive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.AccountWrites
import w2t.cloud.fullHash
import w2t.drive.CloudDrive
import w2t.drive.CloudWire

/** The same BoundDrive used by the three Android entry points. No decoder runs here. */
class MediaRangeJourneyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun coldPreviewSeekCancelledRangeRetryAndExplicitCopyReuseOneObject() = runBlocking {
        val length = 70_000_000L
        val clip = temp.newFile("trip.mp4")
        RandomAccessFile(clip, "rw").use {
            it.setLength(length)
            it.writeBytes("head")
            it.seek(length - 4)
            it.writeBytes("tail")
        }
        val digest = fullHash(clip)
        val remote = CloudChatVaultTest.SyntheticChannel()
        val offsets = mutableListOf<Long>()
        var bytes = 0L
        var fullReads = 0
        var previews = 0
        var cancelled = 0
        var offline = true
        var stall = false
        val started = CompletableDeferred<Unit>()
        val wire = object : CloudWire by remote {
            override suspend fun thumbnail(drive: CloudDrive, document: RemoteDocument): ByteArray {
                previews++
                return byteArrayOf(7)
            }

            override suspend fun range(drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int): ByteArray {
                check(document == remote.rows[1])
                offsets += offset
                if (offline) throw IOException("offline")
                if (stall) {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { cancelled++ }
                }
                check(count in 1..2_097_152 && offset + count <= length)
                bytes += count
                return remote.bytes.getValue(document.messageId).copyOfRange(offset.toInt(), offset.toInt() + count)
            }

            override suspend fun download(drive: CloudDrive, document: RemoteDocument, target: File,
                progress: (Long, Long) -> Unit) {
                fullReads++
                remote.download(drive, document, target, progress)
            }
        }
        fun client() = AccountWrites(19L, wire, temp.newFolder(), ByteArray(32), { true }, gapMillis = 1L)
        client().open(charArrayOf(), true).use { drive ->
            drive.syncMedia(clip, digest, encrypted = false)
            drive.syncMedia(clip, digest, encrypted = false)
        }
        assertTrue(clip.delete())
        client().open(charArrayOf(), false).use { drive ->
            val item = drive.inventory().single()
            repeat(3) { assertArrayEquals(byteArrayOf(7), drive.thumbnail(digest)) }
            assertEquals(3, previews)
            assertTrue(offsets.isEmpty())
            assertEquals(0, fullReads)
            drive.streamMedia(item).use { stream ->
                assertTrue(runCatching { stream.read(0, 4) }.exceptionOrNull() is IOException)
                assertEquals(0L, bytes)
            }
            offline = false
            val stream = drive.streamMedia(item)
            stream.use {
                assertEquals(length, stream.size())
                assertArrayEquals("head".toByteArray(), stream.read(0, 4))
                val firstBytes = bytes
                assertTrue(firstBytes in 1L..2_097_152L)
                stream.read(4, 64)
                assertEquals(firstBytes, bytes)
                assertArrayEquals("tail".toByteArray(), stream.read(length - 4, 4))
                assertTrue(offsets.last() > length * 9 / 10)
                assertTrue(bytes in (firstBytes + 1)..4_194_304L)
                stall = true
                val job = launch { stream.read(length / 2, 100) }
                withTimeout(5_000) { started.await() }
                job.cancelAndJoin()
            }
            assertEquals(1, cancelled)
            assertTrue(runCatching { stream.read(0, 1) }.isFailure)
            assertEquals(4, offsets.size)
            assertEquals(0, fullReads)
            val copy = File(temp.root, "explicit.mp4")
            drive.restoreMedia(digest, copy)
            assertEquals(length, copy.length())
            assertEquals(digest, fullHash(copy))
            assertEquals(1, fullReads)
            assertEquals(2, remote.rows.size) // seal + one video
            println("bytes=$bytes offsets=$offsets cancelled=$cancelled fullReads=$fullReads uploads=1")
        }
    }
}
