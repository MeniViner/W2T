package w2t.local

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import w2t.chat.ChatMessage
import java.time.ZoneId
import w2t.save.ArchiveTimestamp
import w2t.save.KnownArtifact
import w2t.save.MetadataOutcome
import w2t.save.PrepareRequest
import w2t.save.PreparedMedia
import w2t.save.TimestampOrigin
import w2t.save.TimestampPrecision
import w2t.save.isCompatibleArtifact

/**
 * Occurrence handling: a physical attachment may be referenced by several messages, each with its
 * own timestamp and preparation decision, while the source digest stays a property of the bytes.
 */
class ArchiveOccurrenceTest {
    private val temp = Files.createTempDirectory("w2t-occurrence-test").toFile()
    private val photo = File(temp, "stored/photo.jpg").apply {
        parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3))
    }
    private val copy = File(temp, "stored/copy.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    private val march2018 = 1_520_000_000_000L
    private val august2021 = 1_627_776_000_000L
    private val source = "a".repeat(64)
    private val prepared = "b".repeat(64)

    @After fun clean() { temp.deleteRecursively() }

    private fun snapshot(
        messages: List<ChatMessage>,
        media: List<File> = listOf(photo),
        paths: List<String> = listOf("Media/photo.jpg"),
        digests: List<String> = listOf(source),
        archival: List<String> = emptyList(),
        archivalTimes: List<Long> = emptyList(),
        archivalOrigins: List<String> = emptyList(),
        occurrences: List<ArchivalOccurrence> = emptyList(),
        positions: List<Int> = emptyList()
    ) = Snapshot(
        dir = temp, title = "Dana", zone = "Asia/Jerusalem", dayFirst = true,
        transcript = File(temp, "_chat.txt"), media = media, hash = "h", created = 1L,
        messages = messages, paths = paths, skipped = emptyList(), digests = digests,
        conversationId = "c1", aliases = listOf("Dana"), archival = archival,
        archivalTimes = archivalTimes, archivalOrigins = archivalOrigins,
        positions = positions, archivalOccurrences = occurrences
    )

    private fun photoMessage(time: String, epoch: Long?, name: String = "Media/photo.jpg") =
        ChatMessage("Dana", "$name (file attached)", time, epoch, name)

    private fun textMessage(time: String, epoch: Long?, text: String) =
        ChatMessage("Dana", text, time, epoch, null)

    @Test fun prependingMarchCannotSelectAugustAsItsLegacyCorrection() {
        val reordered = snapshot(listOf(
            photoMessage("1/3/2018, 10:00", march2018),
            photoMessage("1/8/2021, 10:00", august2021)
        ), archival = listOf(prepared), archivalTimes = listOf(august2021), archivalOrigins = listOf("MESSAGE"))
        assertNull(reordered.archivalRequest(0, 0).expected)
        assertEquals(source, reordered.archivalDigest(0))
        assertEquals(listOf(march2018, august2021), reordered.downloadItems().map { it.date })
        assertEquals(prepared, reordered.knownArtifact(0, 1).single().sha256)
    }

    @Test fun everyOccurrenceKeepsItsOwnOriginalMessageTime() {
        val chat = snapshot(listOf(
            photoMessage("1/3/2018, 10:00", march2018),
            photoMessage("1/8/2021, 10:00", august2021),
            textMessage("1/8/2021, 10:05", august2021, "later")
        ))
        assertEquals(listOf(0, 1), chat.occurrences[0])
        assertEquals(0, chat.messageByAttachment[0])
        assertEquals(march2018, chat.messages[0].epochMillis)
        assertEquals(august2021, chat.messages[1].epochMillis)
        // The same bytes resolve differently for the two occurrences and never overwrite each other.
        assertEquals(march2018, chat.archivalRequest(0, 0).messageMillis)
        assertEquals(august2021, chat.archivalRequest(0, 1).messageMillis)
        assertEquals(march2018, chat.archivalRequest(0).messageMillis)
        assertNotEquals(chat.archivalRequest(0, 0), chat.archivalRequest(0, 1))
    }

    @Test fun readerAndMultiSelectionResolveTheSameOccurrence() {
        val chat = snapshot(listOf(
            photoMessage("1/3/2018, 10:00", march2018),
            photoMessage("1/8/2021, 10:00", august2021)
        ))
        // Multi-selection passes the attachment with the selected message row; the viewer knows the
        // row it was opened from. Both must build the identical request for the same occurrence.
        val multi = chat.archivalRequest(0, 1)
        val viewer = chat.archivalRequest(0, 1)
        assertEquals(multi, viewer)
        assertEquals(august2021, viewer.messageMillis)
        assertEquals(messageKey(chat.messages[1]), viewer.occurrenceKey)
    }

    @Test fun identicalBytesUnderDifferentNamesShareOnePreparedDecision() {
        val chat = snapshot(
            listOf(
                photoMessage("1/3/2018, 10:00", march2018, "Media/photo.jpg"),
                photoMessage("1/3/2018, 10:01", march2018 + 60_000, "Media/copy.jpg")
            ),
            media = listOf(photo, copy), paths = listOf("Media/photo.jpg", "Media/copy.jpg"),
            digests = listOf(source, source)
        )
        assertEquals(listOf(0), chat.occurrences[0])
        assertEquals(listOf(1), chat.occurrences[1])
        val carried = carryArchival(
            snapshot(listOf(photoMessage("1/3/2018, 10:00", march2018)),
                archival = listOf(prepared), archivalTimes = listOf(march2018),
                archivalOrigins = listOf("MESSAGE")),
            listOf(0)
        )
        assertEquals(listOf(prepared, prepared), carried.archival)
        assertEquals(listOf(march2018, march2018), carried.times)
        assertEquals(listOf("MESSAGE", "MESSAGE"), carried.origins)
    }

    @Test fun incrementalImportNeverClearsExistingArchivalReferences() {
        val existing = snapshot(
            listOf(photoMessage("1/3/2018, 10:00", march2018), textMessage("1/3/2018, 10:01", march2018, "hi")),
            archival = listOf(prepared), archivalTimes = listOf(march2018), archivalOrigins = listOf("MESSAGE")
        )
        val carried = carryArchival(existing, listOf(null, null))
        assertEquals(prepared, carried.archival[0])
        assertEquals(march2018, carried.times[0])
        assertEquals("MESSAGE", carried.origins[0])
        assertEquals(listOf("", ""), carried.archival.drop(1))
        assertEquals(listOf(0L, 0L), carried.times.drop(1))
        assertEquals(listOf("", ""), carried.origins.drop(1))
    }

    @Test fun carriedReferenceFollowsTheSlotMappingNotTheArrayIndex() {
        // An opened record may present a filtered slot order; appended slots refer to pool slots,
        // so the decision must be copied through the mapping and never by position alone.
        val existing = snapshot(
            listOf(photoMessage("1/3/2018, 10:00", march2018)),
            media = listOf(photo, copy), paths = listOf("Media/photo.jpg", "Media/copy.jpg"),
            digests = listOf(source, "c".repeat(64)),
            archival = listOf("", "d".repeat(64)),
            archivalTimes = listOf(0L, august2021), archivalOrigins = listOf("", "MESSAGE"),
            positions = listOf(1, 2)
        )
        val carried = carryArchival(existing, listOf(2))
        assertEquals(listOf("", "d".repeat(64), "d".repeat(64)), carried.archival)
        assertEquals(listOf(0L, august2021, august2021), carried.times)
        assertEquals(listOf("", "MESSAGE", "MESSAGE"), carried.origins)
    }

    @Test fun restoredCorrectedBytesKeepMessageProvenance() {
        val chat = snapshot(
            listOf(photoMessage("1/3/2018, 10:00", march2018)),
            archival = listOf(prepared), archivalTimes = listOf(march2018), archivalOrigins = listOf("MESSAGE")
        )
        val known = chat.knownArtifact(0, null).firstOrNull()
        assertEquals(prepared, known?.sha256)
        assertEquals(TimestampOrigin.MESSAGE, known?.selected?.origin)
        assertEquals(march2018, known?.selected?.epochMillis)
    }

    @Test fun preservedSourceBytesAreNotTreatedAsACorrectedCopy() {
        // A preserved capture object is the source itself, so it has no separate archival digest.
        val chat = snapshot(
            listOf(photoMessage("1/3/2018, 10:00", march2018)),
            archival = listOf(source), archivalTimes = listOf(march2018), archivalOrigins = listOf("CAPTURE")
        )
        assertTrue(chat.knownArtifact(0, null).isEmpty())
    }

    @Test fun occurrenceDecisionIsScopedToItsOwnMessage() {
        val firstMessage = photoMessage("1/3/2018, 10:00", march2018)
        val secondMessage = photoMessage("1/8/2021, 10:00", august2021)
        val other = "e".repeat(64)
        val records = listOf(
            ArchivalOccurrence(messageKey(firstMessage), 0, source, prepared, march2018, "MESSAGE",
                "MINUTE", "Asia/Jerusalem", null, "CORRECTED", true, null, 2),
            ArchivalOccurrence(messageKey(secondMessage), 0, source, other, august2021, "MESSAGE",
                "MINUTE", "Asia/Jerusalem", null, "CORRECTED", true, null, 2)
        )
        val chat = snapshot(listOf(firstMessage, secondMessage), occurrences = records)
        assertEquals(prepared, chat.knownArtifact(0, 0).first().sha256)
        assertEquals(march2018, chat.knownArtifact(0, 0).first().selected.epochMillis)
        assertEquals(other, chat.knownArtifact(0, 1).first().sha256)
        assertEquals(august2021, chat.knownArtifact(0, 1).first().selected.epochMillis)
    }

    @Test fun archivalRecordCarriesEveryRequiredField() {
        val message = photoMessage("1/3/2018, 10:00", march2018)
        val chat = snapshot(listOf(message))
        val planned = PreparedMedia(
            photo, "photo.jpg", prepared, photo.length(), "", photo.path, null,
            ArchiveTimestamp(august2021, TimestampOrigin.MESSAGE, TimestampPrecision.MINUTE,
                "Asia/Jerusalem", false),
            1_510_000_000_000L, MetadataOutcome.CORRECTED, true, null,
            w2t.save.MediaTimestamps.Format.EXIF, source, "k"
        )
        val record = chat.archivalRecord(0, null, planned)
        assertEquals(prepared, record.sha256)
        assertEquals(source, record.sourceDigest)
        assertEquals(august2021, record.epochMillis)
        assertEquals("MESSAGE", record.origin)
        assertEquals("MINUTE", record.precision)
        assertEquals("Asia/Jerusalem", record.zone)
        assertEquals(1_510_000_000_000L, record.embeddedMillis)
        assertEquals("CORRECTED", record.outcome)
        assertTrue(record.verified)
        assertEquals(messageKey(message), record.messageKey)
        assertEquals(w2t.save.ArchiveTimestampPolicy.VERSION, record.policy)
    }

    @Test fun occurrencesForRemovedMessagesAreDropped() {
        val message = photoMessage("1/3/2018, 10:00", march2018)
        val kept = ArchivalOccurrence(messageKey(message), 0, source, prepared, march2018, "MESSAGE", "MINUTE",
            "Asia/Jerusalem", null, "CORRECTED", true, null, 2)
        val gone = ArchivalOccurrence(messageKey(photoMessage("1/8/2021, 10:00", august2021)), 0, source,
            prepared, august2021, "MESSAGE", "MINUTE", "Asia/Jerusalem", null, "CORRECTED", true, null, 2)
        assertEquals(listOf(kept), pruneOccurrences(listOf(kept, gone), listOf(message)))
    }

    @Test fun failureOutcomeIsDistinctFromACorrectedObject() {
        val failed = PreparedMedia(
            photo, "photo.jpg", source, photo.length(), "", photo.path, null,
            ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, "Asia/Jerusalem", false),
            null, MetadataOutcome.FAILED, false, "NO_SPACE", w2t.save.MediaTimestamps.Format.EXIF, source, "k"
        )
        val message = photoMessage("1/3/2018, 10:00", march2018)
        val record = snapshot(listOf(message)).archivalRecord(0, null, failed)
        assertEquals("FAILED", record.outcome)
        assertEquals("NO_SPACE", record.failure)
        assertTrue(!record.verified)
        assertEquals(source, record.sha256)
    }

    @Test fun transferTargetsIncludeAllOccurrencesAndUnlinkedOrAmbiguousAttachments() {
        val chat = snapshot(
            listOf(
                photoMessage("1/3/2018, 10:00", march2018, "Media/photo.jpg"),
                photoMessage("1/8/2021, 10:00", august2021, "Media/photo.jpg")
            ),
            media = listOf(photo, copy),
            paths = listOf("Media/photo.jpg", "Media/copy.jpg"),
            digests = listOf(source, "c".repeat(64))
        )
        val targets = chat.transferTargets()
        assertEquals(3, targets.size)
        assertEquals(listOf(0 to 0, 0 to 1, 1 to null), targets.map { it.attachment to it.row })
    }

    @Test fun downloadItemsPreserveDistinctOccurrenceDatesAndDeduplicateCaptures() {
        val multi = snapshot(listOf(
            photoMessage("1/3/2018, 10:00", march2018),
            photoMessage("1/8/2021, 10:00", august2021)
        ))
        val distinct = multi.downloadItems()
        assertEquals(listOf(march2018, august2021), distinct.map { it.date })

        val feb2018 = 1_517_600_000_000L
        val captured = snapshot(
            listOf(
                photoMessage("1/3/2018, 10:00", march2018),
                photoMessage("1/8/2021, 10:00", august2021)
            ),
            archivalTimes = listOf(feb2018),
            archivalOrigins = listOf(TimestampOrigin.CAPTURE.name)
        )
        val deduped = captured.downloadItems()
        assertEquals(1, deduped.size)
        assertEquals(feb2018, deduped.single().date)
    }

    @Test fun knownArtifactOfAnotherOccurrenceIsRejectedWhenDatesDiffer() {
        val zone = ZoneId.of("Asia/Jerusalem")
        val otherArtifact = KnownArtifact(
            prepared,
            ArchiveTimestamp(march2018, TimestampOrigin.MESSAGE, TimestampPrecision.MINUTE, zone.id, false),
            null, MetadataOutcome.CORRECTED, verified = true
        )
        val requestAugust = PrepareRequest(
            photo, "photo.jpg", "", source, august2021, TimestampPrecision.MINUTE, zone.id,
            known = listOf(otherArtifact), expected = null
        )
        assertTrue(!isCompatibleArtifact(otherArtifact, requestAugust, zone))

        val requestMarch = requestAugust.copy(messageMillis = march2018)
        assertTrue(isCompatibleArtifact(otherArtifact, requestMarch, zone))

        val captureArtifact = otherArtifact.copy(
            selected = ArchiveTimestamp(1_517_600_000_000L, TimestampOrigin.CAPTURE, TimestampPrecision.SECOND, zone.id, true)
        )
        assertTrue(isCompatibleArtifact(captureArtifact, requestAugust, zone))
    }
}
