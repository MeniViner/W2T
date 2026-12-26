package w2t.archive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.AccountWrites
import w2t.cloud.fullHash
import w2t.drive.*

class ArchiveInventoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val channel = CloudChatVaultTest.SyntheticChannel()
    private fun account(directory: File, wire: CloudWire = channel) =
        AccountWrites(19L, wire, directory, ByteArray(32), { true }, gapMillis = 1L)

    @Test fun rememberedIdentityPrecedesTitleAndNeverFallsBackAfterLoss() = runBlocking {
        val dir = temp.newFolder()
        val original = account(dir).open(charArrayOf(), true).use { it.drive }
        var known: Discovery = Discovery.Found(original)
        var lookups = 0
        val renamed = object : CloudWire by channel {
            override suspend fun discover(account: Long): Discovery = error("Title lookup not allowed")
            override suspend fun discoverKnown(drive: CloudDrive): Discovery {
                lookups++
                assertEquals(original, drive)
                return known
            }
        }
        account(dir, renamed).open(charArrayOf()).close()
        assertEquals(1, lookups)
        for (state in listOf(Discovery.Missing, Discovery.Inaccessible, Discovery.Ambiguous,
            Discovery.Found(original.copy(chatId = -912)))) {
            known = state
            assertEquals(Discovery.Inaccessible, account(dir, renamed).discover())
            assertTrue(runCatching { account(dir, renamed).open(charArrayOf(), true) }.isFailure)
        }
        assertEquals(1, channel.created)
    }

    @Test fun badCredentialsOrIncompleteListingsInvalidateCachedInventory() = runBlocking {
        val directory = temp.newFolder()
        var truncated = false
        var denied = false
        val remote = object : CloudWire by channel {
            override suspend fun documents(drive: CloudDrive): List<RemoteDocument> {
                if (denied) throw IOException("Unavailable history page")
                return channel.documents(drive).let { if (truncated) it.dropLast(1) else it }
            }
        }
        val drive = account(directory, remote).open(charArrayOf(), true)
        val file = temp.newFile().apply { writeText("source") }
        drive.syncMedia(file, fullHash(file))
        val committed = channel.rows.toList()
        assertEquals(1, drive.inventory().size)
        truncated = true
        assertTrue(runCatching { drive.inventory() }.isFailure)
        denied = true
        assertTrue(runCatching { drive.mediaObject(fullHash(file)) }.isFailure)
        assertEquals(committed, channel.rows)
        denied = false
        truncated = false
        assertEquals(1, drive.inventory().size)
        drive.close()
    }

    @Test fun malformedUnsupportedAndDuplicateW2tCaptionsCannotAuthorizeAnotherWrite() = runBlocking {
        val dir = temp.newFolder()
        val file = temp.newFile().apply { writeText("source") }
        val drive = account(dir).open(charArrayOf(), true)
        drive.syncMedia(file, fullHash(file))
        val media = channel.rows.last()
        channel.rows += media.copy(messageId = 3, caption = "unrelated document")
        assertEquals(1, drive.inventory().size)
        file.writeText("addition")
        for (caption in listOf(media.caption, "W2T2:broken", "W2T4:unknown", "W2T2-unknown")) {
            channel.rows += media.copy(messageId = 4, caption = caption)
            assertTrue(runCatching { drive.inventory() }.isFailure)
            assertTrue(runCatching { drive.syncMedia(file, fullHash(file)) }.isFailure)
            assertEquals(4, channel.rows.size)
            channel.rows.removeAt(3)
        }
        val index = channel.rows.indexOf(media)
        channel.rows[index] = media.copy(sizeBytes = 1)
        assertTrue(drive.inventory().isEmpty())
        channel.rows[index] = media
        assertEquals(1, drive.inventory().size)
        drive.close()
    }
}
