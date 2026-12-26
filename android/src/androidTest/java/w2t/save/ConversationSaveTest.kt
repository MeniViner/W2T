package w2t.save

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore.MediaColumns
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.cloud.fullHash

/** Real explicit Downloads writes, independent of the archive preparer and external chooser. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ConversationSaveTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val id = "fixture-${UUID.randomUUID()}"
    private val root = File(app.cacheDir, id).apply {
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(mkdirs())
    }
    private val zone = ZoneId.of("Asia/Jerusalem")
    private val summer = Instant.parse("2018-08-18T14:12:00Z")
    private val options = SaveOptions(folder = id, groupByType = true, conversationId = id, zoneId = zone.id)
    private val published = mutableListOf<SaveResult>()
    private val receipts = mutableListOf<File>()

    @After fun removeTestOutputs() = runBlocking {
        try {
            published.forEach { result ->
                assertTrue(MediaSaver.deleteOwned(app, checkNotNull(result.uri), checkNotNull(result.receipt)))
            }
            receipts.forEach { if (it.isFile) assertTrue(it.delete()) }
        } finally {
            app.getSharedPreferences("saved-conversation-folders", 0).edit().remove(id).commit()
            root.deleteRecursively()
        }
        Unit
    }

    private suspend fun save(source: File, category: String, message: Instant? = summer): File {
        val before = fullHash(source)
        val path = "W2T/$id/$category"
        val key = receiptKey("Downloads/$path", source.name, before, message?.toEpochMilli())
        receipts.add(File(app.noBackupFilesDir, "w2t-saves/$key.json"))
        val first = MediaSaver.save(app, source, message?.toEpochMilli(), null, options)
        assertEquals(first.error, "SAVED", first.status)
        published.add(first)
        assertTrue(first.bytesVerified)
        assertEquals("UNVERIFIED", first.gallery)
        val uri = requireNotNull(first.uri)
        val fields = arrayOf(MediaColumns.RELATIVE_PATH, MediaColumns.DATE_TAKEN, MediaColumns.DISPLAY_NAME)
        requireNotNull(app.contentResolver.query(uri, fields, null, null, null)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("${Environment.DIRECTORY_DOWNLOADS}/$path/", cursor.getString(0))
            assertEquals(source.name, cursor.getString(2))
            if (first.indexed == "VERIFIED" && message != null) {
                assertTrue(MediaTimestamps.close(Instant.ofEpochMilli(cursor.getLong(1)), message))
            }
        }
        assertEquals("primary:${Environment.DIRECTORY_DOWNLOADS}/W2T/$id",
            DocumentsContract.getDocumentId(MediaSaver.savedDirectory(app, id)))
        val copy = File(root, "result-${source.name}")
        requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
            copy.outputStream().use { input.copyTo(it) }
        }
        assertEquals(before, fullHash(source))
        val again = MediaSaver.save(app, source, message?.toEpochMilli(), null, options.copy(folder = "Renamed"))
        assertEquals("SKIPPED", again.status)
        assertEquals(uri, again.uri)
        assertTrue(again.bytesVerified)
        return copy
    }

    private fun fixture(ext: String, format: Bitmap.CompressFormat): File {
        val input = File(root, "family.$ext")
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff2759a1.toInt())
        input.outputStream().use { check(bitmap.compress(format, 91, it)) }
        bitmap.recycle()
        return input
    }

    private fun photo(ext: String, format: Bitmap.CompressFormat) = runBlocking {
        val input = fixture(ext, format)
        if (ext == "jpg") ExifInterface(input).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2020:04:10 09:30:00")
            saveAttributes()
        }
        val copy = save(input, if (ext == "webp") "Stickers" else "Media")
        val exif = ExifInterface(copy)
        assertEquals("VERIFIED", published.single().embedded)
        assertEquals(summer, MediaTimestamps.readExif(exif, zone, true))
        assertEquals("+03:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        if (ext == "jpg") assertEquals(ExifInterface.ORIENTATION_ROTATE_90,
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertTrue(BitmapFactory.decodeFile(input.path).sameAs(BitmapFactory.decodeFile(copy.path)))
    }

    private fun video(ext: String) = runBlocking {
        val input = File(root, "sample.$ext")
        InstrumentationRegistry.getInstrumentation().context.assets.open("containers/${input.name}").use { data ->
            input.outputStream().use { data.copyTo(it) }
        }
        val expected = File(root, "expected.$ext")
        input.copyTo(expected)
        Mp4Timestamps.rewrite(expected, summer)
        val copy = save(input, "Media")
        assertEquals(summer, Mp4Timestamps.readCreation(copy))
        // The only allowed changes are the MP4 timestamp header fields.
        assertArrayEquals(expected.readBytes(), copy.readBytes())
    }

    @Test fun jpeg() = photo("jpg", Bitmap.CompressFormat.JPEG)
    @Test fun png() = photo("png", Bitmap.CompressFormat.PNG)
    @Test fun webp() = photo("webp", Bitmap.CompressFormat.WEBP_LOSSLESS)
    @Test fun mp4() = video("mp4")
    @Test fun mov() = video("mov")
    @Test fun m4v() = video("m4v")
    @Test fun threeGp() = video("3gp")

    @Test fun captureWithoutMessageDateRetainsOriginalBytes() = runBlocking {
        val input = fixture("jpg", Bitmap.CompressFormat.JPEG)
        MediaTimestamps.writeExif(input, summer, zone)
        val copy = save(input, "Media", message = null)
        assertEquals("VERIFIED", published.single().embedded)
        assertEquals(fullHash(input), fullHash(copy))
    }
}
