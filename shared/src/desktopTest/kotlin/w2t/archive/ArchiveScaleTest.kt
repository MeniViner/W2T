package w2t.archive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.AccountWrites
import w2t.cloud.fullHash
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import java.io.File

class ArchiveScaleTest {
    @get:Rule val temp = TemporaryFolder()
    private val channel = CloudChatVaultTest.SyntheticChannel()
    private var scans = 0
    private var deltas = 0
    private var rows = 0L
    private var bytes = 0L
    private val wire = object : CloudWire by channel {
        override suspend fun documents(drive: CloudDrive): List<RemoteDocument> {
            scans++
            return channel.documents(drive).also { rows += it.size }
        }
        override suspend fun documentsAfter(drive: CloudDrive, afterMessageId: Long): List<RemoteDocument>? {
            deltas++
            if (channel.rows.none { it.messageId == afterMessageId }) return null
            return channel.rows.filter { it.messageId > afterMessageId }.also { rows += it.size }
        }
        override suspend fun download(drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit) {
            channel.download(drive, document, target, progress)
            bytes += target.length()
        }
        override suspend fun independentDownload(drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit) =
            download(drive, document, target, progress)
    }
    private fun account() = AccountWrites(19L, wire, temp.newFolder(), ByteArray(32), { true }, gapMillis = 1L)

    @Test fun inventoryScalesWithChanges() = runBlocking {
        val drive = account().open(charArrayOf(), create = true)
        val file = temp.newFile()
        val start = System.nanoTime()
        for (n in 1..1000) {
            file.writeBytes(ByteArray(256) { (if (it % 2 == 0) n else n / 256).toByte() })
            val digest = fullHash(file)
            drive.syncMedia(file, digest)
            drive.checkMedia(digest)
            if (n in listOf(1, 100, 1000)) {
                println("files=$n scans=$scans deltas=$deltas rows=$rows bytes=$bytes ms=${(System.nanoTime()-start)/1_000_000}")
            }
        }
        val initial = scans
        assertEquals(1001, channel.rows.size)
        drive.close()
        val fresh = account().open(charArrayOf())
        val inventory = fresh.inventory()
        assertEquals(1000, inventory.size)
        println("reconnect scans=${scans-initial} rows=$rows bytes=$bytes")
        val before = scans
        file.writeText("new message")
        fresh.syncMedia(file, fullHash(file))
        fresh.checkMedia(fullHash(file))
        println("append scans=${scans-before} rows=$rows bytes=$bytes")
        assertEquals(256_011L, bytes)
        assertTrue("one listing per object is too expensive", initial < 20)
        fresh.close()
    }
}
