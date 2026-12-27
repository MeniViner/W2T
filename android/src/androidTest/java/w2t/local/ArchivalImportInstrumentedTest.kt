package w2t.local

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import w2t.archive.ConversationIndex
import kotlinx.coroutines.sync.Mutex
import w2t.archive.ArchiveCoordinator
import w2t.archive.occurrenceStageFile
import w2t.cloud.BoundDrive
import w2t.cloud.AccountWrites
import w2t.cloud.ArchivalTransfer
import w2t.cloud.ShareItem
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery
import w2t.save.ArchiveMediaPreparer
import w2t.save.ArchiveTimestampPolicy
import w2t.save.MediaTimestamps
import w2t.save.MetadataOutcome
import w2t.save.TimestampOrigin

/**
 * Incremental imports must keep previously verified archival identities, and one physical source
 * may need different archival artifacts for different message occurrences.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ArchivalImportInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val roots = mutableListOf<Client>()
    private inner class Client : android.content.ContextWrapper(app) {
        val root = File(app.noBackupFilesDir, "archive-client-${UUID.randomUUID()}").apply { mkdirs() }
        val stores = mutableSetOf<String>()
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$name".also { stores.add(it) }, mode)
        fun dispose() {
            stores.forEach { app.deleteSharedPreferences(it) }
            root.deleteRecursively()
        }
    }
    private val context = Client().also { roots += it }
    private val library = Library(context)
    private val title = "Archival-" + UUID.randomUUID()
    private val zone = ZoneId.of("Asia/Jerusalem")
    private val uris = mutableListOf<Uri>()
    private val staged = mutableListOf<File>()

    private fun source(name: String, write: (OutputStream) -> Unit): Uri {
        assertEquals((if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) "com.menis10tec.w2t.qa.cloud" else "com.menis10tec.w2t.qa"), context.packageName)
        val uri = requireNotNull(context.contentResolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$title-$name")
                put(MediaStore.MediaColumns.MIME_TYPE, if (name.endsWith("zip")) "application/zip" else "text/plain")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        uris += uri
        requireNotNull(context.contentResolver.openOutputStream(uri)).use(write)
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    private fun zip(transcript: String, media: Map<String, ByteArray>, name: String = "export.zip"): Uri =
        source(name) { stream ->
            ZipOutputStream(stream).use { zip ->
                zip.putNextEntry(ZipEntry("_chat.txt")); zip.write(transcript.toByteArray()); zip.closeEntry()
                for ((entry, bytes) in media) {
                    zip.putNextEntry(ZipEntry(entry)); zip.write(bytes); zip.closeEntry()
                }
            }
        }

    private suspend fun read(uri: Uri) =
        library.stage(listOf(uri), title, zone.id, true, null, null) {}.also { staged += it.dir }

    private fun at(time: String, text: String) = "$time - Dana: $text"

    private fun base(extra: List<String> = emptyList()) = (listOf(
        at("01/03/2018, 10:00", "photo.jpg (file attached)"),
        at("01/03/2018, 10:05", "hello one"),
        at("01/03/2018, 10:06", "hello two"),
        at("01/03/2018, 10:07", "hello three")
    ) + extra).joinToString("\n")

    private fun jpegBytes(color: Int = 0xff207360.toInt()): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        try {
            bitmap.eraseColor(color)
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out))
        } finally {
            bitmap.recycle()
        }
        return out.toByteArray()
    }

    private fun record(
        chat: Snapshot, slot: Int, archival: String, epoch: Long, source: String, key: String,
        outcome: String = MetadataOutcome.CORRECTED.name, verified: Boolean = true, failure: String? = null
    ) = library.recordArchival(chat.conversationId, chat.hash, listOf(ArchivalRecord(
        sha256 = archival, epochMillis = epoch, origin = TimestampOrigin.MESSAGE.name,
        sourceDigest = source, precision = "MINUTE", zone = zone.id, embeddedMillis = null,
        outcome = outcome, verified = verified, failure = failure, messageKey = key,
        policy = ArchiveTimestampPolicy.VERSION, slot = slot, canonical = true)))

    @Test fun commitJournalsBeforeReturningAndMergeInvalidatesOldTargets() = runBlocking {
        val prefs = context.getSharedPreferences("media-sync", 0)
        check(prefs.edit().putString("binding", "scope-a").putBoolean("configured", true).commit())
        val payload = mapOf("photo.jpg" to jpegBytes())
        val saved = library.commitNew(read(zip(base(), payload)))
        val pending = "pending/scope-a/${saved.conversationId}"
        val token = requireNotNull(prefs.getString("attempt-version/$pending", null))
        assertTrue(prefs.contains(pending))
        assertTrue(library.acceptsTarget(saved, saved.media.single()))
        check(prefs.edit().putLong("retry-at/$pending", Long.MAX_VALUE)
            .putBoolean("limited/$pending", true).putLong("server-until/scope-a", 12345L).commit())
        val extended = base(listOf(at("01/08/2021, 10:05", "tail one")))
        val merged = library.retain(read(zip(extended, payload)))
        assertEquals(saved.conversationId, merged.conversationId)
        assertTrue(prefs.contains(pending))
        assertTrue(token != requireNotNull(prefs.getString("attempt-version/$pending", null)))
        assertFalse(prefs.contains("retry-at/$pending"))
        assertFalse(prefs.contains("limited/$pending"))
        assertEquals(12345L, prefs.getLong("server-until/scope-a", 0))
        assertFalse(library.acceptsTarget(saved, saved.media.single()))
        assertTrue(library.acceptsTarget(merged, merged.media.single()))
    }

    @Test fun incrementalImportKeepsArchivalIdentityAndRemoteOnlyResolution() = runBlocking {
        val bytes = byteArrayOf(4, 5, 6)
        val saved = library.retain(read(zip(base(), mapOf("photo.jpg" to bytes), "base.zip")))
        val source = saved.digests.single()
        val archival = "f".repeat(64)
        val key = messageKey(saved.messages.first { it.attachment != null })
        assertTrue(record(saved, 0, archival, 1_700_000_000_000L, source, key))
        // Simulate local eviction: only the archived object remains.
        assertTrue(saved.media.single().delete())

        val extended = base(listOf(
            at("01/08/2021, 10:00", "second.jpg (file attached)"),
            at("01/08/2021, 10:05", "tail one")
        ))
        val merged = library.retain(read(zip(extended,
            mapOf("photo.jpg" to bytes, "second.jpg" to byteArrayOf(9)), "extended.zip")))
        assertEquals(saved.conversationId, merged.conversationId)
        assertEquals(2, merged.media.size)
        assertEquals(archival, merged.archival[0])
        assertEquals(archival, merged.archivalDigest(0))
        assertEquals("", merged.archival[1])
        assertTrue(merged.acceptableDigests(0).containsAll(listOf(source, archival)))
        // Re-import supplies a repair for a missing source. Simulate eviction again
        // so the following reopen also proves resolution with only the remote copy.
        assertTrue(merged.media[0].readBytes().contentEquals(bytes))
        assertTrue(merged.media[0].delete())
        assertFalse(merged.media[0].isFile)
        assertTrue(merged.archivalOccurrences.any { it.key == key && it.archival == archival })

        // A restart rebuilds the same mapping from the record.
        val reopened = Library(context).open(
            Library(context).records().single { it.conversationId == saved.conversationId })
        assertEquals(archival, reopened.archival[0])
        assertEquals(archival, reopened.archivalDigest(0))
        assertTrue(reopened.archivalOccurrences.any { it.key == key && it.archival == archival })
    }

    @Test fun olderHistoryImportKeepsPreparedObjects() = runBlocking {
        val bytes = byteArrayOf(7, 7, 7)
        val extended = base(listOf(
            at("01/08/2021, 10:00", "second.jpg (file attached)"),
            at("01/08/2021, 10:05", "tail one")
        ))
        val saved = library.retain(read(zip(extended,
            mapOf("photo.jpg" to bytes, "second.jpg" to byteArrayOf(9)), "newer.zip")))
        val source = saved.digests[0]
        val archival = "e".repeat(64)
        val key = messageKey(saved.messages.first { it.attachment != null })
        assertTrue(record(saved, 0, archival, 1_700_000_000_000L, source, key))

        val older = library.retain(read(zip(base(), mapOf("photo.jpg" to bytes), "older.zip")))
        assertEquals(saved.conversationId, older.conversationId)
        assertEquals(2, older.media.size)
        assertEquals(archival, older.archival[0])
        assertEquals(archival, older.archivalDigest(0))
        assertTrue(older.archivalOccurrences.any { it.key == key && it.archival == archival })
    }

    @Test fun sameNameAttachmentCollisionKeepsThePriorArchivalReference() = runBlocking {
        val saved = library.retain(read(zip(base(), mapOf("photo.jpg" to byteArrayOf(1, 1)), "one.zip")))
        val source = saved.digests.single()
        val archival = "d".repeat(64)
        val key = messageKey(saved.messages.first { it.attachment != null })
        assertTrue(record(saved, 0, archival, 1_700_000_000_000L, source, key))

        val incoming = read(zip(base(), mapOf("photo.jpg" to byteArrayOf(2, 2)), "two.zip"))
        val review = library.plan(incoming) as ImportPlan.Review
        val candidate = review.candidates.single()
        assertTrue(candidate.alignment == null)
        assertEquals(saved.conversationId, candidate.record.conversationId)
        assertTrue(saved.media.single().readBytes().contentEquals(byteArrayOf(1, 1)))
        // This lower-level merge regression deliberately supplies an alignment.
        // A conflicting fingerprint must never select this path automatically.
        val alignment = requireNotNull(w2t.chat.Transcript.merge(saved.messages, incoming.messages))
        val collision = library.commitMerge(candidate.record, incoming, alignment)
        assertEquals(saved.conversationId, collision.conversationId)
        assertEquals(2, collision.media.size)
        assertNotEquals(collision.digests[0], collision.digests[1])
        assertEquals(archival, collision.archival[0])
        assertEquals("", collision.archival[1])
    }

    @Test fun failedTransferKeepsTheLastValidRemoteReference() = runBlocking {
        val saved = library.retain(read(zip(base(), mapOf("photo.jpg" to byteArrayOf(3, 3)), "keep.zip")))
        val source = saved.digests.single()
        val archival = "c".repeat(64)
        val message = saved.messages.first { it.attachment != null }
        val key = messageKey(message)
        // A valid MESSAGE correction must match the original occurrence, even after a retry fails.
        val originalTime = requireNotNull(message.epochMillis)
        assertTrue(record(saved, 0, archival, originalTime, source, key))
        val before = library.open(library.records().single { it.conversationId == saved.conversationId })
        assertEquals(originalTime, before.archivalTimes.single())
        assertEquals(archival, before.archivalDigest(0))

        // A later preparation fails on storage; the old remote object stays authoritative.
        assertTrue(library.recordArchival(saved.conversationId, saved.hash, listOf(ArchivalRecord(
            sha256 = source, epochMillis = 0L, origin = TimestampOrigin.UNKNOWN.name,
            sourceDigest = source, outcome = MetadataOutcome.FAILED.name, verified = false,
            failure = "NO_SPACE", messageKey = key, policy = ArchiveTimestampPolicy.VERSION,
            slot = 0, canonical = true))))
        val after = library.open(library.records().single { it.conversationId == saved.conversationId })
        assertEquals(archival, after.archival[0])
        assertEquals(archival, after.archivalDigest(0))
        val occurrence = after.archivalOccurrences.single { it.key == key }
        assertEquals(MetadataOutcome.FAILED.name, occurrence.outcome)
        assertEquals("NO_SPACE", occurrence.failure)
        assertFalse(occurrence.verified)

        // A stale revision can never replace committed archival state.
        assertFalse(library.recordArchival(saved.conversationId, "stale-hash", listOf(ArchivalRecord(
            sha256 = "a".repeat(64), epochMillis = 1L, origin = TimestampOrigin.MESSAGE.name,
            sourceDigest = source, outcome = MetadataOutcome.CORRECTED.name, verified = true,
            messageKey = key, policy = ArchiveTimestampPolicy.VERSION, slot = 0, canonical = true))))
        assertEquals(archival, library.open(library.records()
            .single { it.conversationId == saved.conversationId }).archival[0])
    }

    @Test fun oneSourceCanNeedDistinctArchivalDatesPerOccurrence() = runBlocking {
        val bytes = jpegBytes()
        val transcript = listOf(
            at("01/03/2018, 10:00", "photo.jpg (file attached)"),
            at("01/08/2021, 10:00", "photo.jpg (file attached)"),
            at("01/08/2021, 10:05", "tail one")
        ).joinToString("\n")
        val chat = library.retain(read(zip(transcript, mapOf("photo.jpg" to bytes), "shared.zip")))
        assertEquals(listOf(0, 1), chat.occurrences[0])
        assertNotEquals(chat.archivalRequest(0, 0), chat.archivalRequest(0, 1))
        val before = ArchiveMediaPreparer.fullHashOf(chat.media.single())
        val preparer = ArchiveMediaPreparer(context)
        try {
            val march = preparer.prepare(chat.archivalRequest(0, 0))
            val august = preparer.prepare(chat.archivalRequest(0, 1))
            assertEquals(MetadataOutcome.CORRECTED, march.outcome)
            assertEquals(MetadataOutcome.CORRECTED, august.outcome)
            assertEquals(chat.messages[0].epochMillis, march.selected.epochMillis)
            assertEquals(chat.messages[1].epochMillis, august.selected.epochMillis)
            assertNotEquals(march.sha256, august.sha256)
            assertNotEquals(march.file.canonicalPath, august.file.canonicalPath)
            assertEquals(chat.messages[0].epochMillis,
                MediaTimestamps.readExif(ExifInterface(march.file), zone, requireOffset = true)!!.toEpochMilli())
            assertEquals(chat.messages[1].epochMillis,
                MediaTimestamps.readExif(ExifInterface(august.file), zone, requireOffset = true)!!.toEpochMilli())
            // Every sharing route resolves the same occurrence to the same verified artifact.
            assertEquals(march.file.canonicalPath,
                preparer.prepare(chat.archivalRequest(0, 0)).file.canonicalPath)
            assertEquals(august.file.canonicalPath,
                preparer.prepare(chat.archivalRequest(0, 1)).file.canonicalPath)
            assertEquals(before, ArchiveMediaPreparer.fullHashOf(chat.media.single()))
        } finally {
            File(context.noBackupFilesDir, "archive-media").deleteRecursively()
        }
    }

    @Test fun identicalBytesUnderTwoNamesReuseOneArtifact() = runBlocking {
        val bytes = jpegBytes(0xffa05030.toInt())
        val transcript = listOf(
            at("01/03/2018, 10:00", "photo.jpg (file attached)"),
            at("01/03/2018, 10:00", "copy.jpg (file attached)"),
            at("01/03/2018, 10:05", "tail one")
        ).joinToString("\n")
        val chat = library.retain(read(zip(transcript,
            mapOf("photo.jpg" to bytes, "copy.jpg" to bytes), "same.zip")))
        assertEquals(2, chat.media.size)
        assertEquals(chat.digests[0], chat.digests[1])
        val preparer = ArchiveMediaPreparer(context)
        try {
            val first = preparer.prepare(chat.archivalRequest(0))
            val second = preparer.prepare(chat.archivalRequest(1))
            assertNotNull(first.file)
            assertEquals(first.file.canonicalPath, second.file.canonicalPath)
            assertEquals(first.sha256, second.sha256)
        } finally {
            File(context.noBackupFilesDir, "archive-media").deleteRecursively()
        }
    }

    @Test fun concurrentArchivalUpdateSurvivesMergeAndStalePublishIsRejected() = runBlocking {
        val bytes = jpegBytes()
        val saved = library.retain(read(zip(base(), mapOf("photo.jpg" to bytes), "race-base.zip")))
        val source = saved.digests.single()
        val key = messageKey(saved.messages.first { it.attachment != null })
        val archival = "b".repeat(64)

        val extended = base(listOf(
            at("01/08/2021, 10:00", "second.jpg (file attached)"),
            at("01/08/2021, 10:05", "tail one")
        ))
        val stagedExtended = read(zip(extended, mapOf("photo.jpg" to bytes, "second.jpg" to byteArrayOf(9)), "race-ext.zip"))
        val plan = library.plan(stagedExtended) as ImportPlan.Merge

        // Interleave an archival commit after plan() captured the old record, before commitMerge().
        assertTrue(record(saved, 0, archival, 1_520_000_000_000L, source, key))

        val merged = library.commitMerge(plan.record, stagedExtended, plan.alignment)
        assertEquals(archival, merged.archival[0])
        assertEquals(archival, merged.archivalDigest(0))
        assertTrue(merged.archivalOccurrences.any { it.key == key && it.archival == archival })

        // An outdated revision cannot be marked verified after the merge replaced the hash.
        assertFalse(library.publishVerified(saved.conversationId, saved.hash, "scope-1",
            checkNotNull(library.currentPublicationRevision(saved.conversationId)), "a".repeat(64)) { true }.committed)

        // A second merge planned against the pre-merge record is rejected as stale.
        val more = extended + "\n" + at("01/08/2021, 10:06", "tail two")
        val staleStaged = read(zip(more, mapOf("photo.jpg" to bytes, "second.jpg" to byteArrayOf(9)), "race-more.zip"))
        var threw = false
        try {
            library.commitMerge(plan.record, staleStaged, plan.alignment)
        } catch (_: StaleMergeException) {
            threw = true
        }
        assertTrue(threw)
        // Replanning via retain() succeeds cleanly against the authoritative revision.
        val replanned = library.retain(staleStaged)
        assertEquals(archival, replanned.archival[0])
    }

    private class TestWire(private val accountId: Long = 19L) : CloudWire {
        val stored = mutableMapOf<Long, ByteArray>()
        val rows = mutableListOf<RemoteDocument>()
        val reads = mutableListOf<Long>()
        var attempted = 0
        var stopAfterAccepted: Int? = null
        var creations = 0
        var channel: CloudDrive? = null
        override suspend fun account() = accountId
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String) =
            CloudDrive(account, -910L, marker).also { check(channel == null); channel = it; creations++ }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        var afterListing: (() -> Unit)? = null
        override suspend fun documents(drive: CloudDrive) = rows.toList().asReversed().also { afterListing?.invoke() }
        override suspend fun send(
            drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
        ): RemoteDocument {
            attempted++
            val id = rows.size + 1L
            stored[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also {
                    rows.add(it)
                    if (attempted == stopAfterAccepted) throw kotlinx.coroutines.CancellationException("Process loss")
                }
        }
        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            reads += document.messageId
            target.writeBytes(stored.getValue(document.messageId))
        }
    }

    private suspend fun connect(
        client: Client, wire: TestWire, expectedAttempts: Int, checkReady: suspend (ArchiveCoordinator, BoundDrive) -> Unit
    ) {
        val local = File(client.root, "drive-${wire.account()}").apply { mkdirs() }
        val writes = AccountWrites(wire.account(), wire, local,
            java.security.MessageDigest.getInstance("SHA-256").digest(client.root.name.toByteArray()),
            { true }, gapMillis = 1L)
        val drive = writes.open(charArrayOf(), create = writes.discover() == Discovery.Missing)
        val preferences = client.getSharedPreferences("media-sync", 0)
        var attempts = 0
        var activated = false
        try {
            ArchiveCoordinator(client, drive, Mutex()) { true }.attach { session ->
                activated = true
                assertEquals(session.scope, preferences.getString("binding", null))
                session.drain({ _, _ -> }) { key, _, transfer ->
                    attempts++
                    val id = key.substringAfterLast('/')
                    assertFalse(Library.hasCurrentReceipt(preferences, session.scope, id))
                    assertTrue(transfer()?.complete == true)
                    assertTrue(Library.hasCurrentReceipt(preferences, session.scope, id))
                }
                assertEquals(expectedAttempts, attempts)
                assertTrue(preferences.all.keys.none { it.startsWith("pending/${session.scope}/") })
                checkReady(session, drive)
            }
            assertTrue(activated)
        } finally { drive.close() }
    }

    /** Optional unchanged synthetic kit in private QA storage. No fixture ships in the app. */
    @Test fun orbitKitReopensPreparedDatesFromCleanLibrary() = runBlocking {
        val kit = File(app.filesDir, "w2t-test-kit")
        org.junit.Assume.assumeTrue(kit.isDirectory)
        val inputs = listOf("Comet.txt", "Orbit.zip", "Orbit-update.zip").map { File(kit, it) }
        assertEquals(listOf("6d7e341c24e92f6f562470c2f109bc45a989805b0ba9c390777f9a2bb780f173",
            "084a39754161fc17791f68eecb871f852f77de50d241fb623f0a7e15715c30fe",
            "1527c1d16e60608f30aa4a0f2176eaa5a8c7319973bc5a9a219f4991e9008687"),
            inputs.map { ArchiveMediaPreparer.fullHashOf(it) })
        val sources = inputs.map { file -> source(file.name) { out -> file.inputStream().use { it.copyTo(out) } } }
        val totals = listOf(0, 1, 2, 2, 1).map { index ->
            val chat = library.stage(listOf(sources[index]), if (index == 0) "Comet" else "",
                zone.id, true, null, null) {}
            staged += chat.dir
            library.retain(chat)
            library.records().sumOf { library.open(it).messages.size }
        }
        assertEquals(listOf(6, 18, 19, 19, 19), totals)
        val wire = TestWire()
        connect(context, wire, 2) { _, _ -> }
        val clean = Client().also { roots += it }
        connect(clean, wire, 0) { session, _ ->
            val local = Library(clean)
            assertEquals(2, local.records().size)
            val chat = local.openForReading(local.records().single { it.title == "Orbit" })
            assertEquals(setOf(9), chat.links.missing)
            assertEquals(4, chat.transferTargets().size)
            val dates = listOf(2, 3, 8).map { row ->
                val file = ArchivalTransfer.resolveShare(chat, ShareItem(chat.links.linked.getValue(row), row),
                    session.transport, ArchivalTransfer.boundPreparer(clean), local::acceptsTarget
                ) { snap, digest, name -> occurrenceStageFile(clean, snap, digest, name) }
                if (row == 8) w2t.save.Mp4Timestamps.readCreation(file)
                else MediaTimestamps.readExif(ExifInterface(file), zone, requireOffset = true)
            }
            assertEquals(listOf("2018-03-18T12:32:00Z", "2018-02-18T07:16:00Z",
                "2018-03-18T12:37:00Z").map { java.time.Instant.parse(it) }, dates)
        }
    }

    @Test fun endToEndUploadAndOfflineSharingPreserveDistinctOccurrences() = runBlocking {
        val transcript = listOf(
            at("12/03/2018, 14:32", "photo.jpg (file attached)"),
            at("01/08/2021, 10:00", "photo.jpg (file attached)"),
            at("01/08/2021, 10:05", "earlier.jpg (file attached)"),
            at("01/08/2021, 10:06", "PTT-20210801-WA0001.opus (file attached)"),
            at("01/08/2021, 10:07", "family memory")
        ).joinToString("\n")
        val earlier = File(context.cacheDir, "earlier.jpg").apply { writeBytes(jpegBytes(0xff770055.toInt())) }
        val capture = java.time.Instant.parse("2018-02-11T09:42:00Z")
        MediaTimestamps.writeExif(earlier, capture, zone)
        val chat = library.retain(read(zip(transcript, mapOf(
            "photo.jpg" to jpegBytes(), "earlier.jpg" to earlier.readBytes(),
            "PTT-20210801-WA0001.opus" to "synthetic voice reference".toByteArray()
        ), "e2e.zip")))
        val text = (1..6).joinToString("\n") { "02/08/2021, 11:0$it - Ben: Text memory $it" }
        suspend fun textImport(target: Library, body: String) = target.stage(
            listOf(source("${UUID.randomUUID()}.txt") { it.write(body.toByteArray()) }),
            "Text memories", zone.id, true, null, null
        ) {}
        library.retain(textImport(library, text))
        assertEquals(2, library.records().size)
        val wire = TestWire()
        val photos = mutableMapOf<Int, String>()
        val mediaIds = mutableSetOf<Long>()
        connect(context, wire, 2) { session, drive ->
            assertFalse(session.partial)
            assertFalse(session.protectUploads)
            val reopened = library.open(library.records().single { it.conversationId == chat.conversationId })
            assertEquals(4, reopened.archivalOccurrences.size)
            val inventory = drive.inventory()
            assertEquals(4, inventory.size)
            assertTrue(inventory.all { !it.encrypted })
            inventory.mapTo(mediaIds) { it.messageId }
            assertTrue(wire.reads.containsAll(mediaIds))
            assertEquals(2, drive.chats.snapshot().count { it.kind == "index-v1" })
            assertEquals(2, drive.chats.snapshot().count { it.kind == "transcript-v1" })
            assertTrue(wire.stored.values.none { it.toString(Charsets.UTF_8).contains("memory") })
            for (row in 0..2) {
                val file = ArchivalTransfer.resolveShare(
                    reopened, ShareItem(reopened.links.linked.getValue(row), row), null,
                    ArchivalTransfer.boundPreparer(context), library::acceptsTarget
                ) { snapshot, digest, name -> occurrenceStageFile(context, snapshot, digest, name) }
                assertEquals(if (row == 2) capture.toEpochMilli() else reopened.messages[row].epochMillis,
                    MediaTimestamps.readExif(ExifInterface(file), zone, requireOffset = true)!!.toEpochMilli())
                photos[row] = ArchiveMediaPreparer.fullHashOf(file)
            }
            assertNotEquals(photos[0], photos[1])
        }
        val initialSends = wire.attempted
        assertEquals(9, initialSends) // one channel seal + four media + two transcripts + two indices
        val fresh = Client().also { roots += it }
        assertTrue(Library(fresh).allRecords().isEmpty())
        wire.reads.clear()
        repeat(2) { pass ->
            connect(fresh, wire, 0) { session, drive ->
                assertFalse(session.partial)
                val local = Library(fresh)
                val records = local.records()
                assertEquals(2, records.size)
                val restored = local.openForReading(records.single { it.title == title })
                assertEquals(chat.conversationId, restored.conversationId)
                assertEquals(4, restored.archivalOccurrences.size)
                assertEquals(4, restored.links.linked.size)
                assertTrue(restored.messages.any { it.text.contains("family memory") })
                val textRecord = records.single { it.title == "Text memories" }
                assertTrue(local.open(textRecord).messages.any { it.text.contains("Text memory 6") })
                assertFalse(local.needsArchive(textRecord, session.scope, false))
                assertTrue(catalog(fresh, local, emptyList(), drive.inventory()).rows.all {
                    it.chat?.conversationId == restored.conversationId && it.backup != null
                })
                assertEquals(initialSends, wire.attempted)
                assertTrue(wire.reads.none { it in mediaIds })
                assertTrue(restored.media.none { it.exists() })
                if (pass == 1) {
                    val file = ArchivalTransfer.resolveShare(
                        restored, ShareItem(restored.links.linked.getValue(0), 0), session.transport,
                        ArchivalTransfer.boundPreparer(fresh), local::acceptsTarget
                    ) { snapshot, digest, name -> occurrenceStageFile(fresh, snapshot, digest, name) }
                    assertEquals(photos.getValue(0), ArchiveMediaPreparer.fullHashOf(file))
                    assertEquals(restored.messages[0].epochMillis,
                        MediaTimestamps.readExif(ExifInterface(file), zone, requireOffset = true)!!.toEpochMilli())
                    assertEquals(1, wire.reads.count { it in mediaIds })
                    val extended = text.lines().drop(1).joinToString("\n") + "\n02/08/2021, 11:07 - Ben: Another"
                    val merged = local.retain(textImport(local, extended))
                    assertEquals(textRecord.conversationId, merged.conversationId)
                    assertEquals(7, merged.messages.size)
                    assertFalse(Library.hasCurrentReceipt(fresh.getSharedPreferences("media-sync", 0),
                        session.scope, merged.conversationId))
                }
            }
        }
        connect(fresh, wire, 1) { _, drive ->
            assertEquals(initialSends + 2, wire.attempted)
            assertEquals(1, wire.creations)
            val local = Library(fresh)
            val next = text + "\n02/08/2021, 11:07 - Ben: Another\n02/08/2021, 11:08 - Ben: Offline edit"
            val edit = local.retain(textImport(local, next))
            assertEquals(8, edit.messages.size)
            val index = ConversationIndex(drive.chats, File(fresh.cacheDir, "deletion"))
            assertTrue(index.markDeleted(edit.conversationId))
        }
        val afterDeletion = wire.attempted
        connect(fresh, wire, 0) { session, _ ->
            assertTrue(session.partial)
            val local = Library(fresh)
            assertEquals(1, local.records().size)
            val trash = local.trashedRecords().single()
            assertTrue(local.restoreTrash(trash.conversationId))
            assertTrue(local.open(local.records().single { it.title == "Text memories" })
                .messages.any { it.text.contains("Offline edit") })
        }
        connect(fresh, wire, 0) { _, _ -> assertEquals(afterDeletion, wire.attempted) }
        val saved = Library(fresh).let { l -> l.open(l.records().single { it.title == title }) }
        connect(fresh, TestWire(20L), 0) { _, _ ->
            assertTrue(Library(fresh).records().isEmpty())
            assertFalse(Library(fresh).acceptsTarget(saved, saved.media.first()))
        }
    }

    @Test fun pendingComparisonAndReaderDoNotFollowAnAccountSwitch() = runBlocking {
        val first = TestWire(31L)
        val second = TestWire(32L)
        val prefs = context.getSharedPreferences("media-sync", 0)
        val original = (1..5).joinToString("\n") { "12/03/2018, 14:3$it - Dana: Entry $it" }
        val draft = (1..5).joinToString("\n") { "18/04/2019, 12:0$it - Maya: Draft $it" }
        val saved = library.commitNew(read(source("base.txt") { it.write(original.toByteArray()) }))
        lateinit var previous: Record
        lateinit var review: Snapshot
        lateinit var owner: String
        connect(context, first, 1) { session, _ ->
            owner = session.scope
            previous = library.records().single()
            assertTrue(Library.hasCurrentReceipt(prefs, owner, saved.conversationId))
            review = read(source("review.txt") { it.write(draft.toByteArray()) })
            val candidates = (library.plan(review) as ImportPlan.Review).candidates
            assertEquals(listOf(saved.conversationId), candidates.map { it.record.conversationId })
            library.rememberReview(review, candidates)
        }
        val sent = first.attempted
        connect(context, second, 0) { session, _ ->
            val restarted = Library(context)
            restarted.cleanInterruptedImports()
            assertTrue(restarted.records().isEmpty())
            assertTrue(restarted.trashedRecords().isEmpty())
            assertFalse(Library.hasCurrentReceipt(prefs, owner, saved.conversationId))
            assertFalse(Library.hasCurrentReceipt(prefs, session.scope, saved.conversationId))
            assertTrue("A different account must not inherit the pending comparison",
                restarted.restorePendingReview() == null)
            assertTrue("The owner must still be able to resume the comparison", review.transcript.isFile)
            assertTrue("A retained row must be rejected at reader entry",
                runCatching { restarted.openForReading(previous) }.isFailure)
            assertEquals(1, second.attempted) // account seal only
        }
        connect(context, first, 0) { session, _ ->
            val restarted = Library(context)
            val pending = requireNotNull(restarted.restorePendingReview())
            assertEquals(draft, pending.first.transcript.readText())
            assertEquals(saved.conversationId, pending.second.single().record.conversationId)
            assertEquals(original, restarted.openForReading(restarted.records().single()).transcript.readText())
            assertTrue(Library.hasCurrentReceipt(prefs, session.scope, saved.conversationId))
            assertEquals(sent, first.attempted)
        }
    }

    @Test fun incompleteListingsSuspendOnlyAffectedReceiptsWithoutReuploadingLocalData() = runBlocking {
        val wire = TestWire(34L)
        val prefs = context.getSharedPreferences("media-sync", 0)
        val message = (1..5).joinToString("\n") { "11/05/2020, 14:2$it - Lea: Missing $it" }
        val chat = library.commitNew(read(source("first.txt") { it.write(message.toByteArray()) }))
        connect(context, wire, 1) { _, drive ->
            assertEquals(2, drive.chats.snapshot().size)
        }
        // The first conversation is the only one on this drive besides its channel seal.
        val objects = wire.rows.drop(1)
        assertEquals(2, objects.size)
        val second = library.commitNew(read(source("second.txt") {
            it.write(message.replace("Lea: Missing", "Tal: Present").toByteArray())
        }))
        connect(context, wire, 1) { _, _ -> }
        val sent = wire.attempted
        for (missing in objects) {
            val position = wire.rows.indexOf(missing)
            wire.rows.removeAt(position)
            connect(context, wire, 0) { session, _ ->
                assertTrue(session.partial)
                assertFalse(Library.hasCurrentReceipt(prefs, session.scope, chat.conversationId))
                assertTrue(Library.hasCurrentReceipt(prefs, session.scope, second.conversationId))
                val record = library.records().single { it.conversationId == chat.conversationId }
                assertEquals(message, library.openForReading(record).transcript.readText())
                assertEquals(sent, wire.attempted)
            }
            wire.rows.add(position, missing)
            connect(context, wire, 0) { session, _ ->
                assertFalse(session.partial)
                assertTrue(Library.hasCurrentReceipt(prefs, session.scope, chat.conversationId))
                assertTrue(Library.hasCurrentReceipt(prefs, session.scope, second.conversationId))
                assertEquals(sent, wire.attempted)
            }
        }
    }

    @Test fun interruptedActivationCannotAdoptOfflineDataOrDrainToAnotherOwner() = runBlocking {
        val wire = TestWire(33L)
        val prefs = context.getSharedPreferences("media-sync", 0)
        val message = (1..5).joinToString("\n") { "10/11/2020, 18:2$it - Noa: Local $it" }
        val saved = library.commitNew(read(source("local.txt") { it.write(message.toByteArray()) }))
        val local = File(context.root, "interrupted").apply { mkdirs() }
        val writes = AccountWrites(wire.account(), wire, local, ByteArray(32) { it.toByte() },
            { true }, gapMillis = 1L)
        val drive = writes.open(charArrayOf(), create = true)
        try {
            var active = true
            val coordinator = ArchiveCoordinator(context, drive, Mutex()) { active }
            wire.afterListing = { active = false }
            val result = runCatching { coordinator.attach { error("Account changed before activation") } }
            assertTrue(result.isFailure)
            coordinator.drain({ _, _ -> }) { _, _, _ -> error("Inactive session drained") }
            assertFalse(prefs.contains("binding"))
            assertFalse(prefs.contains("pending/${coordinator.scope}/${saved.conversationId}"))
            assertFalse(Library.hasCurrentReceipt(prefs, coordinator.scope, saved.conversationId))
            assertEquals(1, wire.attempted)
            assertEquals(message, library.openForReading(library.records().single()).transcript.readText())
        } finally { drive.close() }
        wire.afterListing = null
        connect(context, wire, 1) { session, _ ->
            assertTrue(Library.hasCurrentReceipt(prefs, session.scope, saved.conversationId))
            assertEquals(3, wire.attempted)
        }
    }

    @Test fun lostMediaFencesOnlyThatChatAndRecoveringTheObjectDoesNotEchoUploads() = runBlocking {
        val wire = TestWire(44L)
        val chat = library.commitNew(read(zip(base(), mapOf("photo.jpg" to jpegBytes()))))
        lateinit var item: w2t.cloud.BackupObject
        connect(context, wire, 1) { _, drive -> item = drive.inventory().single() }
        val sends = wire.attempted
        val position = wire.rows.indexOfFirst { it.messageId == item.messageId }
        val media = wire.rows.removeAt(position)
        wire.reads.clear()
        val cold = Client().also { roots += it }
        for (client in listOf(context, cold)) {
            val prefs = client.getSharedPreferences("media-sync", 0)
            connect(client, wire, 0) { session, _ ->
                assertTrue(session.partial)
                assertFalse(Library.hasCurrentReceipt(prefs, session.scope, chat.conversationId))
                assertEquals(setOf(item.file.sha256),
                    prefs.getStringSet("missing/${session.scope}/${chat.conversationId}", null))
                val local = Library(client)
                val copy = local.openForReading(local.records().single())
                assertEquals(base(), copy.transcript.readText())
                if (client === context) assertTrue(copy.media.single().isFile)
            }
        }
        wire.rows.add(position, media.copy(sizeBytes = media.sizeBytes + 1))
        connect(cold, wire, 0) { session, _ -> assertTrue(session.partial) }
        wire.rows[position] = media.copy(uniqueFileId = "replaced")
        connect(cold, wire, 0) { session, _ -> assertTrue(session.partial) }
        wire.rows[position] = media
        for (client in listOf(context, cold)) {
            connect(client, wire, 0) { session, _ ->
                assertFalse(session.partial)
                assertTrue(Library.hasCurrentReceipt(client.getSharedPreferences("media-sync", 0),
                    session.scope, chat.conversationId))
                assertTrue(session.transport.verifiedMedia(item.file.sha256))
            }
        }
        assertEquals(sends, wire.attempted)
        assertFalse(item.messageId in wire.reads)
    }

    @Test fun signedOutImportsSurviveRestartWithoutFollowingDifferentAccount() = runBlocking {
        val first = TestWire(41L)
        val second = TestWire(42L)
        val prefs = context.getSharedPreferences("media-sync", 0)
        connect(context, first, 0) { session, _ ->
            // Simulate the durable state after AccountSession.signOut and process loss.
            assertTrue(prefs.edit().putString("signed-out-scope", session.scope)
                .remove("resume").remove("binding").commit())
        }
        val photo = library.commitNew(read(zip(base(), mapOf("photo.jpg" to jpegBytes()))))
        val text = library.commitNew(read(source("notes.txt") {
            it.write("01/04/2019, 15:32 - Ori: Signed out".toByteArray())
        }))
        val restarted = Library(context)
        val ids = setOf(photo.conversationId, text.conversationId)
        assertEquals(ids, restarted.records().map { it.conversationId }.toSet())
        connect(context, second, 0) { _, _ ->
            assertTrue(restarted.records().isEmpty())
            assertEquals(1, second.attempted)
        }
        connect(context, first, 2) { session, _ ->
            assertEquals(ids, restarted.records().map { it.conversationId }.toSet())
            assertTrue(ids.all { Library.hasCurrentReceipt(prefs, session.scope, it) })
            assertTrue(prefs.edit().remove("resume").commit())
        }
        val paused = library.commitNew(read(source("paused.txt") {
            it.write("12/05/2021, 18:20 - Maya: Paused".toByteArray())
        }))
        connect(context, first, 1) { session, _ ->
            assertTrue(Library.hasCurrentReceipt(prefs, session.scope, paused.conversationId))
            assertEquals(1, first.creations)
        }
        connect(context, second, 0) { _, _ ->
            assertTrue(Library(context).records().isEmpty())
            assertEquals(1, second.attempted)
        }
    }

    @Test fun resumeAfterAcceptedIncrementalIndexDoesNotResendOrReplaceLocalChanges() = runBlocking {
        val wire = TestWire(51L)
        val history = (1..8).map { "13/05/2018, 14:0$it - Dana: Note $it" }
        suspend fun addRows(size: Int) = library.retain(read(source("family.txt") {
            it.write(history.take(size).joinToString("\n").toByteArray())
        }))
        val initial = addRows(6)
        connect(context, wire, 1) { _, _ -> }
        assertEquals(initial.conversationId, addRows(8).conversationId)
        wire.stopAfterAccepted = wire.attempted + 2
        val stopped = runCatching { connect(context, wire, 1) { _, _ -> error("Expected interruption") } }
        assertTrue(stopped.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(5, wire.attempted)
        wire.stopAfterAccepted = null
        connect(context, wire, 1) { session, _ ->
            assertFalse(session.partial)
            assertEquals(8, library.openForReading(library.records().single()).messages.size)
            assertEquals(5, wire.attempted)
        }
        connect(context, wire, 0) { _, _ -> assertEquals(5, wire.attempted) }
    }

    @After fun cleanup() {
        roots.forEach { it.dispose() }
        uris.forEach { context.contentResolver.delete(it, null, null) }
    }
}
