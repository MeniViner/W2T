package w2t.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.drive.DocumentThumbnail

@RunWith(AndroidJUnit4::class)
class DocumentThumbnailInstrumentedTest {
    @Test fun portraitRotationAndBudgetArePreservedWithoutMutatingTheSource() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        val source = File.createTempFile("family-", ".jpg", app.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(960, 480, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff329287.toInt())
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            bitmap.recycle()
            ExifInterface(source).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val digest = fullHash(source)
            val preview = checkNotNull(DocumentThumbnail.prepare(source))
            assertEquals(160, preview.width)
            assertEquals(320, preview.height)
            assertTrue(preview.jpeg.size in 1..DocumentThumbnail.MAX_BYTES)
            BitmapFactory.decodeByteArray(preview.jpeg, 0, preview.jpeg.size).apply {
                assertEquals(preview.width, width)
                assertEquals(preview.height, height)
                recycle()
            }
            assertEquals(OccurrenceDetails(480, 960), OccurrenceDetails.read(source))
            assertEquals(digest, fullHash(source))
            source.writeBytes(byteArrayOf(1, 2, 3))
            assertNull(DocumentThumbnail.prepare(source))
        } finally {
            source.delete()
        }
    }
}
