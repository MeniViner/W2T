package w2t.local

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.cloud.fullHash

/** Exercise actual provider leases without delivering any URI outside the QA sandbox. */
@RunWith(AndroidJUnit4::class)
class ShareLeaseFailureTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(app.noBackupFilesDir, "library/lease-${UUID.randomUUID()}").apply {
        check(app.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(mkdirs())
    }
    private val source = File(root, "sample.txt").apply { writeText("synthetic") }
    private val leases = ShareLeases(app)

    @After fun teardown() = runBlocking {
        leases.discardUnsent()
        root.deleteRecursively()
        Unit
    }

    @Test fun expiredGrantRefusesNewReadsWhileAnExistingDescriptorCanFinish() = runBlocking {
        leases.add(source, source.name, fullHash(source))
        val uri = checkNotNull(leases.intent().clipData?.getItemAt(0)?.uri)
        val id = UUID.fromString(uri.pathSegments[1]).toString()
        val lease = File(app.cacheDir, "w2t-share/$id")
        assertTrue(lease.isDirectory)
        val resolver = app.contentResolver
        assertTrue(runCatching { resolver.openFileDescriptor(uri, "rw")?.close() }.isFailure)
        checkNotNull(resolver.openInputStream(uri)).use { open ->
            check(lease.setLastModified(System.currentTimeMillis() - SHARE_TTL - 60_000))
            assertTrue(runCatching { resolver.openInputStream(uri)?.close() }.isFailure)
            leases.discardUnsent()
            assertFalse(lease.exists())
            assertArrayEquals(source.readBytes(), open.readBytes())
        }
        assertTrue(source.exists())
    }

    @Test fun evictionDuringPreparationDoesNotOfferAPartialBatch() = runBlocking {
        leases.add(source, source.name, fullHash(source))
        leases.add(source, "another.txt", fullHash(source))
        val intent = leases.intent()
        val uri = checkNotNull(intent.clipData?.getItemAt(0)?.uri)
        val directory = File(app.cacheDir, "w2t-share/${UUID.fromString(uri.pathSegments[1])}")
        check(File(directory, source.name).delete())
        val observer = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) = fail("A partial batch reached the chooser")
        }
        val result = runCatching { leases.launch(observer, intent) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        leases.discardUnsent()
        assertFalse(directory.exists())
        assertTrue(source.isFile)
    }

    @Test fun failedChooserLeavesNoUsableUrisAndDoesNotTouchTheOriginal() = runBlocking {
        val digest = fullHash(source)
        leases.add(source, "copy.txt", digest)
        val intent = leases.intent()
        val uri = checkNotNull(intent.clipData?.getItemAt(0)?.uri)
        val missingReceiver = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                assertEquals(Intent.ACTION_CHOOSER, intent.action)
                throw ActivityNotFoundException()
            }
        }
        val error = runCatching { leases.launch(missingReceiver, intent) }.exceptionOrNull()
        assertTrue(error is ActivityNotFoundException)
        leases.discardUnsent()
        assertTrue(runCatching { app.contentResolver.openInputStream(uri)?.close() }.isFailure)
        assertEquals(digest, fullHash(source))
    }
}
