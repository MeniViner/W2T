package w2t.local

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.ChatMessage

class ConversationDetailsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun validLinksKeepSourceOffsetsAndBalancedPunctuation() {
        val long = "https://example.org/" + "a".repeat(3000)
        val caption = "דנה (https://example.org/א_(ב)). ועוד $long! \u200eHTTP://example.com/ok״"
        val links = messageLinks(caption)
        assertEquals(listOf("https://example.org/א_(ב)", long, "HTTP://example.com/ok"), links.map { it.url })
        for (link in links) assertEquals(link.url, caption.substring(link.start, link.endExclusive))
        for (bad in listOf("javascript:alert(1)", "intent://x", "file:///tmp/photo", "https:///x", "https://",
            "http://user:pwd@host/path", "https://example.com:98765", "https://host/bad%xx", "https://foo\\oops")) {
            assertFalse(bad, validWebAddress(bad))
            assertTrue(bad, messageLinks(bad).isEmpty())
        }
    }

    @Test fun fullHistoryIncludesCaptionsAndRepeatedLinksWithIndependentRows() = runBlocking {
        val transcript = temp.newFile().apply {
            writeText((0..520).joinToString("\n") { row ->
                val body = when (row) {
                    0 -> "<attached: photo.jpg>\nצילום https://example.org/x https://example.org/y"
                    510 -> "See https://example.org/x"
                    else -> "Message $row"
                }
                "04/05/2024, 13:09 - Dana: $body"
            })
        }
        val rows = pageMessages(transcript, "Asia/Jerusalem", true, temp.newFolder())
        val links = indexLinks(rows)
        assertEquals(listOf(510, 0, 0), links.map { it.row })
        assertEquals(listOf("x", "x", "y"), links.map { it.url.substringAfterLast('/') })
        assertTrue(indexLinks(rows.drop(511)).isEmpty())
    }

    @Test fun usageRequiresCurrentReadbackAndNeverAddsCloudToLocal() {
        val digest = "a".repeat(64)
        val protected = "b".repeat(64)
        val meta = JSONObject().put("digests", JSONArray(listOf(digest, digest, protected)))
        val proofs = mapOf(digest to "raw/5/123/$digest", protected to "media/6/99/$protected")
        assertEquals(222L, verifiedUsage(meta, emptySet(), false, proofs::get).bytes)
        assertEquals(99L, verifiedUsage(meta, setOf(digest), false, proofs::get).bytes)
        assertNull(verifiedUsage(meta, emptySet(), true, proofs::get).bytes)
        assertNull(verifiedUsage(meta, emptySet(), false) { null }.bytes)
        assertNull(verifiedUsage(meta, emptySet(), false) { "broken" }.bytes)
        assertNull(verifiedUsage(JSONObject(), emptySet(), false) { null }.bytes)
        assertEquals(0L, verifiedUsage(JSONObject().put("media", JSONArray()), emptySet(), false) { null }.bytes)
        val actual = temp.newFile().apply { writeBytes(ByteArray(13)) }
        assertEquals(13L, localUsage(listOf(actual, File(temp.root, "./" + actual.name))))
        meta.put("archiveObjects", JSONObject().put(digest, "raw/9/123/$digest"))
        assertNull(verifiedUsage(meta, emptySet(), false, proofs::get).bytes)
    }

    @Test fun coldRestoreKeepsOccurrenceJumpsAndDoesNotFetchOriginals() {
        val photo = File(temp.root, "family.jpg")
        val chat = Snapshot(temp.root, "Family", "Asia/Jerusalem", true, File(temp.root, "text"),
            listOf(photo), "revision", 1L, listOf(
                ChatMessage("דנה", "<attached: family.jpg>", "", 1000L, "family.jpg"),
                ChatMessage("Dana", "<Media omitted>", "", 1001L, null),
                ChatMessage("דנה", "<attached: family.jpg>", "", 2000L, "family.jpg")),
            paths = listOf(photo.name), skipped = emptyList(), digests = listOf("a".repeat(64)))
        val record = Record(temp.root, chat.metadata())
        val rows = record.occurrenceRows(listOf(0 to photo), emptyMap(), true) { error("Missing links") }
        assertEquals(listOf(0, 2), rows.map { it.messageIndex(chat) })
        assertEquals(2, rows.distinctBy { it.id }.size)
        assertTrue(rows.all { !it.local && it.group in DetailsTab.MEDIA.groups })
        assertEquals(0L, localUsage(rows.map { it.target }))
        assertFalse(photo.exists())
        assertEquals(setOf(Group.VOICE, Group.AUDIO), DetailsTab.AUDIO.groups.toSet())
        assertEquals(setOf(Group.STICKERS, Group.GIFS, Group.DOCUMENTS, Group.OTHER), DetailsTab.FILES.groups.toSet())
    }
}
