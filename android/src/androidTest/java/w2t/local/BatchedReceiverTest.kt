package w2t.local

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.ResultReceiver
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.cloud.fullHash
import w2t.save.ArchiveMediaPreparer
import w2t.save.MetadataOutcome
import w2t.save.PrepareRequest
import w2t.save.TimestampPrecision

@RunWith(AndroidJUnit4::class)
class BatchedReceiverTest {
    @Test fun delayedExternalReaderGetsExactly100ThenOneAfterExplicitContinuation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val receiver = InstrumentationRegistry.getInstrumentation().context.packageName
        check(receiver == app.packageName + ".test" && app.packageName.startsWith("com.menis10tec.w2t.qa"))
        val root = File(app.noBackupFilesDir, "library/batch-${UUID.randomUUID()}").apply { check(mkdirs()) }
        try {
            val context = object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = root
            }
            val source = File(root, "library/photo.jpg").apply {
                check(parentFile!!.mkdirs())
                val bitmap = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xff006482.toInt())
                outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 91, it)) }
                bitmap.recycle()
            }
            val original = fullHash(source)
            val dates = listOf("2018:03:12 14:32:00", "2018:08:18 17:12:00")
            val offsets = listOf("+02:00", "+03:00")
            val preparer = ArchiveMediaPreparer(context)
            val files = listOf("2018-03-12T12:32:00Z", "2018-08-18T14:12:00Z").mapIndexed { i, instant ->
                val request = PrepareRequest(source, source.name, "image/jpeg", original,
                    Instant.parse(instant).toEpochMilli(), TimestampPrecision.MINUTE, "Asia/Jerusalem",
                    occurrenceKey = "message-$i")
                val prepared = preparer.prepare(request)
                assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
                assertEquals(prepared.sha256, fullHash(prepared.file))
                assertEquals(prepared.file, preparer.prepare(request.copy(occurrenceKey = "repeat-$i")).file)
                val reopened = ExifInterface(prepared.file)
                assertEquals(dates[i], reopened.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                assertEquals(offsets[i], reopened.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
                prepared.file
            }
            assertNotEquals(fullHash(files.first()), fullHash(files.last()))
            val plan = SharePlan(List(101) { ShareRef("family", "revision", it, it, files[it % 2].length()) })
            val checkpoint = File(root, "cursor")
            ActivityScenario.launch(WorkspaceActivity::class.java).use { scenario ->
                suspend fun deliver(batch: SharePlan) {
                    val leases = ShareLeases(app)
                    try {
                        batch.prepare(app.cacheDir.usableSpace, {}) { ref ->
                            val file = files[ref.slot % 2]
                            leases.add(file, "Photo-${ref.slot}.jpg", fullHash(file))
                        }
                        val done = CountDownLatch(1)
                        var result: Bundle? = null
                        val reply = object : ResultReceiver(null) {
                            override fun onReceiveResult(code: Int, data: Bundle?) {
                                result = data
                                done.countDown()
                            }
                        }
                        val intent = leases.intent().setClassName(receiver, "w2t.local.DelayedShareReceiver")
                            .putExtra("batchCount", batch.batch.size).putExtra("result", reply)
                        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
                        assertEquals(if (batch.hasNext) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND, intent.action)
                        java.io.DataOutputStream(checkpoint.outputStream()).use { batch.copy(offered = true).write(it) }
                        scenario.onActivity { it.startActivity(intent) }
                        assertTrue(done.await(60, TimeUnit.SECONDS))
                        val observed = requireNotNull(result)
                        assertNull(observed.getString("error"))
                        batch.batch.forEachIndexed { i, ref ->
                            val file = files[ref.slot % 2]
                            assertEquals("Photo-${ref.slot}.jpg", observed.getString("name$i"))
                            assertEquals("image/jpeg", observed.getString("type$i"))
                            assertEquals(dates[ref.slot % 2], observed.getString("date$i"))
                            assertEquals(offsets[ref.slot % 2], observed.getString("offset$i"))
                            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(file.readBytes()),
                                observed.getByteArray("sha$i"))
                        }
                    } finally {
                        leases.discardUnsent()
                    }
                }
                assertEquals(100, plan.batch.size)
                deliver(plan)
                val restored = java.io.DataInputStream(checkpoint.inputStream()).use { SharePlan.read(it) }
                assertTrue(restored.offered)
                assertEquals(0, restored.start)
                val last = restored.next()
                assertEquals(listOf(100), last.batch.map { it.slot })
                deliver(last)
                assertEquals(original, fullHash(source))
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
