package w2t.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportNameTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sharedOwnerDoesNotMakeDifferentPeersACandidate() = runBlocking {
        val host = HostLibrary(temp.newFolder())
        fun input(peer: String, owner: String) = temp.newFile("$peer.txt").apply {
            writeText("23/03/2020, 12:00 - $owner: Hello $peer\n23/03/2020, 12:01 - $peer: Hi")
        }
        val first = host.ingest(input("Noa", "Dana"))
        host.library.setSelfName(first.conversationId, "Dana")
        val staged = host.stage(input("Eli", "Dana"))
        assertEquals(ImportPlan.New, host.library.plan(staged))
        val second = host.library.commitNew(staged)
        assertEquals("Dana", host.library.selfName(second.conversationId, second.title, listOf("Dana", "Eli")))
        host.storage.preferences("chat.import").edit().remove(importNameKey(null)).commit()
        val third = host.library.commitNew(host.stage(input("Lee", "DANA")))
        assertEquals("DANA", host.library.selfName(third.conversationId, third.title, listOf("DANA", "Lee")))
        host.library.setSelfName(third.conversationId, null)
        assertNull(host.library.selfName(third.conversationId, third.title, listOf("DANA", "Lee")))
    }

    @Test fun ambiguousOrAbsentNamesStayNeutral() {
        assertNull(importedSelf("Dana", listOf("Dana", "DANA")))
        assertNull(importedSelf("Dana", listOf("Daniel")))
        assertNull(importedSelf(null, listOf("Dana")))
        assertEquals("DANA", importedSelf("\u200fDana ", listOf("DANA", "Noa")))
        assertNotEquals(importNameKey(null), importNameKey("user"))
    }

    @Test fun overrideStaysLocalAndTranscriptIsUnchanged() = runBlocking {
        val host = HostLibrary(temp.newFolder())
        host.storage.preferences("chat.import").edit().putString(importNameKey(null), "dana").commit()
        fun input(title: String) = temp.newFile("$title.txt").apply {
            writeText("23/03/2020, 12:00 - Dana: $title\n23/03/2020, 12:01 - Noa: Hi")
        }
        val source = input("Alpha")
        val first = host.ingest(source)
        val names = listOf("Dana", "Noa")
        fun selected(chat: Snapshot) = host.library.selfName(chat.conversationId, chat.title, names)
        assertEquals("Dana", selected(first))
        assertEquals(source.readText(), first.transcript.readText())
        host.library.setSelfName(first.conversationId, "Noa")
        val next = host.library.commitNew(host.stage(input("Beta")))
        assertEquals("Noa", selected(first))
        assertEquals("Dana", selected(next))
        assertEquals("Dana", first.messages.first().sender)
    }
}
