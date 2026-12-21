package w2t.local

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.*

class MediaCatalogTest {
    private val photo = BackupObject(CloudFile("a","pic.jpg",150,"a"),23,10,"raw")
    private val voice = BackupObject(CloudFile("b","",250,"b"),24,13,"media")
    private val rows = listOf(
        MediaRow("1","pic.jpg","Dana",File("1"),true,150,13,photo),
        MediaRow("2","other.jpg","Dan",File("2"),true,150,14,photo),
        MediaRow("3","A.opus","Test",File("3"),false,250,16,voice),
        MediaRow("4","file.pdf","Test",File("4"),true,400,18)
    )
    @Test fun totalsIgnoreDuplicateReferencesAndNeverInventCloudState() {
        val data = MediaCatalog(rows,listOf(photo,voice,photo))
        assertEquals(400L,data.backedBytes)
        assertEquals(700L,data.localBytes)
        assertNull(MediaCatalog(rows,null).backedBytes)
    }
    @Test fun combinedSearchSortingAndFilters() {
        assertEquals(listOf("2","1"),rows.filtered("DAN",Group.PICTURES,Location.BACKED,Ordering.NEWEST).map { it.id })
        assertEquals("3",rows.filtered("",Group.AUDIO,Location.SECURE,Ordering.NAME).single().id)
        assertEquals("4",rows.filtered("",Group.ALL,Location.LOCAL,Ordering.LARGEST).single().id)
        assertEquals("4",rows.filtered("",Group.ALL,Location.ALL,Ordering.LARGEST).first().id)
        assertTrue(rows.filtered("file",Group.VIDEOS,Location.ALL,Ordering.NAME).isEmpty())
    }
}
