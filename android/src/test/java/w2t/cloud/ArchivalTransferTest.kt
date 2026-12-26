package w2t.cloud

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery
import w2t.local.ArchivalOccurrence
import w2t.local.ArchivalRecord
import w2t.local.Library
import w2t.local.Snapshot
import w2t.local.archivalTarget
import w2t.local.messageKey
import w2t.local.pinnedOccurrence
import w2t.save.ArchiveTimestamp
import w2t.save.ArchiveTimestampPolicy
import w2t.save.MediaTimestamps
import w2t.save.MetadataOutcome
import w2t.save.PrepareRequest
import w2t.save.PreparedMedia
import w2t.save.TimestampOrigin
import w2t.save.TimestampPrecision
import w2t.save.isCompatibleArtifact

/**
 * End-to-end host tests against the production [ArchivalTransfer] orchestrator and a real
 * [BoundDrive] over a controlled fake [CloudWire].
 */
class ArchivalTransferTest {
    private val temp = Files.createTempDirectory("w2t-transfer-test").toFile()
    private val libraryDir = File(temp, "library/chat-1").apply { mkdirs() }
    private val cacheDir = File(temp, "cache/chat-1").apply { mkdirs() }
    private val prepDir = File(temp, "archive-media").apply { mkdirs() }
    private val driveDir = File(temp, "drive").apply { mkdirs() }

    private val march2018 = 1_520_000_000_000L
    private val august2021 = 1_627_776_000_000L
    private val feb2018 = 1_517_600_000_000L

    @After fun clean() {
        temp.deleteRecursively()
    }

    private fun photoMessage(time: String, epoch: Long?, name: String = "Media/photo.jpg") =
        ChatMessage("Dana", "$name (file attached)", time, epoch, name)

    private fun snapshot(
        messages: List<ChatMessage>,
        media: List<File>,
        paths: List<String>,
        digests: List<String>,
        hash: String = "rev-1",
        archival: List<String> = emptyList(),
        archivalTimes: List<Long> = emptyList(),
        archivalOrigins: List<String> = emptyList(),
        occurrences: List<ArchivalOccurrence> = emptyList()
    ) = Snapshot(
        dir = libraryDir, title = "Dana", zone = "Asia/Jerusalem", dayFirst = true,
        transcript = File(libraryDir, "_chat.txt").apply { writeText("stub") },
        media = media, hash = hash, created = 1L, messages = messages, paths = paths,
        skipped = emptyList(), digests = digests, conversationId = "chat-1",
        aliases = listOf("Dana"), archival = archival, archivalTimes = archivalTimes,
        archivalOrigins = archivalOrigins, archivalOccurrences = occurrences
    )

    private fun transportOf(drive: BoundDrive): ArchivalTransport = object : ArchivalTransport {
        override suspend fun inventory() = drive.inventory()
        override suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?) =
            drive.syncMedia(source, digest, encrypted, originalMillis)
        override suspend fun checkMedia(digest: String) = drive.checkMedia(digest)
        override suspend fun restoreMedia(digest: String, target: File) = drive.restoreMedia(digest, target)
    }

    private fun openDrive(wire: CloudWire): BoundDrive = runBlocking {
        val writes = AccountWrites(19L, wire, driveDir, ByteArray(32) { it.toByte() }, { true }, gapMillis = 1L)
        writes.open(charArrayOf(), create = true)
    }

    private fun stageFile(chat: Snapshot, digest: String, name: String): File =
        File(cacheDir, ".occurrences/$digest/$name")

    /**
     * Deterministic preparer matching [ArchiveMediaPreparer] semantics on the host JVM:
     * preserves [captureByDigest] when present, otherwise writes distinct bytes per selected
     * message instant, and preserves provenance via [isCompatibleArtifact] on known artifacts.
     */
    private class HostPreparer(
        private val root: File,
        private val captureByDigest: Map<String, Long> = emptyMap(),
        private val failWith: String? = null
    ) : ArchivalPreparerPort {
        private val preparedIndex = mutableMapOf<String, PreparedMedia>()

        override fun prepare(request: PrepareRequest): PreparedMedia {
            if (!request.source.isFile) {
                return PreparedMedia(
                    request.source, request.name, request.sourceDigest, 0L, request.mime,
                    request.source.path, null,
                    ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, request.zone, false),
                    null, MetadataOutcome.FAILED, verified = false, failure = "SOURCE_UNAVAILABLE",
                    format = MediaTimestamps.Format.EXIF, sourceDigest = request.sourceDigest,
                    occurrenceKey = request.occurrenceKey
                )
            }
            val zone = ZoneId.of(request.zone)
            val actual = fullHash(request.source)
            request.known.firstOrNull { it.sha256.length == 64 && it.sha256 == actual }?.let { known ->
                if (isCompatibleArtifact(known, request, zone)) {
                    return PreparedMedia(
                        request.source, request.name, actual, request.source.length(), request.mime,
                        request.source.path, null, known.selected, known.embeddedMillis, known.outcome,
                        known.verified, known.failure, MediaTimestamps.Format.EXIF,
                        request.sourceDigest.takeIf { it == actual }.orEmpty(), request.occurrenceKey, known.policy
                    )
                }
                return PreparedMedia(
                    request.source, request.name, actual, request.source.length(), request.mime,
                    request.source.path, null,
                    ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, request.zone, false),
                    null, MetadataOutcome.FAILED, verified = false, failure = "SOURCE_CHANGED",
                    format = MediaTimestamps.Format.EXIF, sourceDigest = request.sourceDigest,
                    occurrenceKey = request.occurrenceKey
                )
            }
            if (request.sourceDigest.length == 64 && actual != request.sourceDigest) {
                return PreparedMedia(
                    request.source, request.name, actual, request.source.length(), request.mime,
                    request.source.path, null,
                    ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, request.zone, false),
                    null, MetadataOutcome.FAILED, verified = false, failure = "SOURCE_CHANGED",
                    format = MediaTimestamps.Format.EXIF, sourceDigest = request.sourceDigest,
                    occurrenceKey = request.occurrenceKey
                )
            }
            val capture = captureByDigest[actual]
            val selected = ArchiveTimestampPolicy.select(
                capture, capture != null, request.messageMillis, request.precision, zone.id
            )
            if (selected.origin != TimestampOrigin.MESSAGE) {
                return PreparedMedia(
                    request.source, request.name, actual, request.source.length(), request.mime,
                    request.source.path, capture, selected, capture,
                    if (selected.origin == TimestampOrigin.CAPTURE) MetadataOutcome.PRESERVED else MetadataOutcome.UNSUPPORTED,
                    verified = selected.origin == TimestampOrigin.CAPTURE, format = MediaTimestamps.Format.EXIF,
                    sourceDigest = actual, occurrenceKey = request.occurrenceKey
                )
            }
            if (failWith != null) {
                return PreparedMedia(
                    request.source, request.name, actual, request.source.length(), request.mime,
                    request.source.path, null, selected, null, MetadataOutcome.FAILED, verified = false,
                    failure = failWith, format = MediaTimestamps.Format.EXIF,
                    sourceDigest = actual, occurrenceKey = request.occurrenceKey
                )
            }
            val key = "$actual:${selected.epochMillis}:${selected.zone}"
            preparedIndex[key]?.takeIf { it.file.isFile }?.let { return it }
            val outDir = File(root, "${selected.epochMillis}-${actual.take(8)}").apply { mkdirs() }
            val outFile = File(outDir, request.name)
            outFile.writeBytes(request.source.readBytes() + "|ts=${selected.epochMillis}".toByteArray())
            val outDigest = fullHash(outFile)
            return PreparedMedia(
                outFile, request.name, outDigest, outFile.length(), request.mime, request.source.path,
                null, selected, selected.epochMillis, MetadataOutcome.CORRECTED, verified = true,
                failure = null, format = MediaTimestamps.Format.EXIF, sourceDigest = actual,
                occurrenceKey = request.occurrenceKey
            ).also { preparedIndex[key] = it }
        }

        override fun findPrepared(request: PrepareRequest): PreparedMedia? {
            val epoch = request.expected?.epochMillis ?: request.messageMillis ?: return null
            return preparedIndex["${request.sourceDigest}:$epoch:${request.zone}"]?.takeIf { it.file.isFile }
        }
    }

    private class FakeCloudWire : CloudWire {
        val bytes = mutableMapOf<Long, ByteArray>()
        val rows = mutableListOf<RemoteDocument>()
        private var channel: CloudDrive? = null
        var sendCount = 0
        var downloadCount = 0
        var failNextSend = false
        var failNextDownload = false

        override suspend fun account() = 19L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String): CloudDrive {
            check(channel == null)
            return CloudDrive(account, -910L, marker).also { channel = it }
        }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        override suspend fun documents(drive: CloudDrive) = rows.toList().asReversed()

        override suspend fun send(
            drive: CloudDrive, file: File, caption: String, onPending: suspend (Long) -> Unit,
            progress: (Long, Long) -> Unit
        ): RemoteDocument {
            verify(drive)
            if (failNextSend) {
                failNextSend = false
                throw IOException("simulated send failure")
            }
            sendCount++
            val id = rows.size + 1L
            bytes[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { rows.add(it) }
        }

        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            verify(drive)
            if (failNextDownload) {
                failNextDownload = false
                throw IOException("simulated download failure")
            }
            downloadCount++
            target.writeBytes(bytes.getValue(document.messageId))
        }
    }

    @Test fun cachedFirstOccurrenceCannotCertifyTheChatOrStarveTheRest() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeText("photo") }
        val chat = snapshot(listOf(photoMessage("01/03/2018, 10:00", march2018),
            photoMessage("01/08/2021, 10:00", august2021)), listOf(photo),
            listOf("Media/photo.jpg"), listOf(fullHash(photo)))
        val drive = openDrive(FakeCloudWire())
        val delegate = transportOf(drive)
        var attempts = 0
        val transport = object : ArchivalTransport by delegate {
            override suspend fun checkMedia(digest: String) {
                if (++attempts == 1) throw w2t.drive.ReadbackUnavailable()
                delegate.checkMedia(digest)
            }
        }
        val saved = mutableListOf<ArchivalRecord>()
        try {
            val failure = runCatching {
                ArchivalTransfer.syncConversation(chat, false, transport, HostPreparer(prepDir),
                    { _, _ -> true }, ::stageFile, { _, _ -> false }, { false },
                    { _, _, rows -> saved.addAll(rows); true }, { _, _ -> error("premature publication") })
            }.exceptionOrNull()
            assertTrue(failure is w2t.drive.ReadbackUnavailable)
            assertEquals(2, attempts)
            assertEquals(1, saved.size)
            assertEquals(2, drive.inventory().size)
        } finally { drive.close() }
        Unit
    }

    @Test fun scenarioA_sameSourceTwoDistinctMessageDatesUploadVerifyAndRestoreIndependently() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeBytes("raw-jpeg-bytes".toByteArray()) }
        val sourceDigest = fullHash(photo)
        val msgMarch = photoMessage("01/03/2018, 10:00", march2018)
        val msgAugust = photoMessage("01/08/2021, 10:00", august2021)
        val chat = snapshot(listOf(msgMarch, msgAugust), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val preparer = HostPreparer(prepDir)
        val persisted = mutableListOf<ArchivalRecord>()
        val progressSteps = mutableListOf<Pair<Int, Int>>()
        var published = false

        val result = ArchivalTransfer.syncConversation(
            snapshot = chat,
            encrypted = false,
            transport = transportOf(drive),
            preparer = preparer,
            acceptsTarget = { _, _ -> true },
            occurrenceStageFile = ::stageFile,
            isLocalRemoved = { _, _ -> false },
            isRemoteRemoved = { false },
            recordArchival = { _, _, entries -> persisted.addAll(entries); true },
            publishVerified = { _, _ -> published = true; Library.PublishOutcome(true, true) },
            onProgress = { v, t -> progressSteps += v to t }
        )

        assertTrue(result.complete)
        assertTrue(published)
        // 1 anchor doc during openDrive + 2 distinct archival objects for March 2018 and August 2021.
        assertEquals(3, wire.sendCount)
        assertEquals(2, wire.downloadCount) // independent checkMedia for both new objects
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progressSteps)
        assertEquals(2, persisted.size)
        val marchRec = persisted.single { it.messageKey == messageKey(msgMarch) }
        val augustRec = persisted.single { it.messageKey == messageKey(msgAugust) }
        assertNotEquals(marchRec.sha256, augustRec.sha256)
        assertEquals(march2018, marchRec.epochMillis)
        assertEquals(august2021, augustRec.epochMillis)

        // Rebuild snapshot after simulated restart and local eviction, leaving only occurrence A cached at photo.jpg.
        val occurrences = persisted.map {
            ArchivalOccurrence(it.messageKey, it.slot, it.sourceDigest, it.sha256, it.epochMillis,
                it.origin, it.precision, it.zone, it.embeddedMillis, it.outcome, it.verified,
                it.failure, it.policy, it.offsetPresent)
        }
        val reopened = snapshot(
            listOf(msgMarch, msgAugust), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest),
            archival = listOf(marchRec.sha256), archivalTimes = listOf(march2018),
            archivalOrigins = listOf(TimestampOrigin.MESSAGE.name), occurrences = occurrences
        )
        assertEquals(marchRec.sha256, reopened.archivalTarget(0, 0)?.digest)
        assertEquals(augustRec.sha256, reopened.archivalTarget(0, 1)?.digest)

        // Evict local cache and delete archive-media so resolution must fetch from BoundDrive.
        assertTrue(photo.delete())
        prepDir.deleteRecursively()
        val freshPreparer = HostPreparer(prepDir)
        val restoredMarch = ArchivalTransfer.resolveShare(
            reopened, ShareItem(0, 0), transportOf(drive), freshPreparer, { _, _ -> true }, ::stageFile
        )
        assertEquals(marchRec.sha256, fullHash(restoredMarch))
        assertTrue(photo.isFile)
        assertEquals(marchRec.sha256, fullHash(photo))

        // Now share occurrence B while photo.jpg holds occurrence A's bytes: must NOT overwrite photo.jpg!
        val restoredAugust = ArchivalTransfer.resolveShare(
            reopened, ShareItem(0, 1), transportOf(drive), freshPreparer, { _, _ -> true }, ::stageFile
        )
        assertEquals(augustRec.sha256, fullHash(restoredAugust))
        assertEquals(marchRec.sha256, fullHash(photo))
        assertNotEquals(photo.canonicalPath, restoredAugust.canonicalPath)
        drive.close()
    }

    @Test fun scenarioB_reliableOriginalCaptureDeduplicatesToOneRemoteObject() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeBytes("camera-jpeg".toByteArray()) }
        val sourceDigest = fullHash(photo)
        val msgMarch = photoMessage("01/03/2018, 10:00", march2018)
        val msgAugust = photoMessage("01/08/2021, 10:00", august2021)
        val chat = snapshot(listOf(msgMarch, msgAugust), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val preparer = HostPreparer(prepDir, captureByDigest = mapOf(sourceDigest to feb2018))
        val persisted = mutableListOf<ArchivalRecord>()
        val progressSteps = mutableListOf<Pair<Int, Int>>()

        val result = ArchivalTransfer.syncConversation(
            snapshot = chat, encrypted = false, transport = transportOf(drive), preparer = preparer,
            acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
            isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
            recordArchival = { _, _, entries -> persisted.addAll(entries); true },
            publishVerified = { _, _ -> Library.PublishOutcome(true, true) },
            onProgress = { v, t -> progressSteps += v to t }
        )

        assertTrue(result.complete)
        // 1 anchor doc + 1 compatible preserved capture object (not 2!).
        assertEquals(2, wire.sendCount)
        assertEquals(1, wire.downloadCount)
        assertEquals(listOf(0 to 1, 1 to 1), progressSteps)
        assertEquals(2, persisted.size)
        assertTrue(persisted.all { it.sha256 == sourceDigest && it.origin == TimestampOrigin.CAPTURE.name && it.epochMillis == feb2018 })
        assertEquals(march2018, chat.messages[0].epochMillis)
        assertEquals(august2021, chat.messages[1].epochMillis)
        drive.close()
    }

    @Test fun plaintextDoesNotSatisfyProtectedPublication() = runBlocking {
        val source = File(libraryDir, "photo.jpg").apply { writeText("synthetic") }
        val digest = fullHash(source)
        val chat = snapshot(listOf(photoMessage("01/03/2018, 10:00", march2018)),
            listOf(source), listOf("Media/photo.jpg"), listOf(digest))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        drive.syncMedia(source, digest, encrypted = false)
        val before = wire.sendCount
        val result = ArchivalTransfer.syncConversation(
            chat, true, transportOf(drive), HostPreparer(prepDir, captureByDigest = mapOf(digest to feb2018)),
            { _, _ -> true }, ::stageFile, { _, _ -> false }, { false },
            { _, _, _ -> error("must not record success") }, { _, _ -> error("must not publish") }
        )
        assertFalse(result.complete)
        assertTrue(result.keepPending)
        assertEquals(before, wire.sendCount)
        drive.close()
    }

    @Test fun staleRowCannotSilentlyResolveCanonicalOccurrence() = runBlocking {
        val source = File(libraryDir, "photo.jpg").apply { writeText("synthetic") }
        val chat = snapshot(listOf(photoMessage("01/03/2018, 10:00", march2018)),
            listOf(source), listOf("Media/photo.jpg"), listOf(fullHash(source)))
        val result = runCatching {
            ArchivalTransfer.resolveShare(chat, ShareItem(0, 3), null, HostPreparer(prepDir),
                { _, _ -> true }, ::stageFile)
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun scenarioC_remoteOnlyIncrementalImportAvoidsHistoricalDownloadAndReupload() = runBlocking {
        val first = File(libraryDir, "first.jpg").apply { writeBytes("first-jpeg".toByteArray()) }
        val firstSource = fullHash(first)
        val msg1 = photoMessage("01/03/2018, 10:00", march2018, "Media/first.jpg")
        val initial = snapshot(listOf(msg1), listOf(first), listOf("Media/first.jpg"), listOf(firstSource))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val preparer = HostPreparer(prepDir)
        val persisted = mutableListOf<ArchivalRecord>()

        ArchivalTransfer.syncConversation(
            snapshot = initial, encrypted = false, transport = transportOf(drive), preparer = preparer,
            acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
            isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
            recordArchival = { _, _, entries -> persisted.addAll(entries); true },
            publishVerified = { _, _ -> Library.PublishOutcome(true, true) }
        )
        val sendsAfterInitial = wire.sendCount
        val downloadsAfterInitial = wire.downloadCount

        // Evict first.jpg locally and add second.jpg.
        assertTrue(first.delete())
        val second = File(libraryDir, "second.jpg").apply { writeBytes("second-jpeg".toByteArray()) }
        val secondSource = fullHash(second)
        val msg2 = photoMessage("01/08/2021, 10:00", august2021, "Media/second.jpg")
        val firstOcc = persisted.single().let {
            ArchivalOccurrence(it.messageKey, 0, firstSource, it.sha256, it.epochMillis,
                it.origin, it.precision, it.zone, it.embeddedMillis, it.outcome, it.verified,
                it.failure, it.policy, it.offsetPresent)
        }
        val extended = snapshot(
            listOf(msg1, msg2), listOf(first, second),
            listOf("Media/first.jpg", "Media/second.jpg"), listOf(firstSource, secondSource),
            hash = "rev-2", archival = listOf(firstOcc.archival, ""),
            archivalTimes = listOf(march2018, 0L),
            archivalOrigins = listOf(TimestampOrigin.MESSAGE.name, ""),
            occurrences = listOf(firstOcc)
        )

        val incremental = ArchivalTransfer.syncConversation(
            snapshot = extended, encrypted = false, transport = transportOf(drive), preparer = preparer,
            acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
            isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
            recordArchival = { _, _, entries -> persisted.addAll(entries); true },
            publishVerified = { _, _ -> Library.PublishOutcome(true, true) }
        )

        assertTrue(incremental.complete)
        // Only second.jpg was uploaded (+1) and checked (+1). Zero historical downloads or re-uploads!
        assertEquals(sendsAfterInitial + 1, wire.sendCount)
        assertEquals(downloadsAfterInitial + 1, wire.downloadCount)
        assertFalse(first.exists())
        drive.close()
    }

    @Test fun scenarioD_offlineSharingResolvesCorrectedBytesWithoutTransport() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeBytes("offline-jpeg".toByteArray()) }
        val sourceDigest = fullHash(photo)
        val msg = photoMessage("01/03/2018, 10:00", march2018)
        val chat = snapshot(listOf(msg), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest))
        val preparer = HostPreparer(prepDir)

        val shared = ArchivalTransfer.resolveShare(
            chat = chat, item = ShareItem(0, 0), transport = null,
            preparer = preparer, acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile
        )

        assertTrue(shared.isFile)
        assertNotEquals(sourceDigest, fullHash(shared))
        assertTrue(shared.readText().contains("ts=$march2018"))
    }

    @Test fun transferFailurePreservesPriorRemoteReferenceAndLeavesUnverified() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeBytes("fail-jpeg".toByteArray()) }
        val sourceDigest = fullHash(photo)
        val msgMarch = photoMessage("01/03/2018, 10:00", march2018)
        val msgAugust = photoMessage("01/08/2021, 10:00", august2021)
        val prior = ArchivalOccurrence(
            messageKey(msgMarch), 0, sourceDigest, "f".repeat(64), march2018,
            TimestampOrigin.MESSAGE.name, TimestampPrecision.MINUTE.name, "Asia/Jerusalem",
            null, MetadataOutcome.CORRECTED.name, true, null, ArchiveTimestampPolicy.VERSION
        )
        val chat = snapshot(
            listOf(msgMarch, msgAugust), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest),
            archival = listOf("f".repeat(64)), archivalTimes = listOf(march2018),
            archivalOrigins = listOf(TimestampOrigin.MESSAGE.name), occurrences = listOf(prior)
        )
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val preparer = HostPreparer(prepDir)
        wire.failNextSend = true
        var recorded = false
        var published = false

        val threw = runCatching {
            ArchivalTransfer.syncConversation(
                snapshot = chat, encrypted = false, transport = transportOf(drive), preparer = preparer,
                acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
                isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
                recordArchival = { _, _, _ -> recorded = true; true },
                publishVerified = { _, _ -> published = true; Library.PublishOutcome(true, true) }
            )
        }.isFailure

        assertTrue(threw)
        assertFalse(recorded)
        assertFalse(published)
        assertEquals("f".repeat(64), chat.archivalTarget(0, 0)?.digest)
        drive.close()
    }

    @Test fun recoverablePreparationFailureIsRecordedAndNotMarkedComplete() = runBlocking {
        val photo = File(libraryDir, "photo.jpg").apply { writeBytes("space-jpeg".toByteArray()) }
        val sourceDigest = fullHash(photo)
        val msg = photoMessage("01/03/2018, 10:00", march2018)
        val chat = snapshot(listOf(msg), listOf(photo), listOf("Media/photo.jpg"), listOf(sourceDigest))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val preparer = HostPreparer(prepDir, failWith = "NO_SPACE")
        val recorded = mutableListOf<ArchivalRecord>()
        var published = false

        val result = ArchivalTransfer.syncConversation(
            snapshot = chat, encrypted = false, transport = transportOf(drive), preparer = preparer,
            acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
            isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
            recordArchival = { _, _, entries -> recorded.addAll(entries); true },
            publishVerified = { _, _ -> published = true; Library.PublishOutcome(true, true) }
        )

        assertFalse(result.complete)
        assertTrue(result.keepPending)
        assertTrue(result.recoverableFailure)
        assertFalse(published)
        assertEquals(1, wire.sendCount) // only anchor doc
        assertEquals("FAILED", recorded.single().outcome)
        assertEquals("NO_SPACE", recorded.single().failure)
        assertFalse(recorded.single().verified)
        drive.close()
    }

    @Test fun incrementalChecksNeedALiveReceiptForTheExactDigest() = runBlocking {
        val first = File(libraryDir, "first.jpg").apply { writeText("first") }
        val second = File(libraryDir, "second.jpg").apply { writeText("second") }
        val hashes = listOf(fullHash(first), fullHash(second))
        val chat = snapshot(emptyList(), listOf(first, second), listOf(first.name, second.name), hashes)
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        val receipts = mutableSetOf<String>()
        val transport = object : ArchivalTransport by transportOf(drive) {
            override suspend fun verifiedMedia(digest: String) = digest in receipts
        }
        suspend fun sync() {
            val result = ArchivalTransfer.syncConversation(
                snapshot = chat, encrypted = false, transport = transport, preparer = HostPreparer(prepDir),
                acceptsTarget = { _, _ -> true }, occurrenceStageFile = ::stageFile,
                isLocalRemoved = { _, _ -> false }, isRemoteRemoved = { false },
                recordArchival = { _, _, _ -> true }, verifyRemoteOnly = true,
                publishVerified = { _, _ -> Library.PublishOutcome(true, true) }
            )
            assertTrue(result.complete)
        }
        sync()
        assertEquals(2, wire.downloadCount)
        assertTrue(first.delete())
        receipts += hashes
        sync()
        assertEquals(2, wire.downloadCount)
        receipts.remove(hashes.first())
        sync()
        assertEquals(3, wire.downloadCount)
        receipts.clear()
        sync()
        assertEquals(5, wire.downloadCount)
        assertEquals(3, wire.sendCount)
        drive.close()
    }

    @Test fun repeatedVideoPicksExactPinnedCopyAndRejectsWrongOrStaleMessage() = runBlocking {
        val source = File(libraryDir, "clip.mp4").apply { writeText("camera") }
        val sourceHash = fullHash(source)
        val messages = listOf(photoMessage("12/03/2018, 14:32", march2018, source.name),
            photoMessage("01/08/2021, 10:00", august2021, source.name))
        val first = File(cacheDir, "march.mp4").apply { writeText("march") }
        val second = File(cacheDir, "august.mp4").apply { writeText("august") }
        val digests = listOf(fullHash(first), fullHash(second))
        val occurrences = messages.mapIndexed { i, m ->
            ArchivalOccurrence(messageKey(m), 0, sourceHash, digests[i], m.epochMillis!!,
                "MESSAGE", "MINUTE", "Asia/Jerusalem", m.epochMillis, "CORRECTED", true, null, 1)
        }
        val chat = snapshot(messages, listOf(source), listOf(source.name), listOf(sourceHash), occurrences = occurrences)
        assertEquals(digests[0], chat.mediaDigest(0, 0))
        assertEquals(digests[1], chat.mediaDigest(0, 1))
        assertEquals(null, chat.mediaDigest(0, 3))
        assertEquals(source, chat.localVideo(0, 1))
        source.writeText("march")
        assertEquals(null, chat.localVideo(0, 1))
        val pinned = chat.pinnedOccurrence(digests[1])
        pinned.parentFile!!.mkdirs()
        second.copyTo(pinned)
        assertEquals(pinned, chat.localVideo(0, 1))
        assertEquals(pinned, ArchivalTransfer.resolveShare(chat, ShareItem(0, 1), null, HostPreparer(prepDir),
            { _, _ -> true }, ::stageFile))
        assertEquals("march", source.readText())
        assertEquals(null, chat.localVideo(0, 3))
        val wire = FakeCloudWire()
        val drive = openDrive(wire)
        drive.syncMedia(second, digests[1], encrypted = false)
        pinned.writeText("corrupt")
        val staleStage = stageFile(chat, digests[1], source.name)
        staleStage.parentFile!!.mkdirs()
        staleStage.writeText("truncated")
        val repaired = ArchivalTransfer.resolveShare(chat, ShareItem(0, 1), transportOf(drive),
            HostPreparer(prepDir), { _, _ -> true }, ::stageFile)
        assertEquals(digests[1], fullHash(repaired))
        assertEquals("march", source.readText())
        assertEquals("truncated", staleStage.readText())
        assertEquals(1, wire.downloadCount)
        drive.close()
    }
}
