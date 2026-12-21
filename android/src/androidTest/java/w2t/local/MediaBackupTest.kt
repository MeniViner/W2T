package w2t.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.core.crypto.KeystoreManager
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.*
import w2t.drive.*

class MediaBackupTest {
    @Test fun encryptedMediaRoundTripWithAndroidKeystore() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = java.nio.file.Files.createTempDirectory(context.noBackupFilesDir.toPath(),"synthetic").toFile()
        try {
            val wire = SyntheticChannel()
            val key = ByteArray(32) { it.toByte() }
            fun client() = AccountWrites(19,wire,dir,key,{true},gapMillis=1)
            val drive = client().open("synthetic password".toCharArray(),true)
            val source = File(dir,"sample").apply { writeText("synthetic media") }
            val digest = fullHash(source)
            drive.syncMedia(source,digest)
            val sealed = drive.wrapKey(KeystoreManager()::encrypt)
            drive.close()
            val resumed = client().resume(drive.drive,KeystoreManager().decrypt(sealed))
            resumed.syncMedia(source,digest)
            assertEquals(2,wire.rows.size)
            resumed.checkMedia(digest)
            wire.bytes.getValue(2L)[0]++
            assertTrue(runCatching { resumed.checkMedia(digest) }.isFailure)
            wire.bytes.getValue(2L)[0]--
            val target = File(dir,"copy")
            resumed.restoreMedia(digest,target)
            assertEquals(source.readText(),target.readText())
            resumed.close()
        } finally { dir.deleteRecursively() }
    }

    private class SyntheticChannel : CloudWire {
        val bytes = mutableMapOf<Long, ByteArray>()
        val rows = mutableListOf<RemoteDocument>()
        private var channel: CloudDrive? = null
        var created = 0
        override suspend fun account() = 19L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String): CloudDrive {
            check(channel == null)
            created++
            return CloudDrive(account, -910L, marker).also { channel = it }
        }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        override suspend fun documents(drive: CloudDrive) = rows.toList().asReversed()
        override suspend fun send(
            drive: CloudDrive, file: File, caption: String, onPending: suspend (Long) -> Unit,
            progress: (Long, Long) -> Unit
        ): RemoteDocument {
            verify(drive)
            val id = rows.size + 1L
            bytes[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { rows.add(it) }
        }
        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            verify(drive)
            target.writeBytes(bytes.getValue(document.messageId))
        }
    }
}
