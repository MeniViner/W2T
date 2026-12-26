package w2t.save

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class OutputPolicyTest {
    @Test fun savedConversationsUseStableCategoryFoldersAndKeepCollisionsSeparate() {
        val first = availableConversationName("Family", emptyList())
        val second = availableConversationName("family", listOf(first))
        assertEquals("family (2)", second)
        assertEquals("Family (3)", availableConversationName("Family", listOf(first, second)))
        val combined = SaveOptions(folder = first, groupByType = true, conversationId = "family")
        val separate = combined.copy(combineVisuals = false)
        assertEquals(listOf("W2T", "Family", "Media"), combined.segments("image/jpeg"))
        assertEquals(combined.segments("image/jpeg"), combined.segments("video/mp4"))
        assertEquals("Photos", separate.segments("image/jpeg").last())
        assertEquals("Videos", separate.segments("video/mp4").last())
        assertEquals("Audio", separate.segments("audio/mpeg").last())
        assertEquals("Voice notes", separate.segments("audio/opus").last())
        assertEquals("GIFs", separate.segments("image/gif").last())
        assertEquals("Stickers", separate.segments("image/webp").last())
        assertEquals("Documents", separate.segments("application/pdf").last())
    }

    @Test fun senderAndTypeAreLanguageStable() {
        val options = SaveOptions(sender = "משפחה / חברים: 2026", groupBySender = true, groupByType = true)
        val expected = listOf("W2T", "משפחה _ חברים_ 2026", "Media")
        assertEquals(expected, options.segments("image/jpeg"))
        assertEquals(expected, options.segments("video/mp4"))
        assertEquals("Stickers", options.segments("image/webp").last())
        assertEquals("Voice notes", options.segments("audio/ogg").last())
        assertEquals("Documents", options.segments("application/pdf").last())
    }

    @Test fun noTraversalAndTimestampIsASingleSegment() {
        val options = SaveOptions(folder = "..", sender = "../..", timestampFolder = "/a/b", groupBySender = true)
        assertTrue(options.segments("image/jpeg").all { it !in listOf("", ".", "..") && '/' !in it })
        assertEquals(listOf("W2T"), SaveOptions().segments("text/plain"))
    }

    @Test fun namesKeepTheirExtensions() {
        assertEquals("a.b-1.png", collisionName("a.b.png","1"))
        assertEquals("README-2", collisionName("README","2"))
    }

    @Test fun dateToleranceCannotTurnMissingDatesIntoSuccess() {
        val target = Instant.ofEpochSecond(1000)
        assertFalse(MediaTimestamps.close(null, null))
        assertFalse(MediaTimestamps.close(null, target))
        assertTrue(MediaTimestamps.close(target.plusSeconds(2), target))
        assertFalse(MediaTimestamps.close(target.plusMillis(2001), target))
    }

    @Test fun receiptDistinguishesIndependentMessageDates() {
        val first = receiptKey("root", "a.jpg", "hash", 1)
        assertNotEquals(first, receiptKey("root", "a.jpg", "hash", 2))
        assertNotEquals(first, receiptKey("root", "a.jpg", "different", 1))
        assertNotEquals(first, receiptKey("root/other", "a.jpg", "hash", 1))
        assertEquals(first, receiptKey("root", "a.jpg", "hash", 1))
    }
}

class OutputIdentityTest {
    private val saved = OutputIdentity("content://media/item", "Download/W2T/", "trip.jpg", "qa", 4, "v1")

    @Test fun deletionRequiresTheSameOwnedObject() {
        assertTrue(saved.authorizes(saved, "qa", "a", "a"))
        assertFalse(saved.authorizes(null, "qa", "a", "a"))
        assertFalse(saved.authorizes(saved, "foreign", "a", "a"))
        assertFalse(saved.authorizes(saved, "qa", "a", "b"))
        assertFalse(saved.authorizes(saved, "qa", "", ""))
    }

    @Test fun receiptIsInvalidAfterRenameMoveOrReindex() {
        for (other in listOf(saved.copy(name="b"), saved.copy(uri="another"), saved.copy(path="Download/"),
            saved.copy(owner="foreign"), saved.copy(generation=5), saved.copy(version="v2"))) {
            assertFalse(saved.authorizes(other, "qa", "hash", "hash"))
        }
    }
}
