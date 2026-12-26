package w2t.local

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class StorageDistributionTest {
    @Test fun ordinaryWebpAppearsInGalleryAndStickerDoesNot() {
        val photo = MediaRow("1", "sky.webp", "", File("sky.webp"), false, 50L, 0)
        val sticker = photo.copy(id = "2", name = "STK-20240102-WA0001.webp")
        val rows = listOf(photo, sticker)
        assertEquals(listOf(photo), rows.filtered("", Group.GALLERY, Location.ALL, Ordering.NEWEST))
        assertEquals(listOf(sticker), rows.filtered("", Group.STICKERS, Location.ALL, Ordering.NEWEST))
    }

    @Test fun allKindsHaveBoundedSegmentsEvenWithOnlyFourColors() {
        val rows = listOf("jpg", "mp4", "mp3", "pdf", "opus", "webp", "gif", "bin").mapIndexed { i, ext ->
            MediaRow("$i", if (ext == "webp") "STK-20240102-WA0001.webp" else "item.$ext", "", File("$i"), true, 50L, 0)
        }
        val palette = (0..3).toList()
        val catalog = MediaCatalog(rows + rows.last(), null)
        assertEquals(400, catalog.localBytes)
        assertEquals(8, catalog.segments(palette).size)
        assertEquals(palette + palette, catalog.segments(palette).map { it.second })
        assertEquals(1f, catalog.segments(palette).map { it.first }.sum(), .001f)
        assertEquals(0, MediaCatalog(emptyList(), null).segments(palette).size)
        for (row in rows) assertEquals(1f to 0, MediaCatalog(listOf(row), null).segments(palette).single())
    }
}
