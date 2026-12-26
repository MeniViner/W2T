package w2t.local

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.chat.Transcript
import w2t.archive.receipt
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile
import w2t.cloud.fullHash

@RunWith(AndroidJUnit4::class)
class OfflineAvailabilityInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(app.noBackupFilesDir, "offline-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val stores = mutableSetOf<String>()
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$name".also { stores += it }, mode)
    }
    private val prefs = context.getSharedPreferences("media-sync", 0)
    private val scope = "a".repeat(64)
    private val other = "b".repeat(64)
    private fun library() = Library(context)

    @After fun release() {
        stores.forEach { app.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }

    private fun create(media: Boolean): Snapshot {
        val dir = File(root, "staging/${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val content = "12/03/2018, 14:32 - Dana: family memory" +
            if (media) "\n12/03/2018, 14:33 - Dana: photo.jpg (file attached)" else ""
        val txt = File(dir, "_chat.txt").apply { writeText(content) }
        val photos = if (media) listOf(File(dir, "photo.jpg").apply { writeText("synthetic") }) else emptyList()
        return library().commitNew(Snapshot(dir, "Family", "Asia/Jerusalem", true, txt, photos, fullHash(txt),
            1_500_000_000_000L, Transcript.parse(content, "Asia/Jerusalem", true),
            paths = photos.map { it.name }, skipped = emptyList(), digests = photos.map(::fullHash),
            importBinding = prefs.getString("binding", null).orEmpty()))
    }

    private fun connect(account: String) {
        assertTrue(library().activateArchive(account, false, prefs.edit().putString("binding", account)) { true })
    }

    @Test fun unboundImportsSurviveRestartOnlyKnownAccountCanAutomaticallyClaimThem() {
        check(prefs.edit().putBoolean("configured", true).putString("signed-out-scope", scope).commit())
        val text = create(false)
        val photo = create(true)
        assertEquals(2, library().records().size)
        assertFalse(library().captureForArchive(text.conversationId, text.hash)!!.recordText.contains("proposedScope"))
        connect(other)
        assertTrue(library().records().isEmpty())
        assertEquals(2, library().unassignedImports(other).size)
        assertFalse(library().adoptImport(text.conversationId, scope))
        assertFalse(prefs.all.keys.any { it.startsWith("pending/$other/") })
        assertTrue(library().adoptImport(text.conversationId, other))
        assertFalse(library().adoptImport(text.conversationId, other))
        assertTrue(prefs.contains("pending/$other/${text.conversationId}"))
        connect(scope)
        assertEquals(photo.conversationId, library().records().single().conversationId)
        assertTrue(prefs.contains("pending/$scope/${photo.conversationId}"))
        assertFalse(prefs.contains("pending/$scope/${text.conversationId}"))
        assertTrue(library().unassignedImports(scope).isEmpty())
    }

    @Test fun coldPinCancellationFailedVerificationAndResumedPinProtectTheCorrectBytes() = runBlocking {
        connect(scope)
        val chat = create(true)
        val id = chat.conversationId
        val file = chat.media.single()
        val digest = fullHash(file)
        val backup = BackupObject(CloudFile("label", file.name, file.length(), digest), 2, 0, "raw", "b".repeat(64))
        val library = library()
        check(library.publishVerified(id, chat.hash, scope, library.currentPublicationRevision(id)!!,
            "d".repeat(64)) { true }.committed)
        fun row() = catalog(context, library(), emptyList(), listOf(backup), true).rows.single()
        assertEquals(0L, row().reclaimableBytes)
        check(prefs.edit().putString("readback/$scope/$digest", backup.copy(messageId = 3).receipt()).commit())
        assertEquals(0L, row().reclaimableBytes)
        check(prefs.edit().putString("readback/$scope/$digest", backup.receipt()).commit())
        val approved = row()
        assertEquals(file.length(), approved.reclaimableBytes)
        library.acquireReader(id).use {
            assertEquals(0L, row().reclaimableBytes)
            assertFalse(library.evictVerified(approved))
        }
        assertTrue(library.evictVerified(approved))
        assertFalse(file.exists())
        assertTrue(runCatching { library.pinOffline(id) { _, _ -> throw CancellationException() } }
            .exceptionOrNull() is CancellationException)
        val interrupted = library().pinStatus(id)
        assertFalse(interrupted.active)
        assertTrue(interrupted.incomplete)
        assertTrue(interrupted.neededBytes > 0L)
        val fetched = File(context.cacheDir, "remote").apply { writeText("broken") }
        assertFalse(library().pinOffline(id) { _, _ -> fetched })
        assertFalse(file.exists())
        fetched.writeText("synthetic")
        assertTrue(library().pinOffline(id) { _, _ -> fetched })
        assertEquals(1, library().pinStatus(id).done)
        context.cacheDir.deleteRecursively()
        assertEquals(digest, fullHash(file))
        assertEquals(0L, row().reclaimableBytes)
        assertTrue(library().unpinOffline(id))
        // An orphaned UUID left by a killed process is resumable, not a permanent eviction veto.
        prefs.edit().putString("pinning/$id", UUID.randomUUID().toString()).commit()
        assertTrue(library().pinStatus(id).incomplete)
        assertEquals(file.length(), row().reclaimableBytes)
        assertTrue(library().unpinOffline(id))
        assertFalse(library().pinStatus(id).incomplete)
        assertEquals(digest, fullHash(file))
    }
}
