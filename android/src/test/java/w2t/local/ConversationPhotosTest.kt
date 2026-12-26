package w2t.local

import com.drdisagree.teledrive.core.telegram.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationPhotosTest {
    @get:Rule val temp = TemporaryFolder()
    private fun conversation(id: String) = temp.newFolder(id).apply {
        File(this, "record.json").writeText("""{"title":"Dana"}""")
        File(this, "profile.jpg").writeBytes(byteArrayOf(9))
    }

    private class Directory(private val cards: Map<Long, Contact?>) : ContactDirectory {
        val operations = mutableListOf<String>()
        override suspend fun search(query: String): List<Long> {
            operations += "find/$query"
            return cards.keys.toList()
        }
        override suspend fun contact(id: Long): Contact? {
            operations += "contact/$id"
            return cards[id]
        }
    }

    @Test fun noAutomaticAssociationAndDuplicatesNeedExplicitApproval() = runBlocking {
        val root = conversation("one")
        conversation("two")
        val choices = ApprovedPhotos(temp.root.canonicalFile, 1, { true })
        val contacts = Directory(mapOf(
            1L to Contact("Dana", "self", "") { error("self photo requested") },
            2L to Contact("Dana", "friend", "") { byteArrayOf(1) },
            3L to Contact("Dana", "other", "") { byteArrayOf(2) },
            4L to Contact("Dana Family", "othername", "") { error("inexact match") },
            5L to null
        ))
        val result = PhotoLookup(1, { true }, contacts).find("dana") as PhotoResult.Options
        assertEquals(listOf("@friend", "@other"), result.photos.map { it.identity })
        assertEquals(listOf("find/dana", "contact/2", "contact/3", "contact/4", "contact/5"), contacts.operations)
        assertNull(choices.read("one"))
        assertNull(choices.read("two"))
        choices.choose("one", result.photos[1].bytes)
        assertArrayEquals(byteArrayOf(2), choices.read("one"))
        assertNull(choices.read("two"))
        File(root, "record.json").writeText("""{"title":"דנה","hash":"next"}""")
        val restart = ApprovedPhotos(temp.root.canonicalFile, 1, { true })
        assertArrayEquals(byteArrayOf(2), restart.read("one"))
        assertNull(ApprovedPhotos(temp.root.canonicalFile, 2, { true }).read("one"))
        restart.choose("one", result.photos[0].bytes)
        assertArrayEquals(byteArrayOf(1), choices.read("one"))
        restart.choose("one", null)
        assertNull(choices.read("one"))
        assertArrayEquals(byteArrayOf(9), File(root, "profile.jpg").readBytes())
        assertEquals(0, contacts.operations.count { !it.startsWith("find/") && !it.startsWith("contact/") })
    }

    @Test fun aliasAndTelephoneAreBothSearched() = runBlocking {
        val queries = contactQueries("Dana", listOf("Me", "050-000-0000"), "Me")
        assertEquals(listOf("0500000000", "dana"), queries)
        assertEquals(listOf("dana ♥", "dana", "friend"), contactQueries("Friend", listOf("You", "Dana ♥"), null))
        assertTrue(contactQueries("Team", listOf("Me", "Alex", "Pat"), "Me").isEmpty())
        val directory = Directory(mapOf(2L to Contact("Different", null, "+972500000000") { byteArrayOf(1) }))
        assertTrue(PhotoLookup(1, { true }, directory).find(queries.first()) is PhotoResult.Options)
    }

    @Test fun ignoreGroupAmbiguousAndUnrelatedPhotos() {
        assertNull(contactQuery("Family", listOf("Dana", "Eli", "Family")))
        assertNull(contactQuery("Family", listOf("Dana", "Eli")))
        assertNull(contactQuery("Dana", emptyList()))
        assertEquals("dana כהן", contactQuery("\u200fDana   כהן", listOf("dana כהן", "Other")))
        assertEquals("12025550123", contactQuery("+1 (202) 555-0123", listOf("+12025550123")))
        assertEquals("שׁ", conversationInitial("\u200eשׁלום Dana"))
        assertEquals("👩🏾‍🚀", conversationInitial("👩🏾‍🚀 דנה"))
        assertEquals("D", conversationInitial("dana כהן"))
    }

    @Test fun noPhotoNoMatchAndBoundedContactAccess() = runBlocking {
        val contacts = Directory((2L..20L).associateWith { id ->
            Contact("Dana", "", "") { if (id % 2 == 0L) null else ByteArray(PHOTO_BYTES + 1) }
        })
        val lookup = PhotoLookup(1, { true }, contacts)
        assertEquals(PhotoResult.NoPhoto, lookup.find("dana"))
        assertEquals(1 + CONTACT_LIMIT, contacts.operations.size)
        assertEquals(PhotoResult.NoMatch, lookup.find("someone"))
    }

    @Test fun switchedAccountDuringResolutionRejectsApprovalAndDeletionInvalidatesBinding() {
        val root = conversation("one")
        var active = true
        val choices = ApprovedPhotos(temp.root.canonicalFile, 1, { active })
        choices.choose("one", byteArrayOf(6))
        val directory = Directory(mapOf(2L to Contact("Dana", "", "") { active = false; byteArrayOf(2) }))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { PhotoLookup(1, { active }, directory).find("dana") }
        }
        assertNull(choices.read("one"))
        assertThrows(IllegalStateException::class.java) { choices.choose("one", byteArrayOf(2)) }
        active = true
        assertArrayEquals(byteArrayOf(6), choices.read("one"))
        assertTrue(root.deleteRecursively())
        assertNull(choices.read("one"))
        assertThrows(IllegalStateException::class.java) { choices.choose("one", byteArrayOf(2)) }
        assertFalse(root.exists())
    }

    @Test fun temporaryPhotosAreReleasedBeforeApprovalAndOnCancellationOnlyWhileExclusive() = runBlocking {
        var releases = 0
        var exclusive = true
        suspend fun lookup(temporary: Boolean, cancel: Boolean) =
            withPhotoPreview(temporary, { exclusive }, { releases++ }) {
                if (cancel) throw kotlinx.coroutines.CancellationException()
                byteArrayOf(1)
            }
        assertArrayEquals(byteArrayOf(1), lookup(true, false))
        assertEquals(1, releases)
        assertTrue(runCatching { lookup(true, true) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(2, releases)
        lookup(false, false)
        exclusive = false
        lookup(true, false)
        assertEquals(2, releases)
    }
}
