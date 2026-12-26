package w2t.local

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import w2t.chat.Transcript
import w2t.cloud.fullHash
import w2t.archive.receipt
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile
import w2t.save.SaveOptions

/** Isolated synthetic Application and stores. No channel, receiver, shared Downloads or service. */
class Rc2IntegratedSessionTest {
    private val host = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(host.noBackupFilesDir, "sessions-${UUID.randomUUID()}").apply { mkdirs() }
    private val stores = ConcurrentHashMap.newKeySet<String>()
    private val app = object : Application() {
        init { attachBaseContext(host) }
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            host.getSharedPreferences("${root.name}-$name".also { stores.add(it) }, mode)
    }
    private val media = app.getSharedPreferences("media-sync", 0)
    private val store = ViewModelStore()
    private val scopeA = "1".repeat(64)
    private val scopeB = "2".repeat(64)
    private val zone = "Asia/Jerusalem"
    private lateinit var vm: ChatSession

    @Before fun setup() = runBlocking {
        check(host.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        check(media.edit().putBoolean("configured", true).putString("binding", scopeA).commit())
        withContext(Dispatchers.Main) {
            vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[ChatSession::class.java]
        }
        withTimeout(10_000) { while (!vm.libraryLoaded) delay(25) }
        Unit
    }

    @After fun release() = runBlocking {
        withContext(Dispatchers.Main) { store.clear() }
        stores.forEach { host.deleteSharedPreferences(it) }
        root.deleteRecursively()
        Unit
    }

    private fun saveSyntheticChat(): Snapshot {
        val dir = File(root, "staging/${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val body = "12/03/2018, 14:32 - Dana: Family\n" +
            "12/03/2018, 14:33 - Dana: note.txt (file attached)\n" +
            "12/08/2018, 14:33 - דנה: note.txt (file attached)\nקיץ"
        val file = File(dir, "note.txt").apply { writeText("Synthetic only") }
        val transcript = File(dir, "_chat.txt").apply { writeText(body) }
        return vm.library.commitNew(Snapshot(dir, "Family", zone, true, transcript, listOf(file),
            fullHash(transcript), 1_780_000_000_000L, Transcript.parse(body, zone, true),
            paths = listOf(file.name), skipped = emptyList(), digests = listOf(fullHash(file)), importBinding = scopeA))
    }

    @Test fun accountChangeInvalidatesLoadedSearchAnchorGalleryReferencesAndOpenReader() = runBlocking {
        val chat = saveSyntheticChat()
        val record = vm.library.records().single()
        val hit = vm.search.find(listOf(record), "קיץ").hits.getValue(chat.conversationId)
        assertEquals(2, hit.row)
        val before = catalog(app, vm.library, emptyList(), null, true)
        val selected = before.rows.single { it.message == 2 }
        assertEquals(hit.row, selected.referenceIn(chat).itemIn(chat).message)
        assertTrue(vm.library.acceptsTarget(chat, selected.target))
        withContext(Dispatchers.Main) {
            vm.query = "קיץ"
            vm.searchOpen = true
            vm.readConversation(record, hit)
        }
        withTimeout(12_000) { while (vm.current?.conversationId != chat.conversationId) delay(25) }
        assertEquals(hit.row, vm.searchAnchor)
        withContext(Dispatchers.Main) { check(media.edit().putString("binding", scopeB).commit()) }
        withTimeout(10_000) { while (vm.current != null || vm.query.isNotEmpty()) delay(25) }
        assertFalse(vm.searchOpen)
        assertNull(vm.searchAnchor)
        assertEquals(0, vm.search.retainedBytes)
        assertFalse(vm.library.acceptsTarget(chat, selected.target))
        assertTrue(catalog(app, vm.library, emptyList(), null, true).rows.isEmpty())
        assertThrows(StaleMergeException::class.java) { vm.library.openForReading(record) }
        assertEquals("Synthetic only", chat.media.single().readText())
    }

    @Test fun inventoryWithoutExactReadbackCannotCountAsVerifiedCloudSpace() {
        val chat = saveSyntheticChat()
        val file = chat.media.single()
        val digest = fullHash(file)
        val backup = BackupObject(CloudFile("label", file.name, file.length(), digest),
            71L, 0L, "raw", "b".repeat(64))
        fun current() = catalog(app, vm.library, emptyList(), listOf(backup), chatsOnly = true)
        val key = "readback/$scopeA/$digest"
        assertEquals(0L, current().backedBytes ?: 0L)
        assertEquals(0L, current().reclaimableBytes)
        check(media.edit().putString(key, backup.copy(messageId = 72L).receipt()).commit())
        assertEquals(0L, current().backedBytes ?: 0L)
        check(media.edit().putString(key, backup.receipt()).commit())
        assertEquals(file.length(), current().backedBytes)
        assertEquals(2, current().rows.size)
    }

    @Test fun automaticQueueUsesTheSameStableConversationAndCategoryAsExplicitSave() = runBlocking {
        val chat = saveSyntheticChat()
        check(app.getSharedPreferences("chat.import", 0).edit()
            .putBoolean("downloads", true).putBoolean("type", true).putBoolean("combineVisuals", false).commit())
        // Reserve the active slot. Exercise real ChatSession.load -> Exports.start -> queued
        // batch -> advance without launching Android storage or a foreground service.
        val blocker = ExportBatch(emptyList(), null, SaveOptions(), "queue test", source = chat, automatic = true)
        check(Exports.job == null && Exports.active.compareAndSet(null, blocker))
        try {
            val work = withContext(Dispatchers.Main) {
                vm.load(isImport = true) { chat }
                checkNotNull(vm.job)
            }
            withTimeout(15_000) { work.join() }
            assertFalse(vm.error)
            assertNull(vm.current)
            assertEquals(chat.conversationId, vm.imported)
            val batch = withContext(Dispatchers.Main) { checkNotNull(Exports.advance(true)) }
            assertEquals(listOf(chat.messages[1].epochMillis, chat.messages[2].epochMillis), batch.items.map { it.date })
            assertEquals(chat.conversationId, batch.conversationId)
            assertEquals(chat.conversationId, batch.options.conversationId)
            assertFalse(batch.options.combineVisuals)
            assertEquals(listOf("W2T", chat.title, "Photos"), batch.options.segments("image/jpeg"))
            assertEquals(listOf("W2T", chat.title, "Videos"), batch.options.segments("video/mp4"))
            assertEquals(chat.zone, batch.options.zoneId)
        } finally {
            withContext(Dispatchers.Main) { Exports.advance(false) }
        }
    }
}
