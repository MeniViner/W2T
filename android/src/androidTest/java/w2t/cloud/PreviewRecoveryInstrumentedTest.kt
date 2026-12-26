package w2t.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery
import w2t.drive.DocumentThumbnail

/** Independent local roots, one synthetic remote. No native Telegram session or shared client cache. */
@RunWith(AndroidJUnit4::class)
class PreviewRecoveryInstrumentedTest {
    private class Archive : CloudWire {
        private var channel: CloudDrive? = null
        val rows = mutableListOf<RemoteDocument>()
        val covers = mutableMapOf<Long, ByteArray>()
        val originals = mutableMapOf<Long, ByteArray>()
        var previewBytes = 0
        var originalBytes = 0

        override suspend fun account() = 81L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String) =
            CloudDrive(account, -799L, marker).also { check(channel == null); channel = it }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        override suspend fun documents(drive: CloudDrive) = rows.reversed()
        override suspend fun send(
            drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
        ): RemoteDocument {
            verify(drive)
            val id = rows.size + 1L
            originals[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "remote-$id", "unique-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { rows.add(it) }
        }
        override suspend fun sendPhotoDocument(
            drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
        ): RemoteDocument = send(drive, file, caption, onPending, progress).also {
            covers[it.messageId] = checkNotNull(DocumentThumbnail.prepare(file)).jpeg
        }
        override suspend fun thumbnail(drive: CloudDrive, document: RemoteDocument): ByteArray? {
            verify(drive)
            check(document in rows)
            return covers[document.messageId]?.also { previewBytes += it.size }
        }
        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            verify(drive)
            val data = originals.getValue(document.messageId)
            originalBytes += data.size
            target.writeBytes(data)
        }
    }

    @Test fun secondClientBrowsesThumbnailWithoutRequestingOriginalAndProtectedUploadHasNoPublicCover() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "preview-").toFile()
            try {
                val service = Archive()
                suspend fun client(id: Int) = AccountWrites(service.account(), service,
                    File(root, "client$id").apply { check(mkdir()) }, ByteArray(32) { id.toByte() },
                    { true }, gapMillis = 1L)
                val first = client(1)
                val image = File(first.directory, "family.jpg")
                val bitmap = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xff23a272.toInt())
                image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                bitmap.recycle()
                val hash = fullHash(image)
                first.open(charArrayOf(), true).use { sender ->
                    sender.syncMedia(image, hash, encrypted = false)
                }
                assertEquals(2, service.rows.size) // Seal and one original document with an attached preview.
                first.directory.deleteRecursively()
                val second = client(2)
                second.open(charArrayOf()).use { receiver ->
                    val item = receiver.inventory().single()
                    assertEquals(hash, item.file.sha256)
                    val pool = PreviewPool()
                    repeat(3) {
                        val bytes = checkNotNull(pool.load(hash) { receiver.thumbnail(hash) })
                        val preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        assertEquals(320, preview.width)
                        assertEquals(240, preview.height)
                        preview.recycle()
                    }
                    assertEquals(0, service.originalBytes)
                    assertEquals(service.covers.values.single().size, service.previewBytes)
                    val downloaded = File(second.directory, "retrieved.jpg")
                    receiver.restoreMedia(hash, downloaded)
                    assertEquals(hash, fullHash(downloaded))
                    assertEquals(downloaded.length(), service.originalBytes.toLong())
                    receiver.protect("synthetic-legacy-pass".toCharArray())
                    val other = File(second.directory, "protected.jpg")
                    other.writeBytes(downloaded.readBytes() + byteArrayOf(0))
                    val protected = fullHash(other)
                    receiver.syncMedia(other, protected, encrypted = true)
                    assertEquals(1, service.covers.size)
                    assertNull(receiver.thumbnail(protected))
                    assertEquals(3, service.rows.size)
                }
            } finally {
                root.deleteRecursively()
            }
            Unit
        }
}
