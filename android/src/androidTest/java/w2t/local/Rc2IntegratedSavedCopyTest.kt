package w2t.local

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.fullHash
import w2t.save.MediaSaver
import w2t.save.SaveOptions
import w2t.save.SaveResult
import w2t.save.receiptKey

/** Saving an untagged source and later its already-corrected bytes must reuse the same owned output. */
@SdkSuppress(minSdkVersion = 30)
class Rc2IntegratedSavedCopyTest {
    @Test fun preparedBytesCannotCreateASecondCopyOfAnExistingAutomaticSave() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        val id = "rc2-${UUID.randomUUID()}"
        val dir = File(app.cacheDir, id).apply { check(mkdirs()) }
        val source = File(dir, "original.jpg")
        val corrected = File(dir, "corrected.jpg")
        val date = Instant.parse("2018-03-12T12:32:00Z").toEpochMilli()
        val options = SaveOptions(folder = id, groupByType = true, zoneId = "Asia/Jerusalem",
            conversationId = id, displayName = "family.jpg")
        val created = mutableListOf<SaveResult>()
        val keys = mutableSetOf<String>()
        suspend fun save(file: File): SaveResult {
            keys.add(receiptKey("Downloads/W2T/$id/Media", "family.jpg", fullHash(file), date))
            return MediaSaver.save(app, file, date, null, options).also {
                if (it.status == "SAVED") created.add(it)
                assertTrue(it.error, it.bytesVerified)
            }
        }
        try {
            val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(android.graphics.Color.GREEN)
                source.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            } finally { image.recycle() }
            val first = save(source)
            assertEquals("SAVED", first.status)
            assertEquals("VERIFIED", first.embedded)
            checkNotNull(app.contentResolver.openInputStream(checkNotNull(first.uri))).use { input ->
                corrected.outputStream().use { input.copyTo(it) }
            }
            assertNotEquals(fullHash(source), fullHash(corrected))
            val repeated = save(corrected)
            assertEquals("SKIPPED", repeated.status)
            assertEquals(first.uri, repeated.uri)
        } finally {
            try {
                for (row in created) check(MediaSaver.deleteOwned(app, checkNotNull(row.uri), checkNotNull(row.receipt)))
                keys.forEach { File(app.noBackupFilesDir, "w2t-saves/$it.json").delete() }
            } finally {
                app.getSharedPreferences("saved-conversation-folders", 0).edit().remove(id).commit()
                dir.deleteRecursively()
            }
        }
    }
}
