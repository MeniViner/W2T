package w2t.cloud

import java.io.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.archive.CloudChatVaultTest

class ProtectionMigrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = ArchiveScope(19, -910, UUID.randomUUID())
    private val ordinary = Generation(scope, UUID.randomUUID(), 3, ArchiveAccess.STANDARD)
    private val pin get() = "000123".toCharArray()
    private val replacement get() = "00234567".toCharArray()
    private var now = 1_780_000_000_000L
    private val original = ArchivePart.entries.map { type ->
        val bytes = when (type) {
            ArchivePart.INDEX -> "Family · Dana · March 2018".toByteArray()
            ArchivePart.TRANSCRIPT -> "12/03/2018, 14:32 - Dana: רגע בים".toByteArray()
            ArchivePart.PREVIEW -> "PRIVATE PREVIEW 2018".toByteArray()
            ArchivePart.MEDIA -> ByteArray(2_150_009) { (it % 157).toByte() }
            ArchivePart.RETAINED -> byteArrayOf()
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        ProtectedPart(UUID.randomUUID(), type, bytes.size.toLong(), hash) to bytes
    }

    /** Synthetic remote state. Installation objects hold neither keys nor tickets across restart. */
    private class Candidate(val change: Migration, var catalog: SealedCatalog) {
        val bytes = mutableMapOf<Int, ByteArray>()
    }
    private var active: Candidate? = null
    private var draft: Candidate? = null
    private var snapshot = UUID.randomUUID()
    private var sourceSnapshot = UUID.randomUUID()
    private var addedSource: ProtectedPart? = null
    private val attempts = mutableMapOf<Generation, PinAttempt>()
    private var ordinaryReadable = true
    private var historicalPreview = false
    private var historicalOrdinary = false
    private var atomicRetirement = true
    private var oldClientCanWrite = false
    private var mutationAtPublish = false
    private var failAtSlot: Int? = null
    private var failOnPublish = false
    private var space = Long.MAX_VALUE
    private var uploads = 0
    private var verified = 0

    private inner class Client(override val client: UUID = UUID.randomUUID()) : ProtectionStore {
        var connected = scope
        override fun authenticated() = connected
        override fun current() = active?.change?.to ?: ordinary
        override fun pending() = draft?.change
        override fun sourceSnapshot(source: Generation): UUID {
            check(source == current())
            return sourceSnapshot
        }
        private fun isCurrent(change: Migration) {
            check(authenticated() == change.from.scope && change.from == current() && pending() == change)
        }
        override fun ordinaryInventory(source: Generation): List<ProtectedPart> {
            check(source == ordinary && current() == source && ordinaryReadable)
            return original.map { it.first } + listOfNotNull(addedSource)
        }
        override fun ordinaryContent(source: Generation, part: ProtectedPart): InputStream {
            check(source == ordinary && current() == source && ordinaryReadable)
            return original.single { it.first == part }.second.inputStream()
        }
        override fun accountKey(scope: ArchiveScope): ByteArray {
            check(scope == connected)
            // Test-only account key, available identically to every authenticated installation.
            return ByteArray(32) { (it + 1).toByte() }
        }
        private fun record(version: Generation) = listOfNotNull(active, draft).single { it.change.to == version }
        override fun catalog(version: Generation) = record(version).catalog.let {
            SealedCatalog(it.salt.copyOf(), it.encrypted.copyOf())
        }
        override fun content(version: Generation, slot: Int): InputStream {
            verified++
            return record(version).bytes.getValue(slot).copyOf().inputStream()
        }
        override fun completed(change: Migration) = record(change.to).bytes.keys.toSet()
        override fun begin(change: Migration, catalog: SealedCatalog, requiredBytes: Long) {
            check(authenticated() == change.from.scope && current() == change.from && pending() == null)
            check(sourceSnapshot == change.sourceSnapshot)
            if (requiredBytes > space) throw IOException("No staging space")
            draft = Candidate(change, catalog)
            snapshot = UUID.randomUUID()
        }
        override fun stage(change: Migration, slot: Int, write: (OutputStream) -> Unit) {
            isCurrent(change)
            val bytes = ByteArrayOutputStream()
            write(bytes)
            if (slot == failAtSlot) throw IOException("Interrupted write")
            isCurrent(change)
            check(record(change.to).bytes.putIfAbsent(slot, bytes.toByteArray()) == null)
            uploads++
            snapshot = UUID.randomUUID()
        }
        override fun discard(change: Migration) {
            isCurrent(change)
            draft = null
            snapshot = UUID.randomUUID()
        }
        override fun updateAttempt(version: Generation, reserve: (PinAttempt) -> PinAttempt) {
            attempts[version] = reserve(attempts[version] ?: PinAttempt())
        }
        override fun clearAttempts(version: Generation) { attempts.remove(version) }
        override fun snapshot(change: Migration): UUID { isCurrent(change); return snapshot }
        override fun publish(change: Migration, snapshot: UUID, verifiedCatalog: SealedCatalog) =
            synchronized(this@ProtectionMigrationTest) {
                isCurrent(change)
                check(client != change.writer && sourceSnapshot == change.sourceSnapshot)
                if (mutationAtPublish) this@ProtectionMigrationTest.snapshot = UUID.randomUUID()
                check(this@ProtectionMigrationTest.snapshot == snapshot)
                check(atomicRetirement && !historicalPreview && !historicalOrdinary && !oldClientCanWrite)
                if (failOnPublish) throw IOException("Publication unavailable")
                ordinaryReadable = false
                sourceSnapshot = UUID.randomUUID()
                active = checkNotNull(draft).apply { catalog = verifiedCatalog }
                draft = null
                this@ProtectionMigrationTest.snapshot = UUID.randomUUID()
            }
    }

    private val recoveryParent by lazy { temp.newFolder() }
    private fun client(
        store: Client = Client(), parent: File = recoveryParent, checkpoint: () -> Unit = {}
    ) = ProtectionMigration(store, parent, { now }, checkpoint)
    private val writer = Client()
    private fun enable() = client(writer).stage(ordinary, ProtectionChange.ENABLE, true, newPin = pin, repeatPin = pin)
    private fun publish(migration: Migration, code: CharArray? = pin) = client().verifyAndPublish(migration, true, code)
    private fun assertRecovered(head: Generation, code: CharArray?) {
        val dir = recoveryParent.resolve(UUID.randomUUID().toString())
        assertEquals(original.map { it.first }, client().restore(head, dir, code))
        original.forEach { (part, bytes) -> assertArrayEquals(bytes, File(dir, part.id.toString()).readBytes()) }
    }
    private fun assertPreserved() {
        assertTrue(ordinaryReadable)
        assertEquals(ordinary, writer.current())
        original.forEach { (part, bytes) ->
            assertArrayEquals(bytes, writer.ordinaryContent(ordinary, part).readBytes())
        }
    }

    @Test fun independentRecoveryThenChangeAndDisableKeepEveryObjectEncrypted() {
        val first = enable()
        val staged = checkNotNull(draft)
        assertPreserved()
        assertThrows(IllegalArgumentException::class.java) { client(writer).verifyAndPublish(first, true, pin) }
        val preview = ArchivePart.PREVIEW.ordinal
        assertFalse(staged.bytes.getValue(preview).decodeToString().contains("PRIVATE PREVIEW"))
        assertFalse(staged.catalog.encrypted.decodeToString().contains("Family"))
        publish(first)
        assertFalse(ordinaryReadable)
        assertEquals(original.size, verified)
        assertRecovered(first.to, pin)

        val old = pin
        val next = replacement
        val twice = replacement
        val changed = client(writer).stage(first.to, ProtectionChange.CHANGE_PIN, true, old, next, twice)
        for (secret in listOf(old, next, twice)) assertTrue(secret.all { it == '\u0000' })
        assertRecovered(first.to, pin)
        publish(changed, replacement)
        assertThrows(Exception::class.java) { assertRecovered(changed.to, pin) }
        now += 2_000
        assertRecovered(changed.to, replacement)
        assertThrows(IllegalStateException::class.java) { assertRecovered(first.to, pin) }

        assertThrows(IllegalArgumentException::class.java) {
            client(writer).stage(changed.to, ProtectionChange.DISABLE, false, replacement)
        }
        val disabled = client(writer).stage(changed.to, ProtectionChange.DISABLE, true, replacement)
        assertThrows(IllegalArgumentException::class.java) { client().verifyAndPublish(disabled, false) }
        assertRecovered(changed.to, replacement)
        val held = checkNotNull(draft).catalog
        // Even a complete staged copy cannot be opened as a standard archive.
        assertThrows(Exception::class.java) {
            com.drdisagree.teledrive.core.crypto.StreamCrypto().decryptBytes(writer.accountKey(scope), held.encrypted)
        }
        assertThrows(IllegalArgumentException::class.java) { publish(disabled, null) }
        failOnPublish = true
        assertThrows(IOException::class.java) { publish(disabled, replacement) }
        assertSame(held, checkNotNull(draft).catalog)
        assertRecovered(changed.to, replacement)
        failOnPublish = false
        publish(disabled, replacement)
        assertEquals(ArchiveAccess.STANDARD, writer.current().access)
        assertRecovered(disabled.to, null)
        for ((slot, bytes) in checkNotNull(active).bytes) {
            assertFalse(original[slot].second.contentEquals(bytes))
            assertFalse(staged.bytes.getValue(slot).contentEquals(bytes))
        }
    }

    @Test fun invalidPinsAndIncompleteConsentNeverStartAndSecretsAreConsumed() {
        for (invalid in listOf("12345", "12345A", "１２３４５６", "")) {
            val code = invalid.toCharArray()
            assertThrows(IllegalArgumentException::class.java) {
                client(writer).stage(ordinary, ProtectionChange.ENABLE, true, newPin = code, repeatPin = invalid.toCharArray())
            }
            assertTrue(code.all { it == '\u0000' })
        }
        assertThrows(IllegalArgumentException::class.java) {
            client(writer).stage(ordinary, ProtectionChange.ENABLE, true, newPin = pin, repeatPin = replacement)
        }
        assertThrows(IllegalArgumentException::class.java) {
            client(writer).stage(ordinary, ProtectionChange.ENABLE, false, newPin = pin, repeatPin = pin)
        }
        assertNull(draft)
        assertPreserved()
    }

    @Test fun noPinWrongPinAndRestartHonorDurableDelayBeforeReadback() {
        val migration = enable()
        assertThrows(IllegalArgumentException::class.java) { publish(migration, null) }
        val bad = replacement
        assertThrows(Exception::class.java) { publish(migration, bad) }
        assertTrue(bad.all { it == '\u0000' })
        assertEquals(now + 1_000, attempts.getValue(migration.to).until)
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        now += 1_000
        assertThrows(Exception::class.java) { publish(migration, replacement) }
        assertEquals(now + 2_000, attempts.getValue(migration.to).until)
        assertEquals(0, verified)
        assertPreserved()
        now += 2_000
        publish(migration)
        assertTrue(attempts.isEmpty())
        assertRecovered(migration.to, pin)
    }

    @Test fun interruptionResumesOnlyMissingSlotsAndCancellationDiscardsOnlyDraft() {
        space = 64
        assertThrows(IOException::class.java) { enable() }
        assertNull(draft)
        assertPreserved()
        space = Long.MAX_VALUE
        failAtSlot = 2
        assertThrows(IOException::class.java) { enable() }
        val interrupted = checkNotNull(draft).change
        assertEquals(2, uploads)
        assertThrows(IllegalStateException::class.java) { publish(interrupted) }
        assertPreserved()
        failAtSlot = null
        val restarted = client(Client(writer.client))
        val resumed = restarted.stage(ordinary, ProtectionChange.ENABLE, true, newPin = pin, repeatPin = pin)
        assertEquals(interrupted, resumed)
        assertEquals(original.size, uploads)
        assertThrows(IllegalStateException::class.java) { client().cancel(resumed) }
        restarted.cancel(resumed)
        assertNull(draft)
        assertPreserved()
        assertThrows(CancellationException::class.java) {
            client(writer) { if (uploads > original.size) throw CancellationException() }
                .stage(ordinary, ProtectionChange.ENABLE, true, newPin = pin, repeatPin = pin)
        }
        assertPreserved()
        client(writer).cancel(checkNotNull(writer.pending()))
        assertNull(draft)
    }

    @Test fun historicalCopiesStaleWritersAndCompetingStateFencePublication() {
        val migration = enable()
        historicalPreview = true
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        historicalPreview = false
        historicalOrdinary = true
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        historicalOrdinary = false
        oldClientCanWrite = true
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        oldClientCanWrite = false
        atomicRetirement = false
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        atomicRetirement = true
        mutationAtPublish = true
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        mutationAtPublish = false
        failOnPublish = true
        assertThrows(IOException::class.java) { publish(migration) }
        assertPreserved()
        failOnPublish = false
        publish(migration)
        assertRecovered(migration.to, pin)
    }

    @Test fun addedSourceBetweenStagingAndVerificationBlocksPublicationEvenWithSameRevision() {
        val migration = enable()
        addedSource = original.last().first.copy(id = UUID.randomUUID())
        // Re-enumeration independently catches an unchanged frontier.
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        assertEquals(0, verified)
        assertPreserved()
        addedSource = null
        sourceSnapshot = UUID.randomUUID()
        assertThrows(IllegalStateException::class.java) { publish(migration) }
        assertThrows(IllegalStateException::class.java) { enable() }
        assertPreserved()
        client(writer).cancel(migration)
        assertNull(draft)
    }

    @Test fun restartRemovesOnlyAbandonedJournaledPlaintextAndPreservesExistingRecovery() {
        val parent = temp.newFolder()
        val existing = File(parent, "previous").apply { mkdir() }
        val retained = File(existing, "chat").apply { writeText("previous verified archive") }
        val unowned = File(parent, "restore-${UUID.randomUUID()}").apply { mkdir() }
        val other = File(unowned, UUID.randomUUID().toString()).apply { writeText("unrelated") }
        val destination = File(parent, "next")
        lateinit var journal: File
        lateinit var marker: ByteArray
        lateinit var scratch: File
        val part = UUID.randomUUID().toString()
        assertThrows(CancellationException::class.java) {
            ProtectionRecovery.stage(destination) { dir ->
                scratch = dir
                File(dir, part).writeText("partial")
                journal = parent.listFiles()!!.single { it.name.endsWith(".lease") }
                marker = journal.readBytes()
                ProtectionRecovery.cleanInterrupted(parent)
                assertTrue(File(dir, part).isFile)
                throw CancellationException()
            }
        }
        assertFalse(scratch.exists())
        // Reproduce the exact durable image before finally, with the process lease gone.
        journal.writeBytes(marker)
        check(scratch.mkdir())
        File(scratch, part).writeText("partial")
        // Fresh client starts with no PIN and a different signed-in account.
        client(Client().also { it.connected = scope.copy(account = 4124L) }, parent)
        client(parent = parent)
        assertFalse(scratch.exists())
        assertFalse(journal.exists())
        assertFalse(destination.exists())
        assertEquals("unrelated", other.readText())
        assertThrows(IllegalStateException::class.java) {
            ProtectionRecovery.stage(existing) { fail("Overwriting a recovery") }
        }
        assertEquals("previous verified archive", retained.readText())
    }

    @Test fun wrongAccountOrBrokenReadbackNeverReplacesCurrentGeneration() {
        val migration = enable()
        val reader = Client()
        val verification = client(reader) { if (verified > 1) reader.connected = scope.copy(account = 123) }
        assertThrows(IllegalStateException::class.java) { verification.verifyAndPublish(migration, true, pin) }
        assertPreserved()
        val payload = checkNotNull(draft).bytes.getValue(ArchivePart.MEDIA.ordinal)
        payload[payload.lastIndex]++
        assertThrows(Exception::class.java) { publish(migration) }
        assertPreserved()
        payload[payload.lastIndex]--
        publish(migration)
        payload[payload.lastIndex]++
        val parent = temp.newFolder()
        assertThrows(Exception::class.java) { client(parent = parent).restore(migration.to, File(parent, "invalid"), pin) }
        assertTrue(parent.listFiles().orEmpty().isEmpty())
    }

    @Test fun existingClientsStillOpenStandardAndLegacyArchivesWithoutChangingRecovery() = runBlocking {
        for (format in listOf("v2", "v3", "protected-v3")) {
            val channel = CloudChatVaultTest.SyntheticChannel()
            fun fresh() = AccountWrites(19, channel, temp.newFolder(), ByteArray(32), { true }, gapMillis = 1)
            val password = "Synthetic legacy 123".toCharArray()
            val file = temp.newFile().apply { writeText("private test photo") }
            val digest = fullHash(file)
            fresh().open(if (format == "v2") password else charArrayOf(), true).use {
                if (format == "protected-v3") it.protect(password)
                it.syncMedia(file, digest, format != "v3")
            }
            val rows = channel.rows.toList()
            if (format != "v3") {
                assertTrue(runCatching { fresh().open(pin) }.isFailure)
                assertTrue(runCatching { fresh().open(charArrayOf()) }.isFailure)
            }
            fresh().open(if (format == "v3") charArrayOf() else password).use {
                val destination = temp.newFolder().resolve("retrieved")
                it.restoreMedia(digest, destination)
                assertEquals(digest, fullHash(destination))
                if (format != "v3") assertNull(it.thumbnail(digest))
            }
            channel.rows += rows.last().copy(caption = "W2T4:unsupported", messageId = 100)
            assertTrue(runCatching { fresh().open(if (format == "v3") charArrayOf() else password) }.isFailure)
            channel.rows.removeAt(channel.rows.lastIndex)
            assertEquals(rows, channel.rows)
            assertEquals(1, channel.created)
        }
    }
}
