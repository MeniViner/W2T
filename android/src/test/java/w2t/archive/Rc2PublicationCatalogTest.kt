package w2t.archive

import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments
import w2t.drive.ReadbackUnavailable

/** The fake has a TDLib-like cache. Any ordinary read consumes the only cold read. */
class Rc2PublicationCatalogTest {
    @get:Rule val temp = TemporaryFolder()
    private val body = "12/03/2018, 14:32 - Dana: Synthetic"
    private val metadata = JSONObject().put("conversationId", "family").put("transcript", "chat.txt")
        .put("hash", "revision").toString()
    private val payload = JSONObject().put("magic", "W2T-TRANSCRIPT-V1").put("conversationId", "family")
        .put("revision", "revision").put("transcriptFile", "chat.txt").put("transcript", body)
        .put("transcriptHash", digestArchiveBytes(body.toByteArray()))
        .put("record", metadata).put("recordHash", digestArchiveBytes(metadata.toByteArray()))
        .toString().toByteArray()
    private val transcript = digestArchiveBytes(payload)
    private val remote = mutableMapOf(transcript to payload)
    private var active = true
    private var current = true
    private var sends = 0
    private var location = "a".repeat(64)
    private var afterRead: () -> Unit = {}
    private var wait: TelegramException? = null
    private val receipts = mutableMapOf<String, String>()
    private val cache = mutableSetOf<String>()
    private val regular = mutableListOf<String>()
    private val independent = mutableListOf<String>()
    private val source = object : CloudDocuments {
        override suspend fun labels() = remote.keys.toList()
        override suspend fun snapshot() = remote.map { (label, bytes) ->
            CloudDocument(label, bytes.size.toLong(), if (label == transcript) "transcript-v1" else "index-v1") {
                download(label, it)
            }
        }
        override suspend fun upload(label: String, file: File) {
            sends++
            assertTrue("Checkpoint must precede submission", label in receipts)
            remote[label] = file.readBytes()
            throw CancellationException("Killed after acceptance")
        }
        override suspend fun download(label: String, destination: File) {
            regular += label
            cache += label
            destination.writeBytes(remote.getValue(label))
        }
        override suspend fun readBack(label: String, destination: File) {
            independent += label
            wait?.let { throw it }
            if (!cache.add(label)) throw ReadbackUnavailable()
            destination.writeBytes(remote.getValue(label))
            afterRead()
        }
    }

    private fun documents(state: MutableMap<String, String> = receipts) = PublicationDocuments(
        source, { location }, { state[it] }, { label, value -> state[label] = value },
        { current }, { active && current }
    )

    private suspend fun interrupt(): String {
        val index = ConversationIndex(documents(), temp.newFolder())
        val error = runCatching { index.register("family", transcript) }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(regular.isEmpty() && independent.isEmpty())
        active = false
        return remote.keys.single { it != transcript }
    }

    @Test fun firstCatalogReadAfterRestartVerifiesOnceBeforeActivation() = runBlocking {
        val label = interrupt()
        val index = ConversationIndex(documents(), temp.newFolder())
        assertEquals(transcript, index.getLatest("family"))
        assertEquals(listOf(label), independent)
        assertTrue(regular.isEmpty())
        assertEquals(location, receipts[label])
        active = true
        assertTrue(index.register("family", transcript))
        assertEquals(listOf(label), regular)
        assertEquals(1, independent.size)
        assertEquals(1, sends)
    }

    @Test fun alreadyCachedBytesNeverCertifyPublication() = runBlocking {
        val label = interrupt()
        cache += label
        val index = ConversationIndex(documents(), temp.newFolder())
        assertEquals(transcript, index.getLatest("family"))
        active = true
        val error = runCatching { index.register("family", transcript) }.exceptionOrNull()
        assertTrue(error is ReadbackUnavailable)
        assertNotEquals(location, receipts[label])
        assertEquals(listOf(label, label), independent)
        assertEquals(listOf(label), regular)
        assertEquals(1, sends)
    }

    @Test fun staleLocatorOrSessionNeverCommitsAProof() = runBlocking {
        val label = interrupt()
        val marker = receipts.getValue(label)
        afterRead = { location = "b".repeat(64) }
        assertTrue(ConversationIndex(documents(), temp.newFolder()).catalog().unknownDamage)
        assertEquals(marker, receipts[label])
        cache.clear()
        afterRead = { current = false }
        assertTrue(ConversationIndex(documents(), temp.newFolder()).catalog().unknownDamage)
        assertEquals(marker, receipts[label])
        assertTrue(regular.isEmpty())
    }

    @Test fun readbackWaitIsPropagatedWithoutCatalogFallback() = runBlocking {
        interrupt()
        wait = TelegramException(429, "retry after 42", 42)
        val error = runCatching { ConversationIndex(documents(), temp.newFolder()).catalog() }.exceptionOrNull()
        assertSame(wait, error)
        assertTrue(regular.isEmpty())
    }

    @Test fun freshInstallationReadsTypedTranscriptOnlyWhenInstallingIt() = runBlocking {
        val label = interrupt()
        val other = mutableMapOf<String, String>()
        val documents = documents(other)
        val catalog = ConversationIndex(documents, temp.newFolder()).catalog()
        assertEquals(listOf(label), regular)
        val archive = TranscriptArchive(documents, temp.newFolder())
        val restored = checkNotNull(archive.readForInstall("family", catalog.objects.getValue(transcript)))
        restored.use { assertEquals(body, it.transcript) }
        assertEquals(listOf(label, transcript), regular)
        assertTrue(independent.isEmpty() && other.isEmpty())
        assertEquals(1, sends)
    }
}
