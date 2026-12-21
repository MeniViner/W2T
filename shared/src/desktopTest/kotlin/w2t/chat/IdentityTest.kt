package w2t.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Identity is decided by ordered, distinct overlap. A shared name, a participant or one identical
// line is never enough, and a rename only follows a newer export.
class IdentityTest {
    private fun msg(sender: String?, text: String, time: String = "31/12/2024, 18:42",
                    attachment: String? = null) =
        ChatMessage(sender, text, time, 1_735_000_000_000L, attachment)

    private fun evidence(old: List<ChatMessage>, new: List<ChatMessage>): IdentityEvidence {
        val alignment = requireNotNull(Transcript.merge(old, new))
        return identityEvidence(old, new, alignment)
    }

    @Test fun orderedRepeatedOverlapMergesAutomatically() {
        val old = (1..4).map { msg("Dana", "m$it") }
        val new = old.drop(1) + msg("Dana", "m5")
        assertTrue(evidence(old, new).automatic)
    }

    @Test fun aSingleSharedLineIsNotEnough() {
        val old = listOf(msg("Dana", "hello"))
        val new = listOf(msg("Dana", "hello"))
        assertFalse(evidence(old, new).automatic)
    }

    @Test fun sharedParticipantWithoutOverlapIsNotEnough() {
        val old = (1..3).map { msg("Dana", "a$it") }
        val new = (1..3).map { msg("Dana", "b$it") }
        assertNull(Transcript.merge(old, new))
    }

    @Test fun conflictingAttachmentsBlockAutomaticMerge() {
        val tail = (1..3).map { msg("Me", "x$it") }
        val old = listOf(msg("Dana", "photo (file attached)", attachment = "a.jpg")) + tail
        val new = listOf(msg("Dana", "photo (file attached)", attachment = "b.jpg")) + tail
        assertNull(Transcript.merge(old, new))
    }

    @Test fun repeatedGenericBodiesDoNotCountAsDistinctEvidence() {
        // Generic repeated lines give ordered overlap but no distinct continuity.
        val ok = msg("Me", "OK")
        val old = List(4) { ok }
        val new = List(4) { ok } + msg("Dana", "new")
        val alignment = requireNotNull(Transcript.merge(old, new))
        assertFalse(identityEvidence(old, new, alignment).automatic)
    }

    @Test fun newerExportRenamesAndKeepsAliases() {
        val decision = chooseTitle("Old name", "New name", 1000L, 2000L, listOf("Old name"))
        assertEquals("New name", decision.title)
        assertTrue(decision.aliases.contains("Old name"))
        assertTrue(decision.aliases.contains("New name"))
    }

    @Test fun olderExportNeverRevertsTheTitle() {
        val decision = chooseTitle("New name", "Old name", 2000L, 1000L, listOf("New name"))
        assertEquals("New name", decision.title)
        assertTrue(decision.aliases.contains("Old name"))
    }

    @Test fun unclearChronologyKeepsTheExistingTitle() {
        assertEquals("Existing", chooseTitle("Existing", "Other", null, 1000L).title)
        assertEquals("Existing", chooseTitle("Existing", "Other", 1000L, null).title)
    }

    @Test fun anEqualEndingIsNotANewerRename() {
        assertEquals("Existing", chooseTitle("Existing", "Other", 1000L, 1000L).title)
    }

    @Test fun genericExportNamesAreNeverTitles() {
        assertFalse(meaningfulTitle("_chat"))
        assertFalse(meaningfulTitle("WhatsApp Chat"))
        assertFalse(meaningfulTitle("chat.zip"))
        assertFalse(meaningfulTitle("   "))
        assertTrue(meaningfulTitle("WhatsApp Chat with Dana.zip"))
        assertTrue(meaningfulTitle("Dana and Me"))
        assertTrue(chooseTitle("Existing", "_chat", 1000L, 2000L).title == "Existing")
    }

    @Test fun storedNameIsValidatedAgainstParticipants() {
        val participants = listOf("Dana", "Me")
        assertEquals("Me", resolveSelfName("c1", StoredName.Value("Me"), null, participants, emptyList()))
        assertNull(resolveSelfName("c1", StoredName.Value("Gone"), null, participants, emptyList()))
        assertNull(resolveSelfName("c1", StoredName.Cleared, "Me", participants, listOf("c1")))
    }

    @Test fun legacyTitleIsMigratedOnlyForOneOwningConversation() {
        val participants = listOf("Dana", "Me")
        assertEquals("Me", resolveSelfName("c1", StoredName.Absent, "Me", participants, listOf("c1")))
        assertNull(resolveSelfName("c1", StoredName.Absent, "Me", participants, listOf("c1", "c2")))
        assertNull(resolveSelfName("c1", StoredName.Absent, "Me", listOf("Dana"), listOf("c1")))
        assertNull(resolveSelfName("c1", StoredName.Absent, "", participants, listOf("c1")))
    }

    @Test fun legacyClaimRequiresAUniqueExistingOwner() {
        assertTrue(legacyNameClaimable("c1", "Me", listOf("Me"), listOf("c1")))
        assertFalse(legacyNameClaimable("c1", "Me", listOf("Me"), emptyList()))
        assertFalse(legacyNameClaimable("c1", "Me", listOf("Me"), listOf("c2")))
    }
}
