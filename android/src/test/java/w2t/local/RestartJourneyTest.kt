package w2t.local

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.archive.ArchiveCoordinator
import w2t.archive.occurrenceStageFile
import w2t.cloud.*
import w2t.drive.*
import w2t.save.*
import w2t.firebase.*

class RestartJourneyTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = 1000L
    private val server = Documents()
    private val march = Instant.parse("2018-03-12T12:32:00Z")
    private val august = Instant.parse("2018-08-18T14:12:00Z")
    private val february = Instant.parse("2018-02-14T09:23:42Z")

    /** Only documents survive a client change. A cached upload is never returned as a fresh read. */
    private class Documents : CloudWire {
        val rows = mutableListOf<RemoteDocument>()
        val bytes = mutableMapOf<Long, ByteArray>()
        val media = mutableListOf<Long>()
        val fetched = mutableListOf<Long>()
        var loseThird = true
        var fresh = false
        var channel: CloudDrive? = null
        override suspend fun account() = 19L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String) =
            CloudDrive(account, -910L, marker).also { check(channel == null); channel = it }
        override suspend fun verify(drive: CloudDrive) { check(channel == drive) }
        override suspend fun documents(drive: CloudDrive) = rows.reversed()
        override suspend fun send(drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit): RemoteDocument {
            val id = rows.size + 1L
            val row = RemoteDocument(drive.chatId, id, "remote-$id", "file-$id", file.name,
                "application/octet-stream", file.length(), caption, 1)
            bytes[id] = file.readBytes()
            rows += row
            if (file.extension == "mp4") {
                media += id
                if (media.size == 3 && loseThird) {
                    loseThird = false
                    throw CancellationException("Process stopped after acceptance")
                }
            }
            return row
        }
        override suspend fun independentDownload(drive: CloudDrive, document: RemoteDocument, target: File,
            progress: (Long, Long) -> Unit) {
            if (!fresh && document.messageId == media.getOrNull(2)) throw ReadbackUnavailable()
            download(drive, document, target, progress)
        }
        override suspend fun download(drive: CloudDrive, document: RemoteDocument, target: File,
            progress: (Long, Long) -> Unit) {
            if (document.messageId in media) fetched += document.messageId
            target.writeBytes(bytes.getValue(document.messageId))
        }
    }

    /** ISOBMFF timestamp headers only. Decoding and Android metadata APIs are separate tests. */
    private fun movie(name: String, date: Instant? = null): File {
        fun box(kind: String, data: ByteArray) = ByteBuffer.allocate(8 + data.size)
            .putInt(8 + data.size).put(kind.toByteArray()).put(data).array()
        val fields = ByteArray(16)
        val track = box("trak", box("tkhd", fields) + box("mdia", box("mdhd", fields)))
        return temp.newFile(name).apply {
            writeBytes(box("moov", box("mvhd", fields) + track))
            if (date != null) Mp4Timestamps.rewrite(this, date)
        }
    }

    // Use the real selection policy and container writer in lieu of Android's AtomicFile index.
    private val videos = object : ArchivalPreparerPort {
        override fun findPrepared(request: PrepareRequest): PreparedMedia? = null
        override fun prepare(request: PrepareRequest): PreparedMedia {
            val capture = Mp4Timestamps.readCreation(request.source)?.toEpochMilli()
            val chosen = ArchiveTimestampPolicy.select(capture, true, request.messageMillis, request.precision, request.zone)
            val file = request.source.copyTo(File(temp.newFolder(), request.name))
            if (capture == null) Mp4Timestamps.rewrite(file, Instant.ofEpochMilli(checkNotNull(chosen.epochMillis)))
            val embedded = Mp4Timestamps.readCreation(file)!!.toEpochMilli()
            check(embedded == chosen.epochMillis)
            return PreparedMedia(file, file.name, fullHash(file), file.length(), "video/mp4", request.source.path,
                capture, chosen, embedded, if (capture == null) MetadataOutcome.CORRECTED else MetadataOutcome.PRESERVED,
                true, sourceDigest = request.sourceDigest, occurrenceKey = request.occurrenceKey)
        }
    }

    private suspend fun HostLibrary.connect(google: GoogleStore? = null, block: suspend (ArchiveCoordinator) -> Unit) {
        val writes = AccountWrites(server.account(), server, File(root, "journal").apply { mkdirs() },
            java.security.MessageDigest.getInstance("SHA-256").digest(root.name.toByteArray()), { true }, gapMillis = 1L)
        val drive = writes.open(charArrayOf(), create = writes.discover() == Discovery.Missing)
        try {
            val text = google?.let {
                val scope = w2t.archive.archiveScope(drive.drive)
                val sync = GoogleArchive(storage, it) { true }
                sync.link(TelegramHint(scope, "Test", "example", ""), drive.chats)
                sync.sync(scope)
                sync.documents
            }
            ArchiveCoordinator(storage, videos, drive, Mutex(), { now }, text) { true }.attach(block)
        } finally { drive.close() }
    }

    private suspend fun HostLibrary.drain(session: ArchiveCoordinator): List<String> {
        val attempted = mutableListOf<String>()
        session.drain({ _, _ -> }) { entry, version, transfer ->
            attempted += entry.substringAfterLast('/')
            val attempt = ArchiveAttempt(prefs, session.scope, entry, version) { true }
            try {
                assertTrue(transfer()?.complete == true)
            } catch (error: ReadbackUnavailable) {
                attempt.failed(error, now)
            }
        }
        return attempted
    }

    @Test fun separateTextAndMediaAcrossCleanClients() = runBlocking {
        val google = GoogleArchiveTest.Store()
        val original = HostLibrary(temp.newFolder())
        original.prefs.edit().putString(GOOGLE_OWNER, google.owner).commit()
        val source = temp.newFile("Trip.txt").apply {
            writeText("12/03/2018, 14:32 - Dana: movie.mp4 (file attached)\n12/03/2018, 14:35 - Dana: text-only-sentinel")
        }
        val clip = movie("movie.mp4")
        var id = ""
        original.connect(google) { session ->
            id = original.ingest(source, clip).conversationId
            assertEquals(listOf(id), original.drain(session))
            assertTrue(original.prefs.contains("archive-ready/$id"))
        }
        assertEquals(2, server.rows.size)
        // One standard channel ownership seal plus the user's single video, no text or index.
        assertTrue(server.rows.first().caption.startsWith("W2T2-"))
        assertEquals(32, server.bytes.getValue(server.rows.first().messageId).size)
        assertEquals(1, server.media.size)
        assertFalse(server.bytes.values.any { "text-only-sentinel" in it.decodeToString() })
        val clean = HostLibrary(temp.newFolder())
        clean.prefs.edit().putString(GOOGLE_OWNER, google.owner).commit()
        GoogleArchive(clean.storage, google) { true }.sync(checkNotNull(google.previousTelegram()).scope)
        val restored = clean.library.open(clean.library.records().single())
        assertEquals(source.readText(), restored.transcript.readText())
        assertFalse(restored.media.single().exists())
        assertFalse(clean.prefs.contains("verified/$id"))
        clean.connect(google) { session ->
            clean.drain(session)
            assertTrue(clean.prefs.contains("archive-ready/$id"))
        }
        assertEquals(2, server.rows.size)
    }

    @Test fun prependedHistoryCreatesOnlyTheNewDatedObjectAndKeepsPreviousProof() = runBlocking {
        server.loseThird = false
        server.fresh = true
        val client = HostLibrary(temp.newFolder())
        val file = temp.newFile("Family.txt")
        val clip = movie("movie.mp4")
        val tail = (1..8).joinToString("\n") { "18/08/2018, 17:2$it - Sam: family moment $it" }
        val old = "18/08/2018, 17:12 - Dana: movie.mp4 (file attached)\n$tail"
        file.writeText(old)
        val id = client.ingest(file, clip).conversationId
        client.connect { assertEquals(listOf(id), client.drain(it)) }
        val previous = client.prefs.all.filterKeys { it.startsWith("readback/") }
        assertEquals(1, previous.size)
        file.writeText("12/03/2018, 14:32 - Dana: movie.mp4 (file attached)\n$old")
        val merged = client.ingest(file, clip)
        assertEquals(id, merged.conversationId)
        assertEquals(listOf(march, august), merged.downloadItems().map { Instant.ofEpochMilli(it.date!!) })
        val restarted = HostLibrary(client.root)
        restarted.connect { session ->
            assertEquals(listOf(id), restarted.drain(session))
            assertTrue(Library.hasCurrentReceipt(restarted.prefs, session.scope, id))
            assertEquals(2, server.media.size)
            assertEquals(server.media, server.fetched)
            assertTrue(previous.all { (key, value) -> restarted.prefs.all[key] == value })
            val chat = restarted.library.open(restarted.library.records().single())
            val dates = listOf(0, 1).map { row ->
                val target = checkNotNull(chat.archivalTarget(0, row))
                assertEquals(chat.mediaDigest(0, row), target.digest)
                Instant.ofEpochMilli(target.selected.epochMillis!!)
            }
            assertEquals(listOf(march, august), dates)
        }
    }

    @Test fun acceptedSendRestartLimitedWakeAndIndependentCleanLibrary() = runBlocking {
        val export = temp.newFile("Family.txt").apply {
            writeText("""12/03/2018, 14:32 - Dana: movie.mp4 (file attached)
                |12/03/2018, 14:33 - Sam: early.mp4 (file attached)
                |18/08/2018, 17:12 - Dana: movie.mp4 (file attached)
                |18/08/2018, 17:13 - Sam: early.mp4 (file attached)
            """.trimMargin())
        }
        val clip = movie("movie.mp4")
        val early = movie("early.mp4", february)
        val first = HostLibrary(temp.newFolder())
        val family = first.ingest(export, clip, early)
        val id = family.conversationId
        assertEquals(4, first.library.open(first.library.records().single()).messages.size)
        val loss = runCatching { first.connect { first.drain(it) } }.exceptionOrNull()
        assertTrue("unexpected interruption: $loss", loss is CancellationException)
        assertEquals(3, server.media.size)
        val receipts = first.prefs.all.filterKeys { it.startsWith("readback/") }
        assertEquals(2, receipts.size)
        val restarted = HostLibrary(first.root)
        assertTrue(pendingBackup(restarted.prefs.all, now))
        restarted.connect { session ->
            assertEquals(listOf(id), restarted.drain(session))
            assertFalse(Library.hasCurrentReceipt(restarted.prefs, session.scope, id))
            assertEquals(1, restarted.prefs.all.keys.count { it.startsWith("awaiting-readback/") })
            assertFalse(restarted.library.disposable(restarted.library.records().single()))
            assertTrue(family.media.all { it.isFile })
            assertEquals(receipts, restarted.prefs.all.filterKeys { it.startsWith("readback/") })
            val weekend = restarted.ingest(temp.newFile("Weekend.txt").apply {
                writeText("19/08/2018, 09:00 - Moon: Meet today?\n19/08/2018, 09:01 - Sun: Yes")
            })
            assertEquals(listOf(weekend.conversationId), restarted.drain(session))
            assertTrue(Library.hasCurrentReceipt(restarted.prefs, session.scope, weekend.conversationId))
            assertTrue(restarted.drain(session).isEmpty())
        }
        val wake = HostLibrary(first.root)
        assertFalse(pendingBackup(wake.prefs.all, now + 29999L))
        now += 30000L
        assertTrue(pendingBackup(wake.prefs.all, now))
        val missing = server.rows.single { it.messageId == server.media.last() }
        server.rows.remove(missing)
        wake.connect { session ->
            assertEquals(listOf(id), wake.drain(session))
            assertFalse(Library.hasCurrentReceipt(wake.prefs, session.scope, id))
            assertEquals(3, server.media.size)
            assertEquals(receipts, wake.prefs.all.filterKeys { it.startsWith("readback/") })
            assertFalse(wake.library.disposable(wake.library.records().single { it.conversationId == id }))
        }
        server.rows.add(missing)
        server.rows.sortBy { it.messageId }
        assertFalse(pendingBackup(wake.prefs.all, now + 59_999L))
        now += 60_000L
        assertTrue(pendingBackup(wake.prefs.all, now))
        server.fresh = true
        wake.connect { session ->
            assertEquals(listOf(id), wake.drain(session))
            assertTrue(Library.hasCurrentReceipt(wake.prefs, session.scope, id))
            assertTrue(receipts.all { (key, value) -> wake.prefs.all[key] == value })
            assertTrue(wake.prefs.all.keys.none { it.startsWith("awaiting-readback/") })
            assertEquals(3, wake.prefs.all.keys.count { it.startsWith("readback/") })
            assertEquals(3, server.media.size)
            assertEquals(server.media, server.fetched)
            assertEquals(3, server.media.map { server.bytes.getValue(it).toList() }.distinct().size)
            val before = server.rows.size
            assertEquals(id, wake.ingest(export, clip, early).conversationId)
            assertTrue(wake.drain(session).isEmpty())
            assertEquals(0, server.rows.size - before)
        }
        server.fetched.clear()
        val clean = HostLibrary(temp.newFolder())
        assertTrue(clean.prefs.all.isEmpty())
        assertTrue(clean.library.records().isEmpty())
        val writes = server.rows.size
        clean.connect { session ->
            val records = clean.library.records()
            assertEquals(2, records.size)
            assertEquals(wake.library.records().associate { it.title to it.conversationId },
                records.associate { it.title to it.conversationId })
            assertTrue(records.all { Library.hasCurrentReceipt(clean.prefs, session.scope, it.conversationId) })
            val record = records.single { it.conversationId == id }
            val chat = clean.library.open(record)
            assertEquals(family.links, chat.links)
            assertEquals(family.messages.toList(), chat.messages.toList())
            val inventory = session.transport.inventory().associateBy { it.file.sha256 }
            val rows = record.occurrenceRows(clean.library.attachments(record), inventory, true) { error("no links") }
            val gallery = rows.filtered("", Group.GALLERY, Location.ALL, Ordering.NEWEST)
            assertEquals(listOf(august, march, february, february), gallery.map { Instant.ofEpochMilli(it.date) })
            assertTrue(server.fetched.isEmpty())
            val selected = gallery.take(2)
            val plan = SharePlan(selected.map { it.referenceIn(chat) })
            plan.prepare(100_000_000, {}) { ref ->
                val item = ref.itemIn(chat)
                val row = selected.single { it.message == item.message }
                assertEquals(row.backup!!.file.sha256, chat.mediaDigest(item.attachment, item.message))
                val file = ArchivalTransfer.resolveShare(chat, item, session.transport, videos,
                    clean.library::acceptsTarget) { snap, digest, name ->
                    occurrenceStageFile(clean.storage.cacheDir, snap, digest, name)
                }
                val delivered = File(temp.newFolder(), row.name)
                stageShareCopy(file, delivered, row.backup.file.sha256, delivered.parentFile!!.usableSpace)
                assertArrayEquals(server.bytes.getValue(row.backup.messageId), delivered.readBytes())
                assertEquals(Instant.ofEpochMilli(row.date), Mp4Timestamps.readCreation(delivered))
            }
            assertEquals(selected.map { it.backup!!.messageId }, server.fetched)
            assertTrue(clean.drain(session).isEmpty())
            assertEquals(writes, server.rows.size)
        }
    }
}
