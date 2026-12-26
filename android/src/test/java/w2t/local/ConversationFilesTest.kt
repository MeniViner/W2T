package w2t.local

import java.io.File
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import w2t.chat.ChatMessage
import w2t.cloud.BackupObject
import w2t.cloud.CloudFile

class ConversationFilesTest {
    private val digest = "a".repeat(64)
    private val photo = BackupObject(CloudFile(digest, "photo.jpg", 80, digest), 5, 0, "raw")
    private val protected = photo.copy(kind = "media", messageId = 6)
    private val root = File("library/family")
    private val march = Instant.parse("2026-03-30T21:30:00Z").toEpochMilli()
    private val august = Instant.parse("2026-08-18T07:30:00Z").toEpochMilli()
    private fun message(name: String, time: Long?) =
        ChatMessage("Dana", "$name (file attached)", time.toString(), time, name)
    private val chat = Snapshot(root, "Family", "Asia/Jerusalem", true, File(root, "text"),
        listOf(File(root, "photo.jpg"), File(root, "copy.jpg")), "r1", 1L,
        listOf(message("photo.jpg", march), message("omitted.jpg", august),
            message("photo.jpg", august), message("copy.jpg", null)),
        paths = listOf("photo.jpg", "copy.jpg"), skipped = listOf("omitted.jpg"), digests = listOf(digest, digest))

    private fun rows(snapshot: Snapshot = chat): List<MediaRow> =
        Record(snapshot.dir, snapshot.metadata()).occurrenceRows(
            snapshot.media.mapIndexed { i, file -> i to file }, mapOf(digest to photo), true
        ) { error("fileLinks not persisted") }

    @Test fun budgetOnlyEvictsExcessVerifiedCacheOncePerPhysicalFile() {
        val first = rows().first().copy(local = true, reclaimableBytes = 80L, backup = photo)
        val unverified = first.copy(backup = null, target = File(root, "unsafe.jpg"))
        val pinned = first.copy(reclaimableBytes = 0L, target = File(root, "pin.jpg"))
        val eligible = listOf(first, first, unverified, pinned).eligibleCopies()
        assertTrue(overBudget(eligible, 80L).isEmpty())
        assertEquals(listOf(first), overBudget(eligible, 79L))
    }

    @Test fun previewRequiresAnAttachmentEvenIfTheTextEndsWithAFileExtension() {
        val plain = ChatMessage("Dana", "Please read report.pdf", "10:00", march, null)
        val meta = chat.copy(messages = listOf(plain)).metadata()
        assertFalse(meta.getBoolean("snippetAttachment"))
        assertEquals(plain.text, meta.getString("snippet"))
        assertTrue(chat.metadata().getBoolean("snippetAttachment"))
    }

    @Test fun repeatedDatesAndEqualBytesStayIndependentlySelectable() {
        val items = rows()
        assertEquals(listOf(0, 2, 3), items.map { it.message })
        assertEquals(3, items.distinctBy { it.id }.size)
        val selected = items.visibleFiles("", Group.GALLERY, Location.ONLINE, Ordering.NEWEST, FileProtection.ORDINARY)
        val refs = selected.map { it.referenceIn(chat) }
        assertEquals(listOf(2, 0, 3), refs.map { it.row })
        assertEquals(listOf(0, 0, 1), refs.map { it.slot })
        assertEquals(refs.map { it.row }, refs.map { it.itemIn(chat).message })
        assertEquals(2, selected.first().itemIn(chat).message)
        assertEquals(80L, selected.storageSize())
        assertEquals(1, selected.visibleFiles("copy", Group.ALL, Location.ALL, Ordering.NAME, FileProtection.ALL).size)
    }

    @Test fun staleMergeOrAReusedFileNameDoesNotRetargetTheSelection() {
        val row = rows()[1]
        val ref = row.referenceIn(chat)
        val merged = chat.copy(hash = "r2")
        val other = chat.copy(conversationId = "other")
        assertNotEquals(row.id, rows(other)[1].id)
        for (snapshot in listOf(merged, other)) {
            assertThrows(IllegalStateException::class.java) { row.itemIn(snapshot) }
            assertThrows(IllegalStateException::class.java) { ref.itemIn(snapshot) }
        }
        assertThrows(IllegalStateException::class.java) { ref.copy(row = null).itemIn(chat) }
        assertThrows(IllegalStateException::class.java) { ref.copy(row = 3).itemIn(chat) }
        assertThrows(IllegalStateException::class.java) { row.copy(occurrenceKey = "changed").itemIn(chat) }
    }

    @Test fun civilDaysUseOriginalZoneAndKeepUndatedAtTheEnd() {
        val rows = rows()
        val days = listOf(LocalDate.parse("2026-03-31"), LocalDate.parse("2026-08-18"))
        assertEquals(days + listOf(null), rows.gallerySections(true).map { it.date })
        assertEquals(days.reversed() + listOf(null), rows.gallerySections(false).map { it.date })
        assertNull(rows(chat.copy(zone = "missing")).first().originalDay())
        val capture = ArchivalOccurrence("x", 0, digest, digest, march, "CAPTURE", "SECOND",
            "America/New_York", march, "REUSED", true, null, 1)
        assertEquals(LocalDate.parse("2026-03-30"), rows.first().copy(decision = capture).originalDay())
    }

    @Test fun filtersAndCleanupUseOnlyVisibleAndEligibleCopies() {
        val row = rows().first()
        val local = row.copy(local = true, reclaimableBytes = 73L)
        val voice = row.copy(id = "voice", name = "note.opus", backup = protected)
        val video = row.copy(id = "video", name = "trip.mp4", backup = null, bytes = 0L, local = true)
        val music = row.copy(id = "music", name = "music.mp3")
        val selection = listOf(local, local.copy(id = "duplicate"), voice, video, music)
        assertEquals(listOf(local), selection.eligibleCopies())
        assertNull(selection.storageSize())
        assertEquals(listOf(voice), selection.visibleFiles("Family", Group.VOICE, Location.ONLINE,
            Ordering.LARGEST, FileProtection.PROTECTED))
        assertEquals(listOf(music), selection.visibleFiles("", Group.AUDIO, Location.BACKED,
            Ordering.SMALLEST, FileProtection.ORDINARY))
        assertEquals(listOf(video), selection.visibleFiles("", Group.GALLERY, Location.LOCAL,
            Ordering.TYPE, FileProtection.ALL))
    }

    @Test fun knownPhotoAndVideoExtensionsUsePredictableMimeTypes() {
        val types = mapOf("jpg" to "image/jpeg", "png" to "image/png", "WEBP" to "image/webp",
            "mp4" to "video/mp4", "m4v" to "video/mp4", "MOV" to "video/quicktime", "3gp" to "video/3gpp")
        types.forEach { (extension, type) -> assertEquals(type, mediaMime("image.$extension")) }
    }
}
