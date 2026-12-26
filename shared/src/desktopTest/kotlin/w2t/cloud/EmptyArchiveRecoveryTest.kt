package w2t.cloud

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery

/** Shared-layer checks only. Consent and the binding preference commit belong to Android. */
class EmptyArchiveRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val local by lazy { temp.newFolder() }
    private val owner = 19L
    private val key = ByteArray(32) { it.toByte() }
    private val empty = Channel(-910)
    private val family = Channel(-911)
    private val channels = listOf(empty, family)
    private val wire = Wire(channels)
    private var current = true
    private lateinit var transcript: File
    private lateinit var index: File

    private class Channel(val id: Long) {
        var identity: CloudDrive? = null
        val drive get() = checkNotNull(identity)
        val rows = mutableListOf<RemoteDocument>()
        val bytes = mutableMapOf<Long, ByteArray>()
    }

    // Provision each fixture through the real AccountWrites path. Recovery has a separate,
    // read-only wire with both channels visible and independent, colliding message ids.
    private inner class Wire(val available: List<Channel>, val setup: Boolean = false) : CloudWire {
        var loggedIn = owner
        var mutations = 0
        var denied: Long? = null
        var afterVerify: () -> Unit = {}
        private fun channel(drive: CloudDrive) = available.single { it.identity == drive }
        override suspend fun account() = loggedIn
        override suspend fun discover(account: Long): Discovery {
            check(account == loggedIn)
            val found = available.mapNotNull { it.identity }.filter { it.account == account }
            return when (found.size) {
                0 -> Discovery.Missing
                1 -> Discovery.Found(found.single())
                else -> Discovery.Ambiguous
            }
        }
        override suspend fun discoverKnown(drive: CloudDrive): Discovery {
            if (drive.account != loggedIn || denied == drive.chatId ||
                available.none { it.identity == drive }) return Discovery.Inaccessible
            return Discovery.Found(drive)
        }
        override suspend fun verify(drive: CloudDrive) {
            check(discoverKnown(drive) == Discovery.Found(drive))
            afterVerify()
        }
        override suspend fun documents(drive: CloudDrive): List<RemoteDocument> {
            verify(drive)
            return channel(drive).rows.asReversed().toList()
        }
        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            verify(drive)
            check(document.chatId == drive.chatId)
            target.writeBytes(channel(drive).bytes.getValue(document.messageId))
        }
        override suspend fun create(account: Long, marker: String): CloudDrive {
            mutations++
            check(setup && account == owner)
            val seeded = available.single()
            check(seeded.identity == null)
            return CloudDrive(account, seeded.id, marker).also { seeded.identity = it }
        }
        override suspend fun send(
            drive: CloudDrive, file: File, caption: String, onPending: suspend (Long) -> Unit,
            progress: (Long, Long) -> Unit
        ): RemoteDocument {
            mutations++
            check(setup)
            verify(drive)
            val target = channel(drive)
            val id = target.rows.size + 1L
            target.bytes[id] = file.readBytes()
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { target.rows.add(it) }
        }
        override suspend fun remove(drive: CloudDrive, document: RemoteDocument) {
            mutations++
            error("Recovery cannot remove documents")
        }
    }

    private fun slot(drive: CloudDrive): String = MessageDigest.getInstance("SHA-256")
        .digest("${drive.account}:${drive.chatId}:${drive.marker}".toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun session(location: String = "", dir: File = local) = AccountWrites(
        owner, wire, dir, key.copyOf(), alive = { current }, gapMillis = 1L, destinationSlot = location
    )

    private suspend fun provision() {
        for (channel in channels) {
            val directory = if (channel === empty) local else temp.newFolder()
            val setup = AccountWrites(owner, Wire(listOf(channel), setup = true), directory, key.copyOf(),
                alive = { true }, gapMillis = 1L)
            setup.open(charArrayOf(), create = true).use { drive ->
                if (channel === family) {
                    transcript = temp.newFile().apply { writeText("Synthetic transcript · שלום") }
                    val label = fullHash(transcript)
                    index = temp.newFile().apply {
                        writeText("""{"magic":"W2T-INDEX-V1","conversationId":"family","generation":1,"deleted":false,"currentArchiveLabel":"$label","history":["$label"]}""")
                    }
                    drive.chats.uploadTranscript(label, transcript)
                    drive.chats.uploadIndex(fullHash(index), index)
                }
            }
        }
        assertEquals(1, empty.rows.size)
        assertEquals(3, family.rows.size)
    }

    private suspend fun verifyContent(drive: BoundDrive) {
        assertFalse(drive.onlySeal())
        val docs = drive.chats.snapshot()
        assertEquals(setOf("index-v1", "transcript-v1"), docs.map { it.kind }.toSet())
        for (source in listOf(index, transcript)) {
            val dest = temp.newFolder().resolve("verified")
            drive.chats.readBack(fullHash(source), dest)
            assertArrayEquals(source.readBytes(), dest.readBytes())
        }
    }

    @Test fun independentInspectionAndRestartSwitchOnlyTheExplicitLocalPointer() = runBlocking {
        provision()
        val destination = slot(family.drive)
        val existing = session()
        assertEquals(Discovery.Found(empty.drive), existing.discover())
        assertEquals(Discovery.Ambiguous, session(dir = temp.newFolder()).discover())
        existing.inspectStandard(empty.drive).use { assertTrue(it.onlySeal()) }
        existing.inspectStandard(family.drive).use { verifyContent(it) }
        // Inspection cannot enroll an alternative in either slot.
        assertEquals(Discovery.Found(empty.drive), session().discover())
        assertEquals(Discovery.Ambiguous, session(destination).discover())
        assertTrue(runCatching { existing.rememberRecovery(family.drive) }.isFailure)
        // Recheck on confirmation, then open a fresh session using the separate pointer.
        existing.inspectStandard(family.drive).use { verifyContent(it) }
        session(destination).rememberRecovery(family.drive)
        assertEquals(Discovery.Found(family.drive), session(destination).discover())
        session(destination).open(charArrayOf()).use { verifyContent(it) }
        session().open(charArrayOf()).use { assertTrue(it.onlySeal()) }
        wire.denied = family.id
        assertEquals(Discovery.Inaccessible, session(destination).discover())
        assertEquals(Discovery.Found(empty.drive), session().discover())
        assertEquals(0, wire.mutations)
    }

    @Test fun ambiguousFreshInstallCanReadBothChannelsWithoutCreatingADefaultPointer() = runBlocking {
        provision()
        val clean = temp.newFolder()
        val fresh = session(dir = clean)
        assertEquals(Discovery.Ambiguous, fresh.discover())
        fresh.inspectStandard(empty.drive).use { assertTrue(it.onlySeal()) }
        fresh.inspectStandard(family.drive).use { verifyContent(it) }
        val slot = slot(family.drive)
        session(slot, clean).rememberRecovery(family.drive)
        assertEquals(Discovery.Ambiguous, session(dir = clean).discover())
        session(slot, clean).open(charArrayOf()).use { verifyContent(it) }
        assertEquals(0, wire.mutations)
    }

    @Test fun wrongMarkerMissingSealAndSealFromAnotherChannelNeverEnroll() = runBlocking {
        provision()
        val original = family.drive
        val changed = original.marker.dropLast(1) + if (original.marker.last() == 'a') 'b' else 'a'
        // The wire still considers this channel private. Its marker must validate independently.
        family.identity = original.copy(marker = changed)
        assertTrue(runCatching { session().inspectStandard(family.drive).close() }.isFailure)
        family.identity = original
        val seal = family.rows.removeAt(0)
        assertTrue(runCatching { session().inspectStandard(original).close() }.isFailure)
        assertTrue(runCatching { session(slot(original)).rememberRecovery(original) }.isFailure)
        family.rows.add(0, seal.copy(caption = empty.rows.single().caption))
        assertTrue(runCatching { session().inspectStandard(original).close() }.isFailure)
        family.rows[0] = seal
        session().inspectStandard(original).use { verifyContent(it) }
        assertEquals(Discovery.Ambiguous, session(slot(original)).discover())
        assertEquals(Discovery.Found(empty.drive), session().discover())
        assertEquals(0, wire.mutations)
    }

    @Test fun lostAccessOrChangedAccountAtConfirmationPreservesThePreviousPointer() = runBlocking {
        provision()
        assertTrue(runCatching { session(slot(empty.drive)).rememberRecovery(family.drive) }.isFailure)
        assertTrue(runCatching { session(slot(empty.drive)).rememberRecovery(empty.drive) }.isFailure)
        val selected = session(slot(family.drive))
        selected.inspectStandard(family.drive).use { verifyContent(it) }
        wire.denied = family.id
        assertTrue(runCatching { selected.rememberRecovery(family.drive) }.isFailure)
        wire.denied = null
        val other = family.drive.copy(account = owner + 1)
        assertTrue(runCatching { selected.inspectStandard(other).close() }.isFailure)
        assertTrue(runCatching { selected.rememberRecovery(other) }.isFailure)
        wire.loggedIn = other.account
        assertTrue(runCatching { selected.inspectStandard(family.drive).close() }.isFailure)
        wire.loggedIn = owner
        wire.afterVerify = { current = false }
        assertTrue(runCatching { selected.rememberRecovery(family.drive) }.isFailure)
        wire.afterVerify = {}
        current = true
        assertEquals(Discovery.Ambiguous, session(slot(family.drive)).discover())
        assertEquals(Discovery.Found(empty.drive), session().discover())
        assertEquals(0, wire.mutations)
    }

    @Test fun onlySealReadsHistoryAgainAndDoesNotIgnoreNewUnrelatedDocuments() = runBlocking {
        provision()
        session().inspectStandard(empty.drive).use { drive ->
            assertTrue(drive.onlySeal())
            empty.rows += empty.rows.single().copy(messageId = 2, caption = "Unrelated document")
            assertFalse(drive.onlySeal())
        }
        assertEquals(Discovery.Found(empty.drive), session().discover())
        assertEquals(0, wire.mutations)
    }
}
