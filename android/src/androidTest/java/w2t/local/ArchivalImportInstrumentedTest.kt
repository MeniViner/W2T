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
import w2t.cloud.AccountWrites
import w2t.cloud.ArchivalTransfer
import w2t.cloud.ArchivalTransport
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
    private val context = ApplicationProvider.getApplicationContext<Context>()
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

        val collision = library.retain(read(zip(base(), mapOf("photo.jpg" to byteArrayOf(2, 2)), "two.zip")))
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
        val key = messageKey(saved.messages.first { it.attachment != null })
        assertTrue(record(saved, 0, archival, 1_700_000_000_000L, source, key))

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
        assertFalse(library.publishVerified(saved.conversationId, saved.hash, "scope-1").committed)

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

    @Test fun endToEndUploadAndOfflineSharingPreserveDistinctOccurrences() = runBlocking {
        val bytes = jpegBytes()
        val transcript = listOf(
            at("01/03/2018, 10:00", "photo.jpg (file attached)"),
            at("01/08/2021, 10:00", "photo.jpg (file attached)"),
            at("01/08/2021, 10:05", "tail one")
        ).joinToString("\n")
        val chat = library.retain(read(zip(transcript, mapOf("photo.jpg" to bytes), "e2e.zip")))
        val driveDir = File(context.noBackupFilesDir, "drive-test-${UUID.randomUUID()}").apply { mkdirs() }
        val wire = object : CloudWire {
            val stored = mutableMapOf<Long, ByteArray>()
            val rows = mutableListOf<RemoteDocument>()
            var channel: CloudDrive? = null
            override suspend fun account() = 19L
            override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
            override suspend fun create(account: Long, marker: String) =
                CloudDrive(account, -910L, marker).also { channel = it }
            override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
            override suspend fun documents(drive: CloudDrive) = rows.toList().asReversed()
            override suspend fun send(
                drive: CloudDrive, file: File, caption: String,
                onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
            ): RemoteDocument {
                val id = rows.size + 1L
                stored[id] = file.readBytes()
                return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                    "application/octet-stream", file.length(), caption, 1).also { rows.add(it) }
            }
            override suspend fun download(
                drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
            ) {
                target.writeBytes(stored.getValue(document.messageId))
            }
        }
        val drive = AccountWrites(19L, wire, driveDir, ByteArray(32) { it.toByte() }, { true }, gapMillis = 1L)
            .open(charArrayOf(), create = true)
        val transport = object : ArchivalTransport {
            override suspend fun inventory() = drive.inventory()
            override suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?) =
                drive.syncMedia(source, digest, encrypted, originalMillis)
            override suspend fun checkMedia(digest: String) = drive.checkMedia(digest)
            override suspend fun restoreMedia(digest: String, target: File) = drive.restoreMedia(digest, target)
        }
        fun stageFile(s: Snapshot, digest: String, name: String) =
            File(context.cacheDir, "chat-media/${s.dir.name}/.occurrences/$digest/$name")
        try {
            val result = ArchivalTransfer.syncConversation(
                snapshot = chat, encrypted = false, transport = transport,
                preparer = ArchivalTransfer.boundPreparer(context),
                acceptsTarget = library::acceptsTarget,
                occurrenceStageFile = ::stageFile,
                isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
                recordArchival = library::recordArchival,
                publishVerified = { id, rev -> library.publishVerified(id, rev, "scope-e2e") }
            )
            assertTrue(result.complete)
            val reopened = library.open(library.records().single { it.conversationId == chat.conversationId })
            assertEquals(2, reopened.archivalOccurrences.size)
            val marchFile = ArchivalTransfer.resolveShare(
                reopened, ShareItem(0, 0), null, ArchivalTransfer.boundPreparer(context),
                library::acceptsTarget, ::stageFile
            )
            val augustFile = ArchivalTransfer.resolveShare(
                reopened, ShareItem(0, 1), null, ArchivalTransfer.boundPreparer(context),
                library::acceptsTarget, ::stageFile
            )
            assertEquals(reopened.messages[0].epochMillis,
                MediaTimestamps.readExif(ExifInterface(marchFile), zone, requireOffset = true)!!.toEpochMilli())
            assertEquals(reopened.messages[1].epochMillis,
                MediaTimestamps.readExif(ExifInterface(augustFile), zone, requireOffset = true)!!.toEpochMilli())
            assertNotEquals(ArchiveMediaPreparer.fullHashOf(marchFile), ArchiveMediaPreparer.fullHashOf(augustFile))
        } finally {
            drive.close()
            driveDir.deleteRecursively()
        }
    }

    @After fun cleanup() {
        File(context.noBackupFilesDir, "archive-media").deleteRecursively()
        staged.forEach { it.deleteRecursively() }
        val prefs = context.getSharedPreferences("media-sync", 0)
        for (record in library.records()) {
            if (!record.title.startsWith(title) && record.aliases().none { it.startsWith(title) }) continue
            val id = record.conversationId
            record.dir.deleteRecursively()
            prefs.edit().remove("verified/$id").remove("published/$id").remove("before-setup/$id").apply()
            for (key in prefs.all.keys.filter { it.endsWith("/$id") || it.startsWith("local-removed/$id/") }) {
                prefs.edit().remove(key).apply()
            }
        }
        uris.forEach { context.contentResolver.delete(it, null, null) }
    }
}
