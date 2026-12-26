package w2t.local

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.fullHash

class RetentionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun readerLeasesAreCountedAndIdempotent() {
        val first = ReadLeases.acquire("family")
        val second = ReadLeases.acquire("family")
        first.close()
        first.close()
        assertTrue(ReadLeases.held("family"))
        second.close()
        assertFalse(ReadLeases.held("family"))
    }

    @Test fun copyRequiresHeadroomAndCannotClobberAnExistingOriginal() {
        assertFalse(canStore(20_000_000L, 19_000_000L))
        assertTrue(canStore(20_000_000L, 1L))
        val source = folder.newFile().apply { writeText("original") }
        val target = File(folder.root, "pin")
        val sha = fullHash(source)
        assertFalse(copyDurably(source, target, listOf("f".repeat(64))))
        assertFalse(target.exists())
        assertTrue(copyDurably(source, target, listOf(sha)))
        source.writeText("different")
        assertFalse(copyDurably(source, target, listOf(fullHash(source))))
        assertEquals("original", target.readText())
    }

    @Test fun trashMetadataPreservesScopeIndependentTimeAndRetention() {
        val move = TrashChange("a".repeat(64), 1780000000000L, true, true)
        assertEquals(move, TrashChange.decode(move.encode()))
        assertEquals(1782592000000L, trashDeadline(move.at))
        assertEquals(Long.MAX_VALUE, trashDeadline(Long.MAX_VALUE))
    }
}
