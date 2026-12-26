package w2t.archive

import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import w2t.cloud.ArchivalPreparerPort
import w2t.cloud.ArchivalTransfer
import w2t.cloud.ArchivalTransport
import w2t.cloud.CloudDocuments
import w2t.local.Library
import w2t.local.Snapshot
import w2t.save.PrepareRequest

class ArchivePublicationTest {
    private val base = Files.createTempDirectory("w2t-publication").toFile()
    private val scratch = File(base, "scratch")
    private val remote = Documents()
    private val archives = TranscriptArchive(remote, scratch)
    private val index = ConversationIndex(remote, scratch)

    @After fun clean() { base.deleteRecursively() }

    private class Documents : CloudDocuments {
        private val store = linkedMapOf<String, ByteArray>()
        var failIndex = false
        var timeOutAfterAcceptance = false
        var afterTranscriptSend: () -> Unit = {}
        var sends = 0
        var corrupt: (String, ByteArray) -> Boolean = { _, _ -> false }
        override suspend fun labels() = store.keys.toList().asReversed()
        override suspend fun upload(label: String, file: File) {
            sends++
            val bytes = file.readBytes()
            val index = JSONObject(bytes.toString(Charsets.UTF_8)).getString("magic") == "W2T-INDEX-V1"
            if (index && failIndex) throw IOException("Index send failed before acceptance")
            val existing = store[label]
            check(existing == null || existing.contentEquals(bytes))
            store[label] = bytes
            if (!index) afterTranscriptSend()
            if (timeOutAfterAcceptance) throw SocketTimeoutException("Accepted, response lost")
        }
        override suspend fun download(label: String, destination: File) {
            val bytes = store[label] ?: throw IOException("Not listed")
            destination.writeBytes(if (corrupt(label, bytes)) bytes.clone().apply { this[0] = 0 } else bytes)
        }
    }

    private fun source(revision: String, text: String): TranscriptArchive.Source {
        val dir = File(base, "library/chat").apply { mkdirs() }
        val snapshot = Snapshot(dir, "Example", "UTC", false, File(dir, "chat.txt"), emptyList(), revision,
            1L, emptyList(), paths = emptyList(), skipped = emptyList(), conversationId = "chat")
        val record = JSONObject().put("conversationId", "chat").put("hash", revision).put("transcript", "chat.txt")
        return TranscriptArchive.Source(snapshot, text, record.toString())
    }

    @Test fun acceptedTimeoutStillRequiresReadbackAndDoesNotSendAgain() = runBlocking {
        remote.timeOutAfterAcceptance = true
        assertNotNull(publishArchive(archives, index, source("one", "old")) { true })
        assertEquals(2, remote.sends)
        assertEquals(2, remote.labels().size)
        assertEquals(1, index.getAll("chat").size)
    }

    @Test fun failedIndexKeepsPriorGenerationDiscoverable() = runBlocking {
        assertNotNull(publishArchive(archives, index, source("one", "old")) { true })
        val prior = index.getLatest("chat")
        remote.failIndex = true
        try {
            publishArchive(archives, index, source("two", "old\nnew")) { true }
            fail("An unverified index must not count as complete")
        } catch (_: IOException) { }
        val fresh = ConversationIndex(remote, File(base, "fresh"))
        assertEquals(prior, fresh.getLatest("chat"))
        assertEquals(listOf(prior), fresh.getAll("chat"))
    }

    @Test fun changesDuringTranscriptUploadRejectStaleCompletion() = runBlocking {
        for (change in listOf("revision", "account")) {
            val captured = source(change, "offline import")
            var currentRevision = captured.snapshot.hash
            var currentAccount = "first"
            remote.afterTranscriptSend = {
                if (change == "revision") currentRevision = "newer" else currentAccount = "second"
            }
            assertNull(publishArchive(archives, index, captured) {
                currentRevision == captured.snapshot.hash && currentAccount == "first"
            })
        }
        assertEquals(emptyList<String>(), index.listConversations())
    }

    @Test fun textOnlyWaitsForArchiveThenPublishes() = runBlocking {
        val source = source("one", "text only")
        val transport = object : ArchivalTransport {
            override suspend fun inventory(): Nothing = error("text-only must not query media")
            override suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?) = error("no media")
            override suspend fun checkMedia(digest: String) = error("no media")
            override suspend fun restoreMedia(digest: String, target: File) = error("no media")
        }
        val preparer = object : ArchivalPreparerPort {
            override fun prepare(request: PrepareRequest): Nothing = error("no media")
            override fun findPrepared(request: PrepareRequest): Nothing = error("no media")
        }
        suspend fun sync(online: Boolean) = ArchivalTransfer.syncConversation(
            source.snapshot, false, transport, preparer, { _, _ -> error("no media") },
            { _, _, _ -> error("no media") }, { _, _ -> false }, { false }, { _, _, _ -> error("no media") },
            publishVerified = { _, _ ->
                val complete = online && publishArchive(archives, index, source) { true } != null
                Library.PublishOutcome(complete, complete)
            }
        )
        val offline = sync(false)
        assertTrue(offline.keepPending)
        assertFalse(offline.newlyReady)
        assertEquals(0, remote.sends)
        val online = sync(true)
        assertFalse(online.keepPending)
        assertTrue(online.newlyReady)
        assertNotNull(index.getLatest("chat"))
    }

    @Test fun corruptReadbackDuringPublicationKeepsPreviousGeneration() = runBlocking {
        val prior = publishArchive(archives, index, source("one", "old")) { true }
        assertNotNull(prior)
        remote.corrupt = { _, bytes ->
            JSONObject(bytes.toString(Charsets.UTF_8)).optString("magic") == "W2T-TRANSCRIPT-V1"
        }
        try {
            publishArchive(archives, index, source("two", "new")) { true }
            fail("A corrupt transcript readback must stop publication")
        } catch (_: IllegalStateException) { }
        assertEquals(prior, index.getLatest("chat"))
    }

    @Test fun freshCatalogExposesPreviousGenerationAfterCorruptLatestTranscript() = runBlocking {
        val first = checkNotNull(publishArchive(archives, index, source("one", "old")) { true })
        val latest = checkNotNull(publishArchive(archives, index, source("two", "new")) { true })
        val freshRoot = File(base, "fresh-fallback")
        val freshIndex = ConversationIndex(remote, freshRoot)
        val catalog = freshIndex.catalog()
        remote.corrupt = { label, _ -> label == latest }
        val freshArchive = TranscriptArchive(remote, freshRoot)
        val history = catalog.entries.getValue("chat").history
        assertEquals(listOf(latest, first), history)
        assertNull(freshArchive.readForInstall("chat", catalog.objects.getValue(latest)))
        assertEquals("old", freshArchive.readForInstall("chat", catalog.objects.getValue(first))?.transcript)
        assertNull(freshArchive.readForInstall("another-chat", catalog.objects.getValue(first)))
    }

    @Test fun archiveRecordUsesNestedTranscriptPathsFromZipImports() = runBlocking {
        val source = source("one", "text")
        val nested = source.copy(
            snapshot = source.snapshot.copy(transcript = File(source.snapshot.dir, "0/Chat.txt")),
            recordText = JSONObject(source.recordText).put("transcript", "0/Chat.txt").toString()
        )
        val label = checkNotNull(publishArchive(archives, index, nested) { true })
        assertEquals("0/Chat.txt", archives.readForInstall("chat", index.catalog().objects.getValue(label))?.name)
    }

    @Test fun freshClientDiscoversAndRestoresLatestMergedChatWithoutLocalIds() = runBlocking {
        assertNotNull(publishArchive(archives, index, source("one", "old")) { true })
        assertNotNull(publishArchive(archives, index, source("two", "old\nnew")) { true })
        val newScratch = File(base, "fresh")
        val freshIndex = ConversationIndex(remote, newScratch)
        val discovered = freshIndex.listConversations().single()
        val label = checkNotNull(freshIndex.getLatest(discovered))
        val target = File(base, "restored").apply { mkdirs() }
        assertTrue(TranscriptArchive(remote, newScratch).restore(label, target))
        assertEquals("old\nnew", File(target, "chat.txt").readText())
        assertEquals("two", JSONObject(File(target, "record.json").readText()).getString("hash"))
    }
}
