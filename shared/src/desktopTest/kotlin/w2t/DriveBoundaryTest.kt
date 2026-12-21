package w2t

import com.drdisagree.teledrive.domain.model.DriveBoundary
import org.junit.Assert.*
import org.junit.Test

class DriveBoundaryTest {
    @Test fun matchingTitleNeverAuthorizesAdoption() {
        for (description in listOf("", "W2T", "#teledrive-storage", "#w2t-v1-storage\n#teledrive-storage", "#w2t-v1-storage-copy")) {
            assertFalse(DriveBoundary.marked(description))
        }
    }

    @Test fun exactMarkerIsRecognized() {
        assertTrue(DriveBoundary.marked("#w2t-v1-storage"))
    }

    @Test fun localModeRejectsEvenMarkedWrites() {
        assertThrows(IllegalStateException::class.java) { DriveBoundary.requireTransport() }
    }
}
