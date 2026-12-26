package w2t.local

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile

class ReclamationRegressionTest {
    @Test fun remoteListingAloneDoesNotAuthorizeReclamation() {
        val digest = "a".repeat(64)
        val item = BackupObject(CloudFile(digest, "movie.mp4", 70_000_000L, digest), 42L, 0L, "raw")
        val row = MediaRow("family", "movie.mp4", "Family", File("movie.mp4"),
            local = true, bytes = item.file.bytes, date = 0L, backup = item)
        assertEquals(0L, MediaCatalog(listOf(row), listOf(item)).reclaimableBytes)
    }
}
