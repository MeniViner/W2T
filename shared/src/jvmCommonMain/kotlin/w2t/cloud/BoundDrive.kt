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
    gapMillis: Long = 6000, scope: String = ""
) {
    private val scheduler = WriteScheduler(directory, account.toString(), journalKey, gapMillis, clock)
    private val suffix = if (scope.isEmpty()) "" else {
        require(scope.matches(Regex("[a-z0-9][a-z0-9_-]{0,31}")))
        "-$scope"
    }
    private val creation = File(directory, "creation-$account$suffix")
    private val bindLock = Mutex()

    suspend fun validate() {
        check(alive() && wire.account() == account && alive())
    }

    suspend fun discover(): Discovery {
        validate()
        return wire.discover(account).also { validate() }
    }

    private fun operation(identity: String) = WriteOperation(
        UUID.nameUUIDFromBytes(identity.toByteArray()), if (identity.startsWith("remove/")) WriteKind.DELETE else WriteKind.UPLOAD, hash(identity)
    )

    internal fun pendingMatch(): (String) -> Boolean {
        val pending = scheduler.pendingOperation()
        return { identity -> pending != null && operation(identity) == pending }
    }

    internal fun forgetRemoved(id: String, messageId: Long) = scheduler.forgetRemoved(operation(id),messageId)

    internal fun accepted(id: String, temporaryId: Long) = scheduler.accepted(operation(id), temporaryId)

    internal fun needsReconciliation(id: String) = scheduler.pendingOperation() == operation(id)

    internal suspend fun submit(identity: String, lookup: suspend () -> Long?, send: suspend () -> Long): Long {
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
            override fun send(op: WriteOperation) = invoke(send)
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

    /** Recheck channel ownership and its authenticated seal before accepting a device key. */
    suspend fun resume(drive: CloudDrive, key: ByteArray): BoundDrive = bindLock.withLock {
        require(drive.account == account && key.size in listOf(32,64) && !creation.exists())
        val bound = BoundDrive(this, drive, key.copyOfRange(0,32))
        if (key.size == 64) bound.restoreProtection(key.copyOfRange(32,64))
        try {
            bound.authenticate(false)
            if (bound.needsPassword) throw MediaPasswordRequired()
            bound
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
                submit("create/$account/$marker", {
                    val drive = (discover() as? Discovery.Found)?.drive
                    if (drive?.marker == marker && drive.account == account) {
                        wire.verify(drive)
                        1L
                    } else null
                }) {
                    check(create && discover() == Discovery.Missing)
                    val d = wire.create(account, marker)
                    check(d.account == account && d.marker == marker)
                    wire.verify(d)
                    created = d
                    1L
                }
            }
            val drive = created ?: (found as? Discovery.Found)?.drive ?: throw UncertainWrite()
            check(drive.account == account && drive.marker == marker)
            wire.verify(drive)
            val bound = BoundDrive(this, drive, mac(secret,"channel/$account/${drive.chatId}/$marker"))
            try {
                bound.authenticate(initializing)
                if (bound.standard && password.isNotEmpty()) bound.protect(password)
                if (bound.needsPassword) throw MediaPasswordRequired()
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
data class BackupObject(val file: CloudFile, val messageId: Long, val date: Long, val kind: String) {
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

    override fun close() { closed = true; key.fill(0); protection?.fill(0) }

    fun wrapKey(encrypt: (ByteArray) -> ByteArray): ByteArray {
        check(!closed)
        val copy = protection?.let { key + it } ?: key.copyOf()
        return try { encrypt(copy) } finally { copy.fill(0) }
    }

    private suspend fun verify() {
        check(!closed)
        session.validate()
        wire.verify(drive)
        check(!closed)
    }

    private val seal = "W2T2-" + mac(key,"anchor/$identity").hex()
    private suspend fun listing(): List<RemoteDocument> {
        verify()
        val rows = wire.documents(drive)
        require(rows.all { it.chatId == drive.chatId && it.messageId > 0 })
        return rows
    }

    internal suspend fun authenticate(initializing: Boolean) {
        val rows = listing()
        if (initializing && (rows.isEmpty() || rows.any { it.caption == seal })) {
            session.submit(seal, { listing().singleOrNull { it.caption == seal }?.messageId }) {
                check(listing().isEmpty())
                val stub = File.createTempFile("binding-", ".bin", session.directory)
                try {
                    stub.writeBytes(mac(key,"proof/$identity"))
                    verify()
                    wire.send(drive, stub, seal, { session.accepted(seal, it) }, { _, _ -> }).messageId
                } finally { stub.delete() }
            }
        }
        val current = listing()
        check(current.count { it.caption == seal } == 1)
        // An acknowledgement may have been lost even when a later snapshot already contains
        // the object. Resolve it from the authenticated index before it blocks another write.
        if (standard) {
            val tags = records("media",current).values.map { it.first.name }.distinct()
            check(tags.size <= 1)
            expectedTag = tags.singleOrNull()
            if (expectedTag != null && protection != null && expectedTag != mac(protection!!,"check").hex())
                throw MediaPasswordRequired()
        }
        val matches = session.pendingMatch()
        for (ns in listOf("file", "chat", "media","raw")) {
            for ((item, row) in records(ns, current).values) {
                val id = mac(key, "$ns/${item.label}/${item.sha256}").hex()
                if (matches(id)) {
                    session.submit(id, { verify(); row.messageId }) { throw UncertainWrite() }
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

    private suspend fun records(namespace: String) = records(namespace, listing())

    private fun records(namespace: String, rows: List<RemoteDocument>): Map<String, Pair<CloudFile, RemoteDocument>> {
        check(rows.count { it.caption == seal } == 1)
        val result = mutableMapOf<String, Pair<CloudFile,RemoteDocument>>()
        for (row in rows) {
            if (row.caption == seal) continue
            require(row.caption.startsWith("W2T2:") && row.caption.length <= 1024)
            val data = crypto.decryptBytes(mac(key,"index"), Base64.getUrlDecoder().decode(row.caption.drop(5)))
            DataInputStream(data.inputStream()).use {
                if (it.readUTF() == namespace) {
                    val item = CloudFile(it.readUTF(), it.readUTF(), it.readLong(), it.readUTF(),
                        if (it.available() == 8) it.readLong() else null)
                    check(it.read() == -1 && item.bytes >= 0 && result.put(item.label,item to row) == null)
                }
            }
        }
        return result
    }

    suspend fun files() = records("file").values.map { it.first }

    /** Playback authenticates each requested frame. This is never a restore receipt. */
    fun stream(item: CloudFile): com.drdisagree.teledrive.core.media.MediaByteSource {
        val id = mac(key, "file/${item.label}/${item.sha256}").hex()
        return object : com.drdisagree.teledrive.core.media.MediaByteSource {
            private var remote: RemoteDocument? = null
            private var salt: ByteArray? = null
            private var block = -1
            private var buffer = ByteArray(0)
            private var ended = false
            override suspend fun size() = item.bytes

            override suspend fun read(position: Long, count: Int): ByteArray {
                require(position >= 0 && count >= 0)
                check(!ended && !closed)
                if (position >= item.bytes || count == 0) return ByteArray(0)
                val frame = crypto.frameIndexOf(position)
                val start = frame.toLong() * StreamCrypto.CHUNK_SIZE
                if (block != frame) {
                    val doc = remote ?: records("file").getValue(item.label).let { (meta, row) ->
                        check(meta == item && row.sizeBytes == crypto.storedSize(item.bytes))
                        remote = row
                        row
                    }
                    val header = salt ?: crypto.saltOf(wire.range(drive, doc, 0, crypto.headerSize())).also { salt = it }
                    val length = minOf(item.bytes - start, StreamCrypto.CHUNK_SIZE.toLong()).toInt()
                    val data = wire.range(drive, doc, crypto.frameStart(frame), crypto.frameStoredSize(length))
                    check(!ended && !closed)
                    check((data.first().toInt() < 0) == (start + length == item.bytes))
                    val secret = mac(key, "content/$id")
                    buffer.fill(0)
                    block = -1
                    buffer = try { crypto.decryptFrame(secret, header, frame, data) } finally { secret.fill(0) }
                    check(buffer.size == length)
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

    suspend fun inventory(): List<BackupObject> {
        val rows = listing()
        return listOf("raw","media","file").flatMap { kind ->
            records(kind,rows).values.map { (item,row) ->
                BackupObject(item,row.messageId,item.originalMillis ?: row.dateSeconds * 1000L,kind)
            }
        }
    }

    private fun contentKey(ns: String, id: String): ByteArray {
        val base = if (standard && ns == "media") protection ?: throw MediaPasswordRequired() else key
        return mac(base,"content/$id")
    }

    suspend fun syncMedia(source: File, digest: String, encrypted: Boolean = !standard, originalMillis: Long? = null) {
        val label = mediaId(digest)
        require(source.isFile && fullHash(source) == digest)
        val rows = listing()
        // Never republish an older protected object as a readable file after changing defaults.
        if (records(if (encrypted) "raw" else "media",rows).containsKey(label)) return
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
        val item = records(kind,rows)[label]?.first ?: CloudFile(label,name,source.length(),digest,originalMillis)
        require(item.sha256 == digest && item.bytes == source.length())
        put(kind,item,source) { _, _ -> }
    }

    suspend fun remove(item: BackupObject) {
        require(item.kind in listOf("raw","media","file"))
        val file = item.file
        val id = mac(key,"${item.kind}/${file.label}/${file.sha256}").hex()
        val operation = "remove/$id/${item.messageId}"
        suspend fun current() = records(item.kind)[file.label]?.also {
            require(it.first == file && it.second.messageId == item.messageId)
        }?.second
        session.submit(operation, { if (current() == null) item.messageId else null }) {
            val message = checkNotNull(current())
            verify()
            wire.remove(drive,message)
            item.messageId
        }
        check(current() == null)
        session.forgetRemoved(id,item.messageId)
    }

    suspend fun checkMedia(digest: String) {
        val destination = File(session.directory,"check-${UUID.randomUUID()}")
        try { restoreMedia(digest,destination) } finally { destination.delete() }
    }

    suspend fun restoreMedia(digest: String, target: File) {
        val label = mediaId(digest)
        val rows = listing()
        val raw = records("raw",rows)[label]
        val entry = raw ?: records("media",rows).getValue(label)
        require(entry.first.sha256 == digest)
        get(if (raw == null) "media" else "raw",label,target,entry) { _, _ -> }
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
        suspend fun lookup(): Long? = records(ns)[item.label]?.let {
            require(it.first == item)
            it.second.messageId
        }
        val present = lookup()
        if (present != null && !session.needsReconciliation(id)) return
        session.submit(id, { lookup() }) {
            val staged = if (ns == "raw") source else File.createTempFile("object-", ".bin", session.directory)
            try {
                if (ns != "raw") source.inputStream().use { input -> staged.outputStream().use { out ->
                    crypto.encryptStream(contentKey(ns,id), input, out)
                } }
                check(fullHash(source) == item.sha256)
                check(lookup() == null)
                verify()
                val tag = caption(ns, item)
                require(tag.length <= 1024)
                val message = wire.send(drive, staged, tag, { session.accepted(id, it) }, progress)
                check(message.chatId == drive.chatId && message.caption == tag)
                message.messageId
            } finally { if (ns != "raw") staged.delete() }
        }
        check(lookup() != null)
    }

    private suspend fun get(ns: String, label: String, target: File,
                            entry: Pair<CloudFile,RemoteDocument>? = null,
                            progress: (Long,Long) -> Unit): CloudFile {
        val (item, remote) = entry ?: records(ns).getValue(label)
        val id = mac(key, "$ns/$label/${item.sha256}").hex()
        require(!target.exists())
        val scratch = Files.createTempDirectory(session.directory.toPath(),"download-").toFile()
        val temp = File.createTempFile("verified-", ".part", target.absoluteFile.parentFile)
        try {
            val cipher = File(scratch, "payload")
            verify()
            wire.download(drive, remote, cipher, progress)
            check(cipher.length() == remote.sizeBytes)
            cipher.inputStream().use { input -> temp.outputStream().use { output ->
                if (ns == "raw") input.copyTo(output)
                else crypto.decryptStream(contentKey(ns,id), input, output)
            } }
            check(temp.length() == item.bytes && fullHash(temp) == item.sha256)
            verify()
            check(!target.exists())
            Files.move(temp.toPath(),target.toPath(),ATOMIC_MOVE)
            return item
        } finally {
            temp.delete()
            scratch.deleteRecursively()
        }
    }

    val chats: CloudDocuments = object : CloudDocuments {
        override suspend fun labels() = records("chat").keys.toList()
        override suspend fun upload(label: String, file: File) {
            require(label.matches(Regex("[a-f0-9]{64}")))
            put("chat", CloudFile(label,"",file.length(),fullHash(file)), file) { _,_ -> }
        }
        override suspend fun download(label: String, destination: File) {
            get("chat",label,destination) { _,_ -> }
        }
    }
}
