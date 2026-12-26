package w2t.local

import androidx.compose.runtime.saveable.SaverScope
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class FilesJourneyTest {
    @Test fun rotateWith501SelectedOccurrencesPreservesRevisionAndExactSelection() {
        val prefix = "chat/${UUID.randomUUID()}/${"a".repeat(64)}/"
        val selected = (0..500).mapTo(linkedSetOf()) {
            val digest = "%064x".format(it)
            "$prefix${it % 12}/$it/$digest"
        }
        val scope = object : SaverScope { override fun canBeSaved(value: Any) = true }
        with(FileSelectionMemory().saver) {
            val saved = scope.save(selected)
            assertTrue(saved is String)
            assertEquals(selected, restore(checkNotNull(saved)))
            assertNull(FileSelectionMemory().saver.restore(saved))
            val small = selected.take(3).toSet()
            val next = checkNotNull(scope.save(small))
            assertEquals(small, FileSelectionMemory().saver.restore(next))
            assertNull(restore(saved))
        }
    }

    @Test fun reorderedFilteredAndPagedGridLocatesSameOccurrenceOrNone() {
        val file = java.io.File("photo.jpg")
        val rows = List(600) {
            MediaRow("chat/id/revision/0/$it/key", file.name, "Family", file, false, 600L, it.toLong())
        }
        val selected = rows[535].id
        val ids = setOf(rows[4].id, selected, selected.replace("revision", "new"))
        assertEquals(listOf(rows[535]), rows.takeLast(100).visibleSelection(ids))
        assertEquals(listOf(rows[535], rows[4]), rows.reversed().visibleSelection(ids))
        assertEquals(501, rows.visibleSelection(rows.takeLast(501).mapTo(hashSetOf()) { it.id }).size)
        fun gallery(items: List<MediaRow>) = items.chunked(100).mapIndexed { page, group ->
            FileSection(java.time.LocalDate.ofEpochDay(page.toLong()), group)
        }
        assertEquals(542, gallery(rows).tileIndex(selected, true))
        assertEquals(66, gallery(rows.reversed()).tileIndex(selected, true))
        assertEquals(36, gallery(rows.takeLast(100)).tileIndex(selected, false))
        assertNull(gallery(rows.take(100)).tileIndex(selected, true))
        assertNull(gallery(rows).tileIndex(selected.replace("revision", "new"), true))
    }
}
