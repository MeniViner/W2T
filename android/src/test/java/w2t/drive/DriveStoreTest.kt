package w2t.drive

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DriveStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "drive")
    private val store get() = DriveStore(root)
    private fun input(name: String, text: String = "שלום") =
        DriveInput(name, text.toByteArray().size.toLong()) { text.byteInputStream() }

    @Test fun restartAndRenameKeepBytesAndFavorites() {
        val folder = store.create(null, "Books").single()
        val file = store.add(folder.id, listOf(input("מסמך.txt"))).last()
        store.rename(file.id, "Note.txt")
        store.favorite(setOf(file.id), true)
        val reloaded = store.read().single { it.favorite }
        assertEquals(file.id, reloaded.id)
        assertEquals("Note.txt", reloaded.name)
        assertEquals("שלום", store.payload(reloaded).readText())
    }

    @Test fun rejectedNamesAndDuplicateRenamesNeverReplaceFiles() {
        for (name in listOf("../bad", "a/b", ".", "..", "", "bad\\path", "A".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { store.create(null, name) }
        }
        val result = store.add(null, listOf(input("a.txt","one"), input("A.txt","two")))
        assertEquals(2, result.map { it.name.lowercase() }.distinct().size)
        assertThrows(IllegalArgumentException::class.java) { store.rename(result.last().id, "a.TXT") }
        assertEquals(listOf("one", "two"), store.read().map { store.payload(it).readText() })
    }

    @Test fun trashHidesWholeTreeAndRestoreKeepsNewItemsAndIndependentCopies() {
        val folder = store.create(null, "Work").single()
        store.add(folder.id, listOf(input("note.txt")))
        val copy = store.transfer(setOf(folder.id), null, copy = true)
        assertEquals(4, copy.size)
        val hidden = store.trash(setOf(folder.id))
        assertEquals(2, available(hidden).size)
        store.create(null, "Work")
        val restored = store.restore(setOf(folder.id))
        assertEquals(5, available(restored).size)
        assertEquals(3, restored.filter { it.parent == null }.map { it.name }.distinct().size)
        assertEquals(listOf("שלום","שלום"), restored.filter { it.blob != null }.map { store.payload(it).readText() })
    }

    @Test fun movesAreAtomicAndRejectCycles() {
        val a = store.create(null, "A").single()
        val b = store.create(a.id, "B").last()
        val c = store.create(null, "C").last()
        val prev = store.read()
        assertThrows(IllegalArgumentException::class.java) { store.transfer(setOf(a.id,c.id), b.id, false) }
        assertEquals(prev, store.read())
        assertEquals(b.id, store.transfer(setOf(c.id), b.id, false).last().parent)
    }

    @Test fun partialBatchAndCancelledStreamsLeaveNoNewFiles() {
        val first = store.add(null, listOf(input("kept.txt")))
        assertThrows(IOException::class.java) {
            store.add(null, listOf(input("first.txt"), DriveInput("bad.txt", null) { throw IOException() }))
        }
        assertThrows(CancellationException::class.java) {
            store.add(null, listOf(input("cancel.txt"))) { throw CancellationException() }
        }
        assertEquals(first, store.read())
        assertEquals(1, File(root,"payloads").walk().count { it.isFile })
    }

    @Test fun legacyImportIsIdempotentAndEditingDoesNotChangeOtherCopies() {
        val disk = store
        val key = java.util.UUID.randomUUID().toString()
        disk.addLegacyNote(key, input("Original.md", "first"))
        disk.addLegacyNote(key, input("Original.md", "second"))
        assertEquals(1, disk.read().size)
        assertEquals(1L, disk.changes.value)
        val copy = disk.transfer(setOf(key), null, copy = true).last()
        val updated = disk.saveNote(key, null, input("Edited.md", "third"))
        assertEquals(key, updated.id)
        assertEquals("third", store.payload(updated).readText())
        assertEquals("first", store.payload(copy).readText())
        assertEquals(3L, disk.changes.value)
    }

    @Test fun trashPurgeProtectsSharedPayloadAndLiveSelection() {
        val folder = store.create(null, "folder").single()
        val child = store.add(folder.id, listOf(input("image.txt"))).last()
        val outside = store.transfer(setOf(child.id), null, copy = true).last()
        val payload = store.payload(outside)
        store.trash(setOf(folder.id))
        assertEquals(2, store.purge(setOf(folder.id, outside.id)))
        assertEquals(outside, store.read().single())
        assertEquals("שלום", payload.readText())
        store.trash(setOf(outside.id))
        store.purge(setOf(outside.id))
        assertFalse(payload.exists())
        assertTrue(store.read().isEmpty())
    }

    @Test fun failedEditPreservesPreviousPayloadAndFlags() {
        val note = store.saveNote(null, null, input("A.md", "original"))
        store.updateFlags(setOf(note.id)) { it.copy(hidden = true, archived = true, pinned = true) }
        assertThrows(IOException::class.java) {
            store.saveNote(note.id, null, DriveInput("B.md", 90) { "short".byteInputStream() })
        }
        val only = store.read().single()
        assertTrue(only.archived && only.hidden && only.pinned)
        assertEquals("original", store.payload(only).readText())
    }
}
