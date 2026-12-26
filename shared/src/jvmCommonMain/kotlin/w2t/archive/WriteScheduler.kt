package w2t.archive

import com.drdisagree.teledrive.core.crypto.StreamCrypto
import java.io.*
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class WriteKind { UPLOAD, EDIT, DELETE, BACKGROUND }

/** Stable command ID and SHA-256 over the complete encrypted command, including its destination. */
data class WriteOperation(val id: UUID, val kind: WriteKind, val digest: String) {
    init { require(digest.matches(Regex("[0-9a-f]{64}"))) }
}

sealed interface WriteReceipt {
    data class Final(val messageId: Long) : WriteReceipt { init { require(messageId > 0) } }
    data class Pending(val temporaryId: Long) : WriteReceipt { init { require(temporaryId != 0L) } }
    data class RateLimit(val waitMillis: Long?, val rejectedBeforeAcceptance: Boolean = false) : WriteReceipt
    /** Authoritative confirmation that no pending or final operation exists. */
    data object Absent : WriteReceipt
    data object Unknown : WriteReceipt
}

/** A transport must validate account, private ownership, membership and archive binding before
 * every operation. Reconciliation must be read-only and resolve the stable operation ID.
 * No production transport is installed by this module. */
interface GuardedWrites {
    fun authorized(account: String, op: WriteOperation): Boolean
    fun send(op: WriteOperation): WriteReceipt
    fun reconcile(op: WriteOperation, pendingId: Long?): WriteReceipt
}

sealed interface WriteResult {
    data class Done(val messageId: Long) : WriteResult
    data class Wait(val untilMillis: Long) : WriteResult
    data object Pending : WriteResult
    data object Busy : WriteResult
    data object Review : WriteResult
    data object Denied : WriteResult
}

/** One private directory and stable device-protected journal key per installation. All drives and
 * workers for the same account must share this scheduler scope. The six second default is an
 * experimental local policy. The caller schedules another attempt only after Wait expires.
 * Review requires explicit owner intervention; a restart never resets the pause. */
class WriteScheduler(
    directory: File,
    private val account: String,
    journalKey: ByteArray,
    private val gapMillis: Long = 6000,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Entry(val op: WriteOperation, var pending: Long? = null, var final: Long? = null)
    private class Journal {
        var next = 0L
        var observed = 0L
        var strikes = 0
        var review = false
        val entries = linkedMapOf<UUID, Entry>()

        fun pause(now: Long, delay: Long?) {
            strikes = (strikes + 1).coerceAtMost(2)
            if (delay == null || delay <= 0 || delay > Long.MAX_VALUE - now || strikes >= 2) review = true
            else next = maxOf(next,now + delay)
        }

        fun gate(now: Long): WriteResult? = when {
            review -> WriteResult.Review
            now < next -> WriteResult.Wait(next)
            else -> null
        }
    }

    private val crypto = StreamCrypto()
    private val key: ByteArray
    private val state: File
    private val writer: File
    private val mutex: File

    init {
        require(account.isNotBlank() && journalKey.size == 32 && gapMillis > 0)
        require(!Files.isSymbolicLink(directory.toPath()))
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val scope = "w2t/writes/v1/$account".toByteArray()
        val id = MessageDigest.getInstance("SHA-256").digest(scope).joinToString("") { "%02x".format(it) }
        key = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(journalKey,"HmacSHA256"))
            doFinal(scope)
        }
        state = File(directory,"$id.journal")
        writer = File(directory,"$id.writer")
        mutex = File(directory,"$id.lock")
    }

    /** Also called from asynchronous server update callbacks during send or reconciliation. */
    fun reportLimit(waitMillis: Long?) = transaction { journal, now ->
        journal.pause(now, waitMillis)
    }

    /** Record TDLib's temporary id immediately, before the asynchronous receipt. */
    fun accepted(op: WriteOperation, id: Long) = transaction { journal, _ ->
        val entry = journal.entries.getValue(op.id)
        check(entry.op == op && entry.final == null && id != 0L)
        entry.pending = id
    }

    /** Recover the operation identity even when the caller died before seeing a receipt. */
    internal fun recorded(op: WriteOperation): Boolean = transaction { j, _ ->
        j.entries[op.id]?.op == op
    }

    /** Allow a new upload only after the corresponding server message was explicitly removed. */
    internal fun forgetRemoved(op: WriteOperation, messageId: Long) = transaction { j, _ ->
        if (j.entries[op.id]?.final == messageId) j.entries.remove(op.id)
    }

    /** Only from GuardedWrites.send while execute holds the writer lease, and only
     * when preparation failed before entering any transport mutation. Keep rate gates. */
    internal fun discardUnsubmitted(op: WriteOperation) = transaction { journal, _ ->
        val entry = journal.entries.getValue(op.id)
        check(entry.op == op && entry.pending == null && entry.final == null)
        journal.entries.remove(op.id)
        Unit
    }

    fun pendingOperation(): WriteOperation? = transaction { journal, _ ->
        journal.entries.values.singleOrNull { it.final == null }?.op
    }

    fun execute(op: WriteOperation, port: GuardedWrites): WriteResult {
        require(!Files.isSymbolicLink(writer.toPath()))
        RandomAccessFile(writer,"rw").use { file ->
            val lease = try { file.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lease == null) return WriteResult.Busy
            lease.use {
                if (!port.authorized(account,op)) return WriteResult.Denied
                var existing: Entry? = null
                val stop = transaction { j, now ->
                    existing = j.entries[op.id]
                    require(existing == null || existing?.op == op)
                    existing?.final?.let { return@transaction WriteResult.Done(it) }
                    j.gate(now) ?: if (j.entries.values.any { it.final == null && it.op != op })
                        WriteResult.Busy else null
                }
                if (stop != null) return stop
                existing?.let {
                    val outcome = port.reconcile(op,it.pending)
                    if (outcome != WriteReceipt.Absent) return finish(op,outcome,null)
                }
                if (!port.authorized(account,op)) return WriteResult.Denied
                // Commit the uncertain state before calling an external transport. A crash or
                // exception from this point on must go through reconciliation, never blind retry.
                var strikesAtStart = 0
                val paused = transaction { j, now ->
                    j.gate(now)?.let { return@transaction it }
                    require(j.entries.size < MAX_OPERATIONS || op.id in j.entries)
                    strikesAtStart = j.strikes
                    j.entries[op.id] = Entry(op)
                    j.next = Math.addExact(now,gapMillis)
                    null
                }
                if (paused != null) return paused
                return finish(op,port.send(op),strikesAtStart)
            }
        }
    }

    private fun finish(op: WriteOperation, result: WriteReceipt, strikesAtStart: Int?): WriteResult =
        transaction { j, now ->
            val entry = j.entries.getValue(op.id)
            if (strikesAtStart != null) j.next = maxOf(j.next, Math.addExact(now,gapMillis))
            when (result) {
                is WriteReceipt.Final -> {
                    entry.final = result.messageId
                    if (!j.review && j.strikes == strikesAtStart) j.strikes = 0
                    WriteResult.Done(result.messageId)
                }
                is WriteReceipt.Pending -> {
                    entry.pending = result.temporaryId
                    WriteResult.Pending
                }
                is WriteReceipt.RateLimit -> {
                    if (result.rejectedBeforeAcceptance && entry.pending == null && strikesAtStart != null) {
                        j.entries.remove(op.id)
                    }
                    j.pause(now,result.waitMillis)
                    j.gate(now) ?: WriteResult.Review
                }
                WriteReceipt.Absent, WriteReceipt.Unknown -> WriteResult.Pending
            }
        }

    private fun <T> transaction(block: (Journal,Long) -> T): T = synchronized(localLock) {
        require(!Files.isSymbolicLink(mutex.toPath()) && !Files.isSymbolicLink(state.toPath()))
        RandomAccessFile(mutex,"rw").use { file ->
            file.channel.lock().use {
                val journal = if (state.exists()) load() else {
                    check(file.length() == 0L) { "Missing write journal" }
                    Journal()
                }
                val now = clock()
                require(now >= 0)
                if (now < journal.observed) journal.review = true
                journal.observed = now
                val result = block(journal, now)
                save(journal)
                if (file.length() == 0L) { file.write(1); file.fd.sync() }
                result
            }
        }
    }

    private fun save(journal: Journal) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeLong(journal.next)
            out.writeLong(journal.observed)
            out.writeInt(journal.strikes)
            out.writeBoolean(journal.review)
            out.writeInt(journal.entries.size)
            for (e in journal.entries.values) {
                out.writeLong(e.op.id.mostSignificantBits)
                out.writeLong(e.op.id.leastSignificantBits)
                out.writeUTF(e.op.kind.name)
                out.writeUTF(e.op.digest)
                out.writeLong(e.pending ?: 0)
                out.writeLong(e.final ?: 0)
            }
        }
        val tmp = File.createTempFile(".write-", ".tmp",state.parentFile)
        try {
            FileOutputStream(tmp).use {
                it.write(crypto.encryptBytes(key,bytes.toByteArray()))
                it.fd.sync()
            }
            Files.move(tmp.toPath(),state.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun load(): Journal {
        require(state.length() in 1L..(MAX_OPERATIONS * 128L + 1024L))
        val bytes = crypto.decryptBytes(key,state.readBytes())
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val j = Journal()
            j.next = input.readLong()
            j.observed = input.readLong()
            j.strikes = input.readInt()
            j.review = input.readBoolean()
            val count = input.readInt()
            require(count in 0..MAX_OPERATIONS)
            repeat(count) {
                val id = UUID(input.readLong(),input.readLong())
                val op = WriteOperation(id,WriteKind.valueOf(input.readUTF()),input.readUTF())
                j.entries[id] = Entry(op,input.readLong().takeIf { it != 0L },input.readLong().takeIf { it != 0L })
            }
            require(input.read() == -1 && j.entries.size == count)
            j
        }
    }

    private companion object {
        const val MAX_OPERATIONS = 50_000
        val localLock = Any()
    }
}
