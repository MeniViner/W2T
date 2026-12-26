package w2t.cloud

import com.drdisagree.teledrive.core.crypto.PassphraseKdf
import com.drdisagree.teledrive.core.crypto.StreamCrypto
import java.io.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/** App-side pacing only. No offline or server-side rate guarantee is implied. */
internal data class PinAttempt(val failures: Int = 0, val until: Long = 0) {
    fun reserve(now: Long): PinAttempt {
        check(now >= until)
        val delay = minOf(3_600_000L, 1_000L shl failures.coerceIn(0, 12))
        return PinAttempt(failures.coerceIn(0, 12) + 1, Math.addExact(now, delay))
    }
}

internal enum class ArchiveAccess { STANDARD, PIN, LEGACY }
internal enum class ArchivePart { INDEX, TRANSCRIPT, MEDIA, PREVIEW, RETAINED }
internal data class ArchiveScope(val account: Long, val channel: Long, val archive: UUID)
internal data class Generation(
    val scope: ArchiveScope, val revision: UUID, val version: Int, val access: ArchiveAccess,
    val parent: UUID? = null
)
internal data class ProtectedPart(val id: UUID, val kind: ArchivePart, val size: Long, val digest: String)
internal enum class ProtectionChange { ENABLE, CHANGE_PIN, DISABLE }

internal data class Migration(
    val from: Generation, val to: Generation, val writer: UUID, val operation: ProtectionChange,
    val sourceSnapshot: UUID
)

/** The only public envelope fields. No PIN, filenames, logical object ids, keys, or clear previews. */
internal class SealedCatalog(val salt: ByteArray, val encrypted: ByteArray)

/**
 * Authenticated, independent client view. The only implementation is synthetic test storage.
 * All mutations compare the active generation, authenticated scope and exact pending migration
 * inside their own transaction. Pending data is private to the migration until publication,
 * particularly when disabling a PIN. A restart must read the same pending catalog and immutable
 * completed slots. A failed slot upload never counts as complete.
 */
internal interface ProtectionStore {
    val client: UUID
    fun authenticated(): ArchiveScope
    fun current(): Generation
    fun pending(): Migration?
    /** Fences the complete source inventory before enumeration. Even a new document that
     * leaves the revision number unchanged invalidates this token. Check inside begin and
     * publish transactions too. Pending migration uploads do not change this token. */
    fun sourceSnapshot(source: Generation): UUID
    /** Fully reconciled, verified source, including historical ordinary documents and previews. */
    fun ordinaryInventory(source: Generation): List<ProtectedPart>
    fun ordinaryContent(source: Generation, part: ProtectedPart): InputStream
    /** Fresh 32-byte copy from independent standard account recovery. Never persisted here. */
    fun accountKey(scope: ArchiveScope): ByteArray
    fun catalog(version: Generation): SealedCatalog
    fun content(version: Generation, slot: Int): InputStream
    fun completed(change: Migration): Set<Int>
    fun begin(change: Migration, catalog: SealedCatalog, requiredBytes: Long)
    fun stage(change: Migration, slot: Int, write: (OutputStream) -> Unit)
    fun discard(change: Migration)

    /** Persist a failed-attempt reservation before checking a PIN, even across interruption. */
    fun updateAttempt(version: Generation, reserve: (PinAttempt) -> PinAttempt)
    fun clearAttempts(version: Generation)

    /**
     * Frozen object inventory token. Changes to source, candidate, historical ordinary copies,
     * preview history or competing writers must invalidate this token.
     */
    fun snapshot(change: Migration): UUID
    /** Atomic CAS or refuse. Retire all older recovery envelopes and readable histories at the
     * same instant the independently verified replacement becomes readable. Never expose a
     * pending standard envelope, drop the last good revision or admit old-client writes. */
    fun publish(change: Migration, snapshot: UUID, verifiedCatalog: SealedCatalog)
}

/**
 * Isolated migration protocol, intentionally not a CloudWire adapter. Telegram currently has no
 * verified way to atomically retire all old generations, ordinary files AND thumbnail history.
 * A series of delete calls cannot satisfy [ProtectionStore.publish]. No Android route may offer
 * this conversion until that prerequisite and independent recovery have been demonstrated.
 *
 * V2 and protected V3 stay on AccountWrites.open with their original passphrase. Only a complete,
 * verified ordinary V3 export can enter here. In V4, device lock and Telegram 2FA cannot recover
 * a lost PIN. Standard recovery depends on verified account access and provides no independent
 * secrecy against that account. Changing a PIN cannot retract a previously exported copy.
 */
internal class ProtectionMigration(
    private val store: ProtectionStore,
    private val privateRecoveryParent: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val checkpoint: () -> Unit = {}
) {
    // Startup cleanup must run even if there is no network, account, or valid PIN.
    init { ProtectionRecovery.cleanInterrupted(privateRecoveryParent) }

    private val crypto = StreamCrypto()
    private val kdf = PassphraseKdf()
    private val random = SecureRandom()

    private fun checkOwner(head: Generation) {
        checkpoint()
        check(store.authenticated() == head.scope && store.current() == head)
    }

    private fun checkPending(change: Migration, requireSnapshot: Boolean = true) {
        checkOwner(change.from)
        check(store.pending() == change && change.to.scope == change.from.scope)
        check(change.to.version == 4 && change.to.access == target(change.from, change.operation))
        check(change.to.parent == change.from.revision && change.to.revision != change.from.revision)
        if (requireSnapshot) check(store.sourceSnapshot(change.from) == change.sourceSnapshot)
    }

    private fun target(source: Generation, choice: ProtectionChange): ArchiveAccess {
        check(source.version == 4 || source.version == 3 && source.access == ArchiveAccess.STANDARD)
        return when (choice) {
            ProtectionChange.ENABLE -> {
                check(source.access == ArchiveAccess.STANDARD)
                ArchiveAccess.PIN
            }
            ProtectionChange.CHANGE_PIN, ProtectionChange.DISABLE -> {
                check(source.access == ArchiveAccess.PIN)
                if (choice == ProtectionChange.DISABLE) ArchiveAccess.STANDARD else ArchiveAccess.PIN
            }
        }
    }

    private class Inventory(val parts: List<ProtectedPart>, val keys: List<ByteArray>) : Closeable {
        override fun close() = keys.forEach { it.fill(0) }
    }

    private fun validate(parts: List<ProtectedPart>): List<ProtectedPart> {
        require(parts.size in 1..MAX_PARTS && parts.any { it.kind == ArchivePart.INDEX })
        require(parts.any { it.kind == ArchivePart.TRANSCRIPT })
        require(parts.map { it.id }.toSet().size == parts.size)
        for (part in parts) {
            require(part.size in 0..MAX_FILE_BYTES && part.digest.matches(SHA256))
        }
        return parts
    }

    private fun secret(version: Generation, salt: ByteArray, pin: CharArray?): ByteArray {
        require(salt.size == 16 && version.version == 4)
        return when (version.access) {
            ArchiveAccess.PIN -> {
                require(pin != null && pin.size >= 6 && pin.all { it in '0'..'9' })
                kdf.deriveKey(pin, salt, 600_000)
            }
            ArchiveAccess.STANDARD -> {
                require(pin == null)
                store.accountKey(version.scope).also { check(it.size == 32) }
            }
            ArchiveAccess.LEGACY -> error("Use original archive unlock")
        }
    }

    private fun encode(version: Generation, pin: CharArray?, data: Inventory): SealedCatalog {
        val salt = kdf.newSalt()
        val key = secret(version, salt, pin)
        val buffer = object : ByteArrayOutputStream() { fun erase() = buf.fill(0) }
        try {
            DataOutputStream(buffer).use { out ->
                out.writeUTF(identity(version))
                out.writeInt(data.parts.size)
                data.parts.forEachIndexed { i, row ->
                    out.writeUTF(row.id.toString())
                    out.writeUTF(row.kind.name)
                    out.writeLong(row.size)
                    out.writeUTF(row.digest)
                    out.write(data.keys[i])
                }
            }
            val bytes = buffer.toByteArray()
            return try { SealedCatalog(salt, crypto.encryptBytes(key, bytes)) }
            finally { bytes.fill(0) }
        } finally {
            buffer.erase()
            key.fill(0)
        }
    }

    // On disable, do not even stage an account-readable catalog. Seal the candidate's
    // already account-encrypted envelope under the old PIN until the verification client
    // confirms the exposure change. The inner envelope is released only in the commit.
    private fun sealPending(change: Migration, catalog: SealedCatalog, oldPin: CharArray?): SealedCatalog {
        if (change.operation != ProtectionChange.DISABLE) return catalog
        val key = secret(change.from, catalog.salt, oldPin)
        return try { SealedCatalog(catalog.salt, crypto.encryptBytes(key, catalog.encrypted)) }
        finally { key.fill(0); catalog.encrypted.fill(0) }
    }

    private fun readPending(change: Migration, oldPin: CharArray?): SealedCatalog {
        val sealed = store.catalog(change.to)
        require(sealed.encrypted.size in 1..MAX_CATALOG_BYTES)
        if (change.operation != ProtectionChange.DISABLE) return sealed
        require(oldPin != null)
        store.updateAttempt(change.from) { it.reserve(clock()) }
        val key = secret(change.from, sealed.salt, oldPin)
        val inner = try { crypto.decryptBytes(key, sealed.encrypted) } finally { key.fill(0) }
        store.clearAttempts(change.from)
        return SealedCatalog(sealed.salt, inner)
    }

    private fun unlock(version: Generation, pin: CharArray?, candidate: SealedCatalog? = null): Inventory {
        check(store.authenticated() == version.scope)
        if (version.version == 3) {
            require(version.access == ArchiveAccess.STANDARD && pin == null)
            return Inventory(validate(store.ordinaryInventory(version)), emptyList())
        }
        val encrypted = candidate ?: store.catalog(version)
        require(encrypted.encrypted.size in 1..MAX_CATALOG_BYTES)
        if (version.access == ArchiveAccess.PIN) {
            require(pin != null)
            store.updateAttempt(version) { it.reserve(clock()) }
        }
        val key = secret(version, encrypted.salt, pin)
        val bytes = try { crypto.decryptBytes(key, encrypted.encrypted) } finally { key.fill(0) }
        val keys = mutableListOf<ByteArray>()
        try {
            val data = DataInputStream(bytes.inputStream())
            require(data.readUTF() == identity(version))
            val count = data.readInt()
            require(count in 1..MAX_PARTS)
            val parts = List(count) {
                val row = ProtectedPart(UUID.fromString(data.readUTF()), ArchivePart.valueOf(data.readUTF()),
                    data.readLong(), data.readUTF())
                ByteArray(32).also { keys.add(it); data.readFully(it) }
                row
            }
            require(data.read() == -1)
            validate(parts)
            check(store.authenticated() == version.scope)
            if (version.access == ArchiveAccess.PIN) store.clearAttempts(version)
            return Inventory(parts, keys)
        } catch (failure: Throwable) {
            keys.forEach { it.fill(0) }
            throw failure
        } finally { bytes.fill(0) }
    }

    /** Explicit consent names the exact current generation and change. Caller arrays are consumed. */
    fun stage(
        from: Generation, operation: ProtectionChange, confirmed: Boolean,
        oldPin: CharArray? = null, newPin: CharArray? = null, repeatPin: CharArray? = null
    ): Migration {
        try {
            require(confirmed)
            checkOwner(from)
            val mode = target(from, operation)
            if (mode == ArchiveAccess.PIN) {
                require(newPin != null && newPin.size >= 6 && newPin.all { it in '0'..'9' })
                require(newPin.contentEquals(repeatPin) && !newPin.contentEquals(oldPin))
            } else require(newPin == null && repeatPin == null)
            val snapshot = store.sourceSnapshot(from)
            unlock(from, oldPin).use { source ->
                val prior = store.pending()
                val change = if (prior != null) {
                    check(prior.writer == store.client && prior.from == from && prior.operation == operation)
                    prior
                } else {
                    val next = Generation(from.scope, UUID.randomUUID(), 4, mode, from.revision)
                    val migration = Migration(from, next, store.client, operation, snapshot)
                    val keys = List(source.parts.size) { ByteArray(32).also(random::nextBytes) }
                    Inventory(source.parts, keys).use {
                        val manifest = sealPending(migration, encode(next, newPin, it), oldPin)
                        val bytes = source.parts.fold(manifest.encrypted.size.toLong() + manifest.salt.size) { sum, part ->
                            Math.addExact(sum, crypto.storedSize(part.size))
                        }
                        checkOwner(from)
                        store.begin(migration, manifest, bytes)
                    }
                    migration
                }
                checkPending(change)
                unlock(change.to, newPin, readPending(change, oldPin)).use { staged ->
                    check(source.parts == staged.parts)
                    val completed = store.completed(change)
                    for ((slot, part) in source.parts.withIndex()) {
                        if (slot in completed) continue
                        checkPending(change)
                        val input = if (from.version == 3) store.ordinaryContent(from, part)
                            else ProtectedInputStream(store.content(from, slot), source.keys[slot], part.size, crypto)
                        input.use {
                            store.stage(change, slot) { output ->
                                val checked = VerifiedSource(it, part) { checkPending(change) }
                                crypto.encryptStream(staged.keys[slot], checked, output)
                                checked.finish()
                                checkPending(change)
                            }
                        }
                    }
                }
                checkPending(change)
                return change
            }
        } finally {
            oldPin?.fill('\u0000')
            newPin?.fill('\u0000')
            repeatPin?.fill('\u0000')
        }
    }

    /** Must run on a different authenticated installation, using only received objects and PIN. */
    fun verifyAndPublish(change: Migration, confirmed: Boolean, pin: CharArray? = null) {
        try {
            require(confirmed && store.client != change.writer)
            checkPending(change)
            val frozen = store.snapshot(change)
            val catalog = readPending(change, pin)
            val targetPin = pin.takeIf { change.to.access == ArchiveAccess.PIN }
            unlock(change.to, targetPin, catalog).use { staged ->
                check(store.completed(change) == staged.parts.indices.toSet())
                if (change.from.version == 3) check(store.ordinaryInventory(change.from) == staged.parts)
                for (slot in staged.parts.indices) {
                    checkPending(change)
                    verifyPart(change.to, staged, slot, null) { checkPending(change) }
                }
            }
            checkPending(change)
            store.publish(change, frozen, catalog)
        } finally { pin?.fill('\u0000') }
    }

    fun cancel(change: Migration) {
        checkPending(change, requireSnapshot = false)
        check(store.client == change.writer)
        store.discard(change)
    }

    /** Private, caller-owned recovery directory. Failed data is never visible at the target. */
    fun restore(head: Generation, destination: File, pin: CharArray? = null): List<ProtectedPart> {
        try {
            checkOwner(head)
            require(head.version == 4 && destination.absoluteFile.parentFile?.canonicalFile == privateRecoveryParent.canonicalFile)
            unlock(head, pin).use { archive ->
                ProtectionRecovery.stage(destination) { scratch ->
                    for ((slot, part) in archive.parts.withIndex()) {
                        checkOwner(head)
                        FileOutputStream(File(scratch, part.id.toString())).use {
                            verifyPart(head, archive, slot, it) { checkOwner(head) }
                            it.fd.sync()
                        }
                    }
                    checkOwner(head)
                }
                return archive.parts
            }
        } finally { pin?.fill('\u0000') }
    }

    private fun verifyPart(
        version: Generation, archive: Inventory, index: Int, out: OutputStream?, check: () -> Unit
    ) {
        val part = archive.parts[index]
        store.content(version, index).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            crypto.decryptStream(archive.keys[index], input, object : OutputStream() {
                override fun write(b: Int) = error("Block output required")
                override fun write(b: ByteArray, off: Int, len: Int) {
                    check()
                    size += len
                    require(size <= part.size)
                    digest.update(b, off, len)
                    out?.write(b, off, len)
                }
            })
            verifyDigest(part, size, digest)
        }
    }

    private companion object {
        const val MAX_PARTS = 100_000
        const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
        const val MAX_CATALOG_BYTES = 20 * 1024 * 1024
        val SHA256 = Regex("[a-f0-9]{64}")
        fun identity(value: Generation) = with(value) {
            "W2T/$version/${scope.account}/${scope.channel}/${scope.archive}/$revision/$parent/${access.name}"
        }
    }
}
