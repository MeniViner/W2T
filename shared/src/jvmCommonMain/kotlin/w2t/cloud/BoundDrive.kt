package w2t.cloud

import com.drdisagree.teledrive.core.crypto.PassphraseKdf
import com.drdisagree.teledrive.core.crypto.StreamCrypto
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.*
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import w2t.archive.*
import w2t.drive.*
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).hex()
private fun mac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key,"HmacSHA256"))
    doFinal(text.toByteArray())
}

fun fullHash(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            md.update(buffer, 0, n)
        }
    }
    return md.digest().hex()
}

class WritePaused(val until: Long?) : IOException()
class UncertainWrite : IOException()

/** One per authenticated account. The journal key is independent of the archive passphrase. */
class AccountWrites(
    val account: Long, val wire: CloudWire, val directory: File, journalKey: ByteArray,
    private val alive: () -> Boolean, private val clock: () -> Long = System::currentTimeMillis,
    gapMillis: Long = 6000, scope: String = "", destinationSlot: String = ""
) {
    private val scheduler = WriteScheduler(directory, account.toString(), journalKey, gapMillis, clock)
    private val suffix = if (scope.isEmpty()) "" else {
        require(scope.matches(Regex("[a-z0-9][a-z0-9_-]{0,31}")))
        "-$scope"
    }
    private val creation = File(directory, "creation-$account$suffix")
    private val bindLock = Mutex()
    // A confirmed recovery uses a separate local pointer. The old one stays intact.
    // Never change the marker/key namespace or the account-wide writer journal.
    private val destinationSuffix = if (destinationSlot.isEmpty()) suffix else {
        require(destinationSlot.matches(Regex("[0-9a-f]{64}")))
        "$suffix.recovered-$destinationSlot"
    }
    private val known = File(directory, "destination-$account$destinationSuffix")
    private val destinationKey = mac(journalKey, "w2t/destination/$account$destinationSuffix")

    private fun remembered(): CloudDrive? {
        if (!known.exists()) return null
        require(known.length() in 1..2048)
        val data = StreamCrypto().decryptBytes(destinationKey, known.readBytes())
        return DataInputStream(data.inputStream()).use {
            val saved = CloudDrive(account, it.readLong(), it.readUTF())
            check(it.read() == -1 && saved.chatId != 0L)
            saved
        }
    }

    private fun remember(drive: CloudDrive) {
        remembered()?.let { check(it == drive); return }
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { it.writeLong(drive.chatId); it.writeUTF(drive.marker) }
        val temp = File.createTempFile("destination-", ".tmp", directory)
        try {
            FileOutputStream(temp).use {
                it.write(StreamCrypto().encryptBytes(destinationKey, data.toByteArray()))
                it.fd.sync()
            }
            Files.move(temp.toPath(), known.toPath(), ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    // Cached media reads must enforce the same generation as network responses, without
    // querying Telegram on every frame or inventory lookup.
    internal fun requireCurrent() = check(alive()) { "Session closed" }

    suspend fun validate() {
        requireCurrent()
        check(wire.account() == account)
        requireCurrent()
    }

    // Bound only the read-only channel lookup, including both identity checks.
    // Never turn a partial listing into permission to create a channel.
    suspend fun discover(): Discovery = withTimeoutOrNull(30_000L) {
        validate()
        val prior = remembered()
        val result = if (prior == null) wire.discover(account) else {
            val found = wire.discoverKnown(prior)
            if (found == Discovery.Found(prior)) found else Discovery.Inaccessible
        }
        validate()
        result
    } ?: throw IOException("Archive lookup timed out")

    private fun operation(identity: String) = WriteOperation(
        UUID.nameUUIDFromBytes(identity.toByteArray()), if (identity.startsWith("remove/")) WriteKind.DELETE else WriteKind.UPLOAD, hash(identity)
    )

    internal fun pendingMatch(): ((String) -> Boolean)? {
        val pending = scheduler.pendingOperation() ?: return null
        return { identity -> operation(identity) == pending }
    }

    internal fun forgetRemoved(id: String, messageId: Long) = scheduler.forgetRemoved(operation(id),messageId)

    internal fun accepted(id: String, temporaryId: Long) = scheduler.accepted(operation(id), temporaryId)

    internal fun needsReconciliation(id: String) = scheduler.pendingOperation() == operation(id)

    internal suspend fun submit(identity: String, lookup: suspend () -> Long?, send: suspend () -> Long): Long =
        submitPrepared(identity, lookup) { submitting -> submitting(); send() }

    /** The transport boundary must be marked before the first possible external mutation.
     * After that point even a failure without a pending id is an uncertain write. */
    internal suspend fun submitPrepared(
        identity: String, lookup: suspend () -> Long?, prepare: suspend (submitting: () -> Unit) -> Long
    ): Long {
        val op = operation(identity)
        val parent = currentCoroutineContext()[Job]
        val guard = object : GuardedWrites {
            override fun authorized(account: String, op: WriteOperation) =
                alive() && parent?.isActive == true && account == this@AccountWrites.account.toString()

            private fun invoke(block: suspend () -> Long?): WriteReceipt = try {
                runBlocking(parent ?: EmptyCoroutineContext) {
                    validate()
                    block()?.let { WriteReceipt.Final(it) } ?: WriteReceipt.Unknown
                }
            } catch (e: SubmissionRefused) {
                WriteReceipt.RateLimit(e.seconds?.times(1000L), rejectedBeforeAcceptance = true)
            } catch (e: TelegramException) {
                if (!e.isRateLimit) throw e
                WriteReceipt.RateLimit(e.retryAfterSeconds?.times(1000L))
            }
            override fun send(op: WriteOperation): WriteReceipt {
                var attempted = false
                return try {
                    val receipt = invoke {
                        prepare {
                            requireCurrent()
                            check(parent?.isActive == true)
                            attempted = true
                        }
                    }
                    if (!attempted && receipt is WriteReceipt.RateLimit)
                        receipt.copy(rejectedBeforeAcceptance = true)
                    else receipt
                } catch (failure: Throwable) {
                    if (!attempted) scheduler.discardUnsubmitted(op)
                    throw failure
                }
            }
            override fun reconcile(op: WriteOperation, pendingId: Long?) = invoke(lookup)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val result = withContext(Dispatchers.IO) { scheduler.execute(op, guard) }) {
                is WriteResult.Done -> return result.messageId
                is WriteResult.Wait -> {
                    val wait = result.untilMillis - clock()
                    if (wait > 6500 || scheduler.pendingOperation() != null) throw WritePaused(result.untilMillis)
                    delay(wait.coerceAtLeast(1))
                }
                WriteResult.Review -> throw WritePaused(null)
                WriteResult.Denied -> error("Session closed")
                else -> throw UncertainWrite()
            }
        }
    }

    private fun key(pass: CharArray, salt: String): ByteArray {
        require(pass.size >= 12 && salt.matches(Regex("[a-f0-9]{32}")))
        return PassphraseKdf().deriveKey(pass, "w2t/v2/$account$suffix/$salt".toByteArray(), 600000)
    }

    private fun marker(key: ByteArray, salt: String) =
        "#w2t-v2:$salt:" + mac(key, "owner/$account/$salt").hex()

    // Standard channels have a public format identifier. It is not a confidentiality key.
    private fun standardMarker(salt: String) = "#w2t-v3:$salt:" + hash("standard/$account/$suffix/$salt")

    private fun bindKey(pass: CharArray, marker: String): ByteArray {
        val salt = marker.split(':').getOrNull(1) ?: error("Unknown drive")
        if (marker.startsWith("#w2t-v3:")) {
            require(marker == standardMarker(salt))
            return MessageDigest.getInstance("SHA-256").digest(marker.toByteArray())
        }
        val secret = key(pass, salt)
        if (!MessageDigest.isEqual(marker(secret, salt).toByteArray(), marker.toByteArray())) {
            secret.fill(0)
            error("Incorrect passphrase or marker")
        }
        return secret
    }

    /** Authenticate a candidate without a write, enrollment or a change to the known channel. */
    suspend fun inspectStandard(candidate: CloudDrive): BoundDrive = bindLock.withLock {
        inspectStandardLocked(candidate)
    }

    private suspend fun inspectStandardLocked(candidate: CloudDrive): BoundDrive {
        validate()
        check(!creation.exists() && scheduler.pendingOperation() == null)
        require(candidate.account == account && candidate.marker.startsWith("#w2t-v3:"))
        val secret = bindKey(charArrayOf(), candidate.marker)
        val bound = try {
            BoundDrive(this, candidate, mac(secret, "channel/$account/${candidate.chatId}/${candidate.marker}"))
        } finally { secret.fill(0) }
        try {
            bound.authenticate(false)
            check(!bound.needsPassword && scheduler.pendingOperation() == null)
            requireCurrent()
            return bound
        } catch (failure: Throwable) {
            bound.close()
            throw failure
        }
    }

    suspend fun rememberRecovery(candidate: CloudDrive) = bindLock.withLock {
        require(destinationSuffix != suffix && candidate.account == account)
        val expected = hash("$account:${candidate.chatId}:${candidate.marker}")
        require(destinationSuffix == "$suffix.recovered-$expected")
        inspectStandardLocked(candidate).use {
            check(!it.onlySeal())
            requireCurrent()
            remember(candidate)
        }
    }

    /** Recheck channel ownership and its authenticated seal before accepting a device key. */
    suspend fun resume(drive: CloudDrive, key: ByteArray): BoundDrive = bindLock.withLock {
        require(drive.account == account && key.size in listOf(32,64) && !creation.exists())
        val bound = BoundDrive(this, drive, key.copyOfRange(0,32))
        if (key.size == 64) bound.restoreProtection(key.copyOfRange(32,64))
        try {
            bound.authenticate(false)
            if (bound.needsPassword) throw MediaPasswordRequired()
            requireCurrent()
            remember(drive)
            return bound
        } catch (failure: Throwable) {
            bound.close()
            throw failure
        }
    }

    /** Creation is a distinct user gesture. Never infer absence after an exception. */
    suspend fun open(password: CharArray, create: Boolean = false): BoundDrive = bindLock.withLock {
        val found = discover()
        val marker = when (found) {
            Discovery.Missing -> {
                check(create)
                if (creation.exists()) {
                    val previous = creation.readText()
                    // A journal entry could already have reached Telegram. Only discard a local
                    // preparation when the durable scheduler proves no write was submitted.
                    if (scheduler.recorded(operation("create/$account/$previous"))) throw UncertainWrite()
                    check(creation.delete())
                }
                val salt = PassphraseKdf().newSalt().hex()
                val value = if (password.isEmpty()) standardMarker(salt) else {
                    val k = key(password, salt)
                    try { marker(k, salt) } finally { k.fill(0) }
                }
                check(creation.createNewFile())
                FileOutputStream(creation).use { it.write(value.toByteArray()); it.fd.sync() }
                value
            }
            is Discovery.Found -> {
                check(!create && found.drive.account == account)
                found.drive.marker
            }
            else -> error("Ambiguous or inaccessible drive")
        }
        val secret = bindKey(password, marker)
        try {
            var created: CloudDrive? = null
            val initializing = creation.exists()
            if (initializing) {
                check(creation.readText() == marker)
                submitPrepared("create/$account/$marker", {
                    val drive = (discover() as? Discovery.Found)?.drive
                    if (drive?.marker == marker && drive.account == account) {
                        wire.verify(drive)
                        requireCurrent()
                        1L
                    } else null
                }) { submitting ->
                    check(create && discover() == Discovery.Missing)
                    submitting()
                    val d = wire.create(account, marker)
                    requireCurrent()
                    check(d.account == account && d.marker == marker)
                    wire.verify(d)
                    requireCurrent()
                    created = d
                    1L
                }
            }
            val drive = created ?: (found as? Discovery.Found)?.drive ?: throw UncertainWrite()
            check(drive.account == account && drive.marker == marker)
            requireCurrent()
            wire.verify(drive)
            requireCurrent()
            val bound = BoundDrive(this, drive, mac(secret,"channel/$account/${drive.chatId}/$marker"))
            try {
                bound.authenticate(initializing)
                if (bound.standard && password.isNotEmpty()) bound.protect(password)
                if (bound.needsPassword) throw MediaPasswordRequired()
                requireCurrent()
                remember(drive)
                if (initializing) check(creation.delete())
                bound
            } catch (failure: Throwable) {
                bound.close()
                throw failure
            }
        } finally { secret.fill(0) }
    }
}

class MediaPasswordRequired : IOException()
data class BackupObject(
    val file: CloudFile, val messageId: Long, val date: Long, val kind: String,
    val locator: String = ""
) {
    val encrypted get() = kind != "raw"
}

data class CloudFile(val label: String, val name: String, val bytes: Long, val sha256: String, val originalMillis: Long? = null)

class BoundDrive internal constructor(
    private val session: AccountWrites, val drive: CloudDrive, private val key: ByteArray
) : Closeable {
    val identity = "${drive.account}:${drive.chatId}:${drive.marker}"
    private val wire = session.wire
    private val crypto = StreamCrypto()
    @Volatile private var closed = false
    val standard = drive.marker.startsWith("#w2t-v3:")
    private var protection: ByteArray? = null
    private var expectedTag: String? = null
    val needsPassword get() = standard && expectedTag != null && protection == null
    val canEncrypt get() = !standard || protection != null

    internal fun restoreProtection(value: ByteArray) {
        check(standard && value.size == 32)
        protection = value
    }

    fun protect(pass: CharArray) {
        check(!closed && standard && pass.size >= 12)
        val derived = PassphraseKdf().deriveKey(pass,"protect/$identity".toByteArray(),600000)
        if (expectedTag != null && expectedTag != mac(derived,"check").hex()) {
            derived.fill(0)
            throw MediaPasswordRequired()
        }
        protection?.fill(0)
        protection = derived
    }

    override fun close() { closed = true; cached = null; key.fill(0); protection?.fill(0) }

    fun wrapKey(encrypt: (ByteArray) -> ByteArray): ByteArray {
        check(!closed)
        val copy = protection?.let { key + it } ?: key.copyOf()
        return try { encrypt(copy) } finally { copy.fill(0) }
    }

    private fun requireOpen() {
        check(!closed)
        session.requireCurrent()
    }

    private suspend fun verify() {
        check(!closed)
        session.validate()
        wire.verify(drive)
        requireOpen()
    }

    private val seal = "W2T2-" + mac(key,"anchor/$identity").hex()
    private suspend fun listing(): List<RemoteDocument> {
        verify()
        val rows = wire.documents(drive)
        requireOpen()
        require(rows.all { it.chatId == drive.chatId && it.messageId > 0 })
        return rows
    }

    suspend fun onlySeal(): Boolean {
        val row = listing().singleOrNull() ?: return false
        return standard && row.caption == seal && !canEncrypt
    }

    internal suspend fun authenticate(initializing: Boolean) {
        val rows = listing()
        if (initializing && (rows.isEmpty() || rows.any { it.caption == seal })) {
            session.submitPrepared(seal, { listing().singleOrNull { it.caption == seal }?.messageId }) { submitting ->
                check(listing().isEmpty())
                val stub = File.createTempFile("binding-", ".bin", session.directory)
                try {
                    stub.writeBytes(mac(key,"proof/$identity"))
                    verify()
                    submitting()
                    wire.send(drive, stub, seal, { session.accepted(seal, it) }, { _, _ -> }).messageId
                } finally { stub.delete() }
            }
        }
        val current = if (initializing) listing() else rows
        val inventory = parse(current)
        cached = inventory
        // An acknowledgement may have been lost even when a later snapshot already contains
        // the object. Resolve it from the authenticated index before it blocks another write.
        if (standard) {
            val tags = inventory.records("media").values.map { it.first.name }.distinct()
            check(tags.size <= 1)
            expectedTag = tags.singleOrNull()
            if (expectedTag != null && protection != null && expectedTag != mac(protection!!,"check").hex())
                throw MediaPasswordRequired()
        }
        reconcileSubmitted(inventory)
    }

    /** An authenticated catalog can settle the submit journal without certifying any
     * bytes. Keep the object unverified until an independent retrieval succeeds. */
    private suspend fun reconcileSubmitted(inventory: Inventory) {
        val matches = session.pendingMatch() ?: run { unresolved = false; return }
        unresolved = true
        for (ns in listOf("file", "chat", "media","raw")) {
            for ((item, row) in inventory.records(ns).values) {
                val id = mac(key, "$ns/${item.label}/${item.sha256}").hex()
                if (matches(id) && item.sha256 !in inventory.invalid) {
                    val accepted = session.submit(id, { verify(); row.messageId }) { throw UncertainWrite() }
                    check(accepted == row.messageId)
                    unresolved = false
                    return
                }
            }
        }
    }

    private fun caption(namespace: String, file: CloudFile): String {
        val plain = ByteArrayOutputStream()
        DataOutputStream(plain).use {
            it.writeUTF(namespace); it.writeUTF(file.label); it.writeUTF(file.name)
            it.writeLong(file.bytes); it.writeUTF(file.sha256)
            file.originalMillis?.let(it::writeLong)
        }
        return "W2T2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(
            crypto.encryptBytes(mac(key,"index"), plain.toByteArray())
        )
    }

    private class Inventory(
        val frontier: Long,
        val groups: Map<String, Map<String, Pair<CloudFile, RemoteDocument>>>,
        val invalid: Set<String>
    ) {
        fun records(namespace: String) = groups[namespace].orEmpty()
    }

    private val inventoryLock = Mutex()
    @Volatile private var cached: Inventory? = null
    // Hint only. The durable account journal remains authoritative across restarts.
    @Volatile private var interruptedUpload: String? = null
    @Volatile private var unresolved = false
    private val namespaces = setOf("media", "raw", "chat", "file")

    /** Parse each authenticated caption once. A missing seal, duplicate, or unknown W2T row
     * makes the entire listing unsafe to use for publication. Unrelated documents are inert. */
    private fun parse(rows: List<RemoteDocument>, base: Inventory? = null): Inventory {
        if (base == null) check(rows.count { it.caption == seal } == 1)
        val seen = HashSet<Long>()
        var frontier = base?.frontier ?: 0L
        val changed = mutableMapOf<String, MutableMap<String, Pair<CloudFile, RemoteDocument>>>()
        val invalid = base?.invalid.orEmpty().toMutableSet()
        for (row in rows) {
            require(row.chatId == drive.chatId && row.messageId > (base?.frontier ?: 0L) && seen.add(row.messageId))
            frontier = maxOf(frontier, row.messageId)
            if (row.caption == seal && base == null) continue
            if (!row.caption.trimStart().startsWith("W2T", ignoreCase = true)) continue
            require(row.caption.startsWith("W2T2:") && row.caption.length <= 1024)
            val data = crypto.decryptBytes(mac(key, "index"), Base64.getUrlDecoder().decode(row.caption.drop(5)))
            DataInputStream(data.inputStream()).use {
                val ns = it.readUTF()
                require(ns in namespaces)
                val item = CloudFile(it.readUTF(), it.readUTF(), it.readLong(), it.readUTF(),
                    if (it.available() == 8) it.readLong() else null)
                require(it.read() == -1 && item.bytes >= 0 && item.sha256.matches(HEX))
                val group = changed.getOrPut(ns) { base?.records(ns).orEmpty().toMutableMap() }
                require(group.put(item.label, item to row) == null)
                val stored = if (ns == "raw") item.bytes else crypto.storedSize(item.bytes)
                if (ns == "raw" || ns == "media") {
                    require(item.label == mediaId(item.sha256))
                    val other = if (ns == "raw") "media" else "raw"
                    require(item.label !in (changed[other] ?: base?.records(other).orEmpty()))
                    if (row.sizeBytes != stored || row.uniqueFileId.isBlank()) invalid += item.sha256
                } else check(row.sizeBytes == stored)
            }
        }
        return Inventory(frontier, base?.groups.orEmpty() + changed, invalid)
    }

    /** Full snapshots are mandatory at reconciliation, publication and deletion. During a
     * transfer, only append-only accesses can use a proven frontier, scoped to this session. */
    private suspend fun snapshot(full: Boolean = false, delta: Boolean = false): Inventory =
        inventoryLock.withLock {
            val previous = cached
            try {
                requireOpen()
                if (!full && previous != null && !delta) return@withLock previous
                val newer = if (!full && previous != null) {
                    verify()
                    wire.documentsAfter(drive, previous.frontier)
                } else null
                val next = when {
                    newer == null -> parse(listing())
                    newer.isEmpty() -> checkNotNull(previous)
                    else -> parse(newer, previous)
                }
                session.validate()
                check(!closed)
                if (standard) {
                    val tags = next.records("media").values.map { it.first.name }.distinct()
                    if (tags.isNotEmpty() && (tags.size != 1 || tags.first() != expectedTag)) throw MediaPasswordRequired()
                }
                cached = next
                next
            } catch (failure: Throwable) {
                cached = null
                throw failure
            }
        }

    private val HEX = Regex("[a-f0-9]{64}")
    private suspend fun records(namespace: String, fresh: Boolean = false) = snapshot(full = fresh).records(namespace)

    suspend fun files() = records("file", fresh = true).values.map { it.first }

    /** Playback authenticates each requested frame. This is never a restore receipt. */
    fun stream(item: CloudFile): com.drdisagree.teledrive.core.media.MediaByteSource = stream("file", item)

    fun streamMedia(item: BackupObject): com.drdisagree.teledrive.core.media.MediaByteSource {
        require(item.kind == "raw" || item.kind == "media")
        return stream(item.kind, item.file)
    }

    private fun stream(namespace: String, item: CloudFile): com.drdisagree.teledrive.core.media.MediaByteSource {
        val id = mac(key, "$namespace/${item.label}/${item.sha256}").hex()
        return object : com.drdisagree.teledrive.core.media.MediaByteSource {
            private var remote: RemoteDocument? = null
            private var salt: ByteArray? = null
            private var block = -1
            private var buffer = ByteArray(0)
            private var ended = false
            override suspend fun size(): Long {
                check(!ended)
                requireOpen()
                return item.bytes
            }

            override suspend fun read(position: Long, count: Int): ByteArray {
                require(position >= 0 && count >= 0)
                check(!ended)
                requireOpen()
                if (position >= item.bytes || count == 0) return ByteArray(0)
                val doc = remote ?: records(namespace).getValue(item.label).let { (meta, row) ->
                    val stored = if (namespace == "raw") item.bytes else crypto.storedSize(item.bytes)
                    check(meta == item && row.sizeBytes == stored)
                    remote = row
                    row
                }
                val frame = crypto.frameIndexOf(position)
                val start = frame.toLong() * StreamCrypto.CHUNK_SIZE
                if (block != frame) {
                    val length = minOf(item.bytes - start, StreamCrypto.CHUNK_SIZE.toLong()).toInt()
                    buffer.fill(0)
                    block = -1
                    buffer = if (namespace == "raw") wire.range(drive, doc, start, length) else {
                        val header = salt ?: crypto.saltOf(wire.range(drive, doc, 0, crypto.headerSize())).also {
                            check(!ended)
                            requireOpen()
                            salt = it
                        }
                        val data = wire.range(drive, doc, crypto.frameStart(frame), crypto.frameStoredSize(length))
                        check(!ended)
                        requireOpen()
                        check((data.first().toInt() < 0) == (start + length == item.bytes))
                        val secret = contentKey(namespace, id)
                        try { crypto.decryptFrame(secret, header, frame, data) } finally { secret.fill(0) }
                    }
                    requireOpen()
                    check(!ended && buffer.size == length)
                    block = frame
                }
                val from = (position - start).toInt()
                return buffer.copyOfRange(from, from + minOf(count, buffer.size - from))
            }

            override fun close() {
                ended = true
                buffer.fill(0)
                buffer = ByteArray(0)
            }
        }
    }

    /** Only attachment bytes cross this boundary. The key is scoped to this verified channel. */
    private fun mediaId(digest: String): String {
        require(digest.matches(Regex("[a-f0-9]{64}")))
        return mac(key, "media/$digest").hex()
    }

    private fun asBackupObject(kind: String, item: CloudFile, row: RemoteDocument) =
        BackupObject(item, row.messageId, item.originalMillis ?: row.dateSeconds * 1000L, kind,
            hash("$identity/$kind/${row.messageId}/${row.uniqueFileId}/${row.sizeBytes}/${item.sha256}"))

    suspend fun inventory(fresh: Boolean = true): List<BackupObject> {
        val index = snapshot(full = fresh)
        return listOf("raw", "media", "file").flatMap { kind ->
            index.records(kind).values.mapNotNull { (item, row) ->
                if (item.sha256 in index.invalid) null else asBackupObject(kind, item, row)
            }
        }
    }

    suspend fun mediaObject(digest: String): BackupObject? {
        val index = snapshot()
        if (digest in index.invalid) return null
        val label = mediaId(digest)
        val kind = if (label in index.records("raw")) "raw" else "media"
        val (item, row) = index.records(kind)[label] ?: return null
        return asBackupObject(kind, item, row)
    }

    /** Scope an independent transcript/index receipt to this exact remote representation. */
    suspend fun chatLocator(label: String): String {
        val (item, row) = records("chat").getValue(label)
        check(item.sha256 == label && row.uniqueFileId.isNotBlank())
        return asBackupObject("chat", item, row).locator
    }

    suspend fun thumbnail(digest: String): ByteArray? {
        val item = mediaObject(digest)?.takeIf { it.kind == "raw" } ?: return null
        val (meta, row) = records("raw")[item.file.label] ?: return null
        check(meta.sha256 == digest && row.messageId == item.messageId)
        verify()
        return wire.thumbnail(drive, row).also { session.validate(); check(!closed) }
    }

    private fun contentKey(ns: String, id: String): ByteArray {
        val base = if (standard && ns == "media") protection ?: throw MediaPasswordRequired() else key
        return mac(base,"content/$id")
    }

    suspend fun syncMedia(source: File, digest: String, encrypted: Boolean = !standard, originalMillis: Long? = null) {
        val label = mediaId(digest)
        require(source.isFile && fullHash(source) == digest)
        val index = snapshot()
        check(digest !in index.invalid)
        // Never republish an older protected object as a readable file after changing defaults.
        if (index.records(if (encrypted) "raw" else "media").containsKey(label)) return
        val name = when {
            !encrypted -> source.name
            !standard -> ""
            else -> mac(protection ?: throw MediaPasswordRequired(),"check").hex()
        }
        if (encrypted && standard) {
            check(expectedTag == null || expectedTag == name)
            expectedTag = name
        }
        val kind = if (encrypted) "media" else "raw"
        val item = index.records(kind)[label]?.first ?: CloudFile(label,name,source.length(),digest,originalMillis)
        require(item.sha256 == digest && item.bytes == source.length())
        put(kind,item,source) { _, _ -> }
    }

    suspend fun remove(item: BackupObject) {
        require(item.kind in listOf("raw","media","file"))
        val file = item.file
        val id = mac(key,"${item.kind}/${file.label}/${file.sha256}").hex()
        val operation = "remove/$id/${item.messageId}"
        suspend fun current() = records(item.kind, fresh = true)[file.label]?.also {
            require(it.first == file && it.second.messageId == item.messageId)
        }?.second
        session.submitPrepared(operation, { if (current() == null) item.messageId else null }) { submitting ->
            val message = checkNotNull(current())
            verify()
            submitting()
            wire.remove(drive,message)
            item.messageId
        }
        check(current() == null)
        session.forgetRemoved(id,item.messageId)
    }

    suspend fun checkMedia(digest: String) {
        val destination = File(session.directory,"check-${UUID.randomUUID()}")
        try { restoreMedia(digest, destination, independent = true) } finally { destination.delete() }
    }

    suspend fun restoreMedia(digest: String, target: File, independent: Boolean = false) {
        val label = mediaId(digest)
        val index = snapshot()
        require(digest !in index.invalid)
        val raw = index.records("raw")[label]
        val entry = raw ?: index.records("media").getValue(label)
        require(entry.first.sha256 == digest)
        get(if (raw == null) "media" else "raw", label, target, entry, independent) { _, _ -> }
    }

    suspend fun uploadFile(name: String, source: File, progress: (Long,Long) -> Unit = { _,_ -> }): CloudFile {
        require(name.isNotBlank() && name.toByteArray().size <= 255 && '/' !in name && '\\' !in name)
        val digest = fullHash(source)
        val item = CloudFile(mac(key, "file/$digest/$name").hex(), name, source.length(), digest)
        put("file", item, source, progress)
        return item
    }

    suspend fun downloadFile(label: String, target: File, progress: (Long,Long) -> Unit = { _,_ -> }) =
        get("file", label, target, progress = progress)

    private suspend fun put(ns: String, item: CloudFile, source: File, progress: (Long,Long) -> Unit) {
        val id = mac(key, "$ns/${item.label}/${item.sha256}").hex()
        val media = ns == "media" || ns == "raw"
        suspend fun lookup(refresh: Boolean = false): Long? {
            val inventory = snapshot(full = refresh && !media, delta = refresh && media)
            check(item.sha256 !in inventory.invalid)
            if (media) check(item.label !in inventory.records(if (ns == "media") "raw" else "media"))
            return inventory.records(ns)[item.label]?.let {
                require(it.first == item || (ns == "chat" && it.first.copy(name = item.name) == item))
                it.second.messageId
            }
        }
        // An accepted send whose callback was lost can still occupy the sole writer
        // while a cached file prevents proof. Reconcile before a different write,
        // including text-only publication. Never send on behalf of the earlier job.
        if (unresolved) reconcileSubmitted(snapshot(full = true))
        val present = lookup()
        if (present != null && !session.needsReconciliation(id)) return
        val sent = session.submitPrepared(id, { lookup(refresh = true) }) { submitting ->
            val staged = if (ns == "raw") source else File.createTempFile("object-", ".bin", session.directory)
            try {
                if (ns != "raw") source.inputStream().use { input -> staged.outputStream().use { out ->
                    crypto.encryptStream(contentKey(ns,id), input, out)
                } }
                check(fullHash(source) == item.sha256)
                check(lookup(refresh = true) == null)
                verify()
                val tag = caption(ns, item)
                require(tag.length <= 1024)
                val pending: suspend (Long) -> Unit = { session.accepted(id, it) }
                submitting()
                try {
                    val message = if (ns == "raw") wire.sendPhotoDocument(drive, staged, tag, pending, progress)
                        else wire.send(drive, staged, tag, pending, progress)
                    check(message.chatId == drive.chatId && message.caption == tag && message.messageId > 0)
                    message.messageId
                } catch (failure: Throwable) {
                    interruptedUpload = id
                    unresolved = true
                    cached = null
                    throw failure
                }
            } finally { if (ns != "raw") staged.delete() }
        }
        check(lookup(refresh = true) == sent)
        if (interruptedUpload == id) interruptedUpload = null
    }

    private suspend fun get(ns: String, label: String, target: File,
                            entry: Pair<CloudFile,RemoteDocument>? = null,
                            independent: Boolean = false,
                            progress: (Long,Long) -> Unit): CloudFile {
        val (item, remote) = entry ?: records(ns).getValue(label)
        val id = mac(key, "$ns/$label/${item.sha256}").hex()
        require(!target.exists())
        val interrupted = independent && interruptedUpload == id
        suspend fun exactMessage(): Long {
            val (meta, row) = records(ns, fresh = true).getValue(label)
            check(meta == item && row.messageId == remote.messageId &&
                row.uniqueFileId == remote.uniqueFileId && row.sizeBytes == remote.sizeBytes)
            return row.messageId
        }
        if (interrupted && session.needsReconciliation(id)) {
            // The journal can still be rate-gated after acceptance. Resolve the exact
            // submission before spending the only cold read on an uncommittable attempt.
            val accepted = session.submit(id, ::exactMessage) { throw UncertainWrite() }
            check(accepted == remote.messageId)
            unresolved = false
        }
        val scratch = Files.createTempDirectory(session.directory.toPath(),"download-").toFile()
        val temp = File.createTempFile("verified-", ".part", target.absoluteFile.parentFile)
        try {
            val cipher = File(scratch, "payload")
            verify()
            if (independent) wire.independentDownload(drive, remote, cipher, progress)
            else wire.download(drive, remote, cipher, progress)
            requireOpen()
            check(cipher.length() == remote.sizeBytes)
            cipher.inputStream().use { input -> temp.outputStream().use { output ->
                if (ns == "raw") input.copyTo(output)
                else crypto.decryptStream(contentKey(ns,id), input, output)
            } }
            check(temp.length() == item.bytes && fullHash(temp) == item.sha256)
            verify()
            if (interrupted) {
                exactMessage()
                if (interruptedUpload == id) interruptedUpload = null
                requireOpen()
            }
            check(!target.exists())
            Files.move(temp.toPath(),target.toPath(),ATOMIC_MOVE)
            return item
        } catch (failure: Throwable) {
            cached = null
            throw failure
        } finally {
            temp.delete()
            scratch.deleteRecursively()
        }
    }

    val chats: CloudDocuments = object : CloudDocuments {
        override suspend fun labels() = records("chat", fresh = true).keys.toList()
        override suspend fun snapshot() = records("chat", fresh = true).values.map { entry ->
            val (item, _) = entry
            CloudDocument(item.label, item.bytes, item.name) { destination ->
                get("chat", item.label, destination, entry) { _, _ -> }
            }
        }
        override suspend fun uploadTranscript(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}")))
            put("chat", CloudFile(label, "transcript-v1", file.length(), fullHash(file)), file) { _, _ -> }
        }
        override suspend fun uploadStreamedTranscript(label: String, file: File) {
            require(label.matches(HEX))
            put("chat", CloudFile(label, "transcript-v2", file.length(), fullHash(file)), file) { _, _ -> }
        }
        override suspend fun readBack(label: String, destination: File) {
            get("chat", label, destination, independent = true) { _, _ -> }
        }
        override suspend fun uploadIndex(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}")))
            put("chat", CloudFile(label, "index-v1", file.length(), fullHash(file)), file) { _, _ -> }
        }
        override suspend fun upload(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}")))
            put("chat", CloudFile(label,"",file.length(),fullHash(file)), file) { _,_ -> }
        }
        override suspend fun download(label: String, destination: File) {
            get("chat",label,destination) { _,_ -> }
        }
    }
}
