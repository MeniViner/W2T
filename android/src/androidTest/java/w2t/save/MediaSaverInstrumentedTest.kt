package w2t.save

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Synthetic QA fixture only. No app-wide clearing, storage permissions, or real conversation files. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class MediaSaverInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val resolver = context.contentResolver
    private val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val folder = "W2T-test-${UUID.randomUUID()}"
    private val path = "${Environment.DIRECTORY_DOWNLOADS}/$folder/"
    private val source = File(context.cacheDir, "$folder.jpg")
    private val options = SaveOptions(folder = folder, zoneId = "Asia/Jerusalem")
    private val target = Instant.parse("2022-01-12T10:15:30Z").toEpochMilli()
    private val privateRecords = mutableSetOf<File>()
    private lateinit var original: String
    private var started = false

    @Before fun createFixture() {
        assertEquals((if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) "com.menis10tec.w2t.qa.cloud" else "com.menis10tec.w2t.qa"), context.packageName)
        assertTrue(rows().isEmpty())
        assertTrue(source.createNewFile())
        started = true
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff207360.toInt())
            source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally {
            bitmap.recycle()
        }
        assertNull(ExifInterface(source).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        original = hash(source.readBytes())
    }

    private fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun contents(uri: Uri) = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun rows(): Set<Uri> {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaColumns.RELATIVE_PATH}=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(path))
        }
        val columns = arrayOf(BaseColumns._ID, MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.RELATIVE_PATH)
        return requireNotNull(resolver.query(collection, columns, args, null)).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    assertEquals(context.packageName, cursor.getString(1))
                    assertEquals(path, cursor.getString(2))
                    add(ContentUris.withAppendedId(collection, cursor.getLong(0)))
                }
            }
        }
    }

    private fun record(key: String): File {
        require(key.matches(Regex("[a-f0-9]{64}")))
        return File(context.noBackupFilesDir, "w2t-saves/$key.json").also { privateRecords.add(it) }
    }

    private suspend fun save(date: Long?, policy: DuplicatePolicy = DuplicatePolicy.SKIP): SaveResult {
        val keyMaterial = listOf("Downloads/$folder", source.name, original, date.toString())
            .joinToString("") { "${it.length}:$it" }
        record(hash(keyMaterial.toByteArray()))
        val result = MediaSaver.save(context, source, date, null, options.copy(duplicate = policy))
        result.receipt?.let(::record)
        return result
    }

    @Test fun jpegPublicationAndDuplicateReceipt() = runBlocking {
        val result = save(target)
        assertEquals(result.error, "SAVED", result.status)
        assertTrue(result.bytesVerified)
        val uri = requireNotNull(result.uri)
        val token = requireNotNull(result.receipt)
        assertEquals(setOf(uri), rows())
        val bytes = contents(uri)
        val digest = hash(bytes)
        assertNotEquals(original, digest)
        val receipt = JSONObject(record(token).readText())
        assertEquals(uri.toString(), receipt.getString("uri"))
        assertEquals(digest, receipt.getString("digest"))
        assertEquals(original, hash(source.readBytes()))
        assertNull(ExifInterface(source).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))

        val exif = ExifInterface(bytes.inputStream())
        assertEquals("2022:01:12 12:15:30", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals("+02:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        assertEquals("VERIFIED", result.embedded)
        val columns = arrayOf(MediaColumns.DATE_TAKEN, MediaColumns.IS_PENDING, MediaColumns.SIZE, MediaColumns.MIME_TYPE)
        requireNotNull(resolver.query(uri, columns, null, null, null)).use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(1))
            assertEquals(bytes.size.toLong(), it.getLong(2))
            assertEquals("image/jpeg", it.getString(3))
            assertFalse("MediaStore did not expose DATE_TAKEN", it.isNull(0))
            assertEquals(target, it.getLong(0))
        }
        assertEquals("VERIFIED", result.indexed)
        assertEquals("UNVERIFIED", result.gallery)

        val duplicate = save(target)
        assertEquals("SKIPPED", duplicate.status)
        assertTrue(duplicate.bytesVerified)
        assertEquals(uri, duplicate.uri)
        assertNull("A skipped row cannot authorize deletion", duplicate.receipt)
        assertEquals(setOf(uri), rows())
        assertEquals(digest, hash(contents(uri)))
        assertTrue(MediaSaver.deleteOwned(context, uri, token))
        assertFalse(MediaSaver.deleteOwned(context, uri, token))
        assertTrue(rows().isEmpty())
    }

    @Test fun distinctDatesAndChangedBytesCannotBeDeletedByStaleReceipt() = runBlocking {
        val a = save(target)
        val b = save(target + 86_400_000L)
        assertEquals("SAVED", a.status)
        assertEquals("SAVED", b.status)
        val first = requireNotNull(a.uri)
        val second = requireNotNull(b.uri)
        val token = requireNotNull(a.receipt)
        assertNotEquals(first, second)
        assertEquals(setOf(first, second), rows())
        assertNotEquals(hash(contents(first)), hash(contents(second)))
        assertEquals("2022:01:13 12:15:30",
            ExifInterface(contents(second).inputStream()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertFalse(MediaSaver.deleteOwned(context, second, token))
        assertFalse(MediaSaver.deleteOwned(context, first, "0".repeat(64)))
        requireNotNull(resolver.openOutputStream(first, "wt")).use { it.write(source.readBytes()) }
        assertEquals(original, hash(contents(first)))
        assertFalse(MediaSaver.deleteOwned(context, first, token))
        assertEquals("REPLACE_REFUSED", save(target, DuplicatePolicy.SAFE_REPLACE).status)
        assertEquals(setOf(first, second), rows())
        assertEquals(original, hash(contents(first)))
        assertEquals(original, hash(source.readBytes()))
    }

    @Test fun undatedKeepBothPreservesBytesAndIndependentReceipts() = runBlocking {
        val a = save(null)
        val b = save(null, DuplicatePolicy.KEEP_BOTH)
        assertEquals("SAVED", a.status)
        assertEquals("SAVED", b.status)
        val first = requireNotNull(a.uri)
        val second = requireNotNull(b.uri)
        assertNotEquals(first, second)
        assertNotEquals(a.receipt, b.receipt)
        for (result in listOf(a, b)) {
            assertEquals("UNDATED", result.embedded)
            assertEquals("UNDATED", result.indexed)
            assertEquals(original, hash(contents(requireNotNull(result.uri))))
        }
        assertTrue(MediaSaver.deleteOwned(context, first, requireNotNull(a.receipt)))
        assertEquals(setOf(second), rows())
        assertTrue(MediaSaver.deleteOwned(context, second, requireNotNull(b.receipt)))
        assertTrue(rows().isEmpty())
    }

    @After fun removeOnlyFixtureOutputs() {
        if (!started) return
        try {
            // The tampering test intentionally invalidates its receipt. Restrict teardown by UUID path and owner.
            for (uri in rows()) {
                val where = "${MediaColumns.RELATIVE_PATH}=? AND ${MediaColumns.OWNER_PACKAGE_NAME}=?"
                assertEquals(1, resolver.delete(uri, where, arrayOf(path, context.packageName)))
            }
            assertTrue(rows().isEmpty())
        } finally {
            if (source.exists()) assertTrue(source.delete())
            for (file in privateRecords) {
                if (!file.exists()) continue
                assertEquals(path, JSONObject(file.readText()).getString("path"))
                assertTrue(file.delete())
            }
        }
    }
}
