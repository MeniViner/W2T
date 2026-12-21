package w2t.drive

import com.drdisagree.teledrive.domain.repository.OfflineStorage.Result
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineStorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "drive")
    private val stage get() = File(temp.root, "drive-stage")
    private val store get() = DriveStore(root)
    private fun original(parent: String? = null) = store.add(parent,
        listOf(DriveInput("note.txt", 4) { "safe".byteInputStream() })).last()
    private fun duplicate(body: String = "safe"): File {
        val directory = stage.resolve(UUID.randomUUID().toString())
        check(directory.mkdirs())
        return directory.resolve("note.txt").apply { writeText(body) }
    }

    @Test fun folderPinFollowsTreeAndDoesNotRewriteChildPin() {
        val parent = store.create(null, "Notes").single()
        assertEquals(Result.PINNED, store.pin(setOf(parent.id), true))
        val child = original(parent.id)
        assertFalse(child.pinned)
        assertTrue(withInheritedPins(available(store.read())).single { it.id == child.id }.pinned)
        assertEquals(Result.INHERITED, store.pin(setOf(child.id), false))
        store.transfer(setOf(child.id), null, false)
        assertFalse(withInheritedPins(available(store.read())).single { it.id == child.id }.pinned)
        store.pin(setOf(child.id), true)
        store.transfer(setOf(child.id), parent.id, false)
        store.pin(setOf(parent.id), false)
        assertTrue(store.read().single { it.id == child.id }.pinned)
        assertEquals("safe", store.payload(child).readText())
    }

    @Test fun missingChildRejectsEntirePinRequest() {
        val parent = store.create(null, "Folder").single()
        val child = original(parent.id)
        val valid = original()
        val file = store.payload(child)
        Files.move(file.toPath(), temp.root.resolve("unmounted").toPath())
        assertEquals(Result.MISSING, store.pin(setOf(parent.id, valid.id), true))
        assertTrue(store.read().none { it.pinned })
    }

    @Test fun cleanupOnlyRemovesReviewedByteIdenticalInactiveCache() {
        val node = original()
        val candidate = duplicate()
        val wrong = duplicate("same")
        val cache = StageCache(stage)
        cache.beforeImport()
        val active = duplicate()
        val plan = store.inspectCache(cache, node.id)
        assertEquals(4L, plan.bytes)
        assertTrue(candidate.exists())
        assertEquals(4L, store.clearCache(cache, plan))
        assertFalse(candidate.exists())
        assertTrue(wrong.isFile && active.isFile)
        assertEquals("safe", store.payload(node).readText())
    }

    @Test fun changingCacheAfterReviewNeverDeletesNewData() {
        val node = original()
        val candidate = duplicate()
        val cache = StageCache(stage)
        val plan = store.inspectCache(cache, node.id)
        candidate.writeText("edit")
        assertEquals(0L, store.clearCache(cache, plan))
        assertEquals("edit", candidate.readText())
        assertEquals("safe", store.payload(node).readText())
    }

    @Test fun recheckPinsAndIndependentReferencesBeforeCleanup() {
        val folder = store.create(null, "folder").single()
        val node = original(folder.id)
        val candidate = duplicate()
        val cache = StageCache(stage)
        val plan = store.inspectCache(cache, node.id)
        store.pin(setOf(folder.id), true)
        assertTrue(store.inspectCache(cache, node.id).isProtected)
        assertThrows(IllegalStateException::class.java) { store.clearCache(cache, plan) }
        store.pin(setOf(folder.id), false)
        val copy = store.transfer(setOf(node.id), null, true).last()
        store.trash(setOf(copy.id))
        assertTrue(store.inspectCache(cache, node.id).isProtected)
        assertThrows(IllegalStateException::class.java) { store.clearCache(cache, plan) }
        assertTrue(candidate.exists())
        assertEquals("safe", store.payload(node).readText())
    }

    @Test fun symlinkToUnrelatedDataIsIneligible() {
        val node = original()
        val outside = temp.newFolder()
        val data = outside.resolve("note.txt").apply { writeText("safe") }
        stage.mkdirs()
        Files.createSymbolicLink(stage.resolve(UUID.randomUUID().toString()).toPath(), outside.toPath())
        assertEquals(0L, store.inspectCache(StageCache(stage), node.id).bytes)
        assertTrue(data.isFile)
    }
}
