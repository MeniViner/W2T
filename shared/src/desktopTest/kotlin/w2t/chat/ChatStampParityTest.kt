package w2t.chat

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ChatStampParityTest {
    @Test fun pinnedTranscriptWithIndependentCopies() {
        val fixture = sequenceOf(File(".."), File(".")).map { File(it, "scripts/synthetic.txt") }.first { it.exists() }
        val rows = Transcript.parse(fixture.readText(),"Asia/Jerusalem",true)
        assertEquals(30,rows.size)
        assertEquals(2,rows.count { it.text == "repeat" })
        val links = Transcript.match(rows,listOf("W2T-photo.png"))
        assertEquals(setOf(2),links.missing)
        // Deliberate extension of the pinned reference, as specified in Stage 5 case 2.
        assertEquals(mapOf(0 to 0,24 to 0),links.linked)
        assertEquals(listOf(1743281280000L,1743282000000L),links.linked.keys.sorted().map { rows[it].epochMillis })
    }
}
