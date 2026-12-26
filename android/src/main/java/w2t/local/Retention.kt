package w2t.local

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import w2t.cloud.fullHash

internal const val TRASH_WINDOW = 30L * 24 * 60 * 60 * 1000
internal fun trashDeadline(at: Long) = at.coerceIn(0, Long.MAX_VALUE - TRASH_WINDOW) + TRASH_WINDOW

/** No expiry action ever destroys bytes. A trash operation targets one verified archive revision. */
internal data class TrashChange(val label: String, val at: Long, val deleted: Boolean, val retain: Boolean) {
    fun encode() = "$label/$at/$deleted/$retain"

    companion object {
        fun decode(value: String): TrashChange {
            val parts = value.split('/')
            require(parts.size == 4)
            return TrashChange(parts[0], parts[1].toLong(), parts[2].toBooleanStrict(), parts[3].toBooleanStrict())
        }
    }
}

/** Multiple Library instances can read the same file. Each reader owns an independent lease. */
internal object ReadLeases {
    private val counts = mutableMapOf<String, Int>()
    @Synchronized fun held(id: String) = id in counts
    @Synchronized fun deleteIfIdle(id: String, file: File) = !held(id) && file.delete()
    @Synchronized fun moveIfIdle(id: String, source: File, target: File) = !held(id) && source.renameTo(target)
    @Synchronized fun acquire(id: String): Closeable {
        counts[id] = counts.getOrDefault(id, 0) + 1
        val closed = AtomicBoolean()
        return Closeable {
            if (closed.compareAndSet(false, true)) synchronized(this) {
                val left = counts.getValue(id) - 1
                if (left == 0) counts.remove(id) else counts[id] = left
            }
        }
    }
}

internal fun canStore(available: Long, bytes: Long) = bytes >= 0 && available - 16L * 1024 * 1024 >= bytes

/** Stage, fsync and verify the full copy before publishing it. Never replace a good original. */
internal fun copyDurably(source: File, target: File, accepted: Collection<String>): Boolean {
    if (target.exists()) return target.isFile && fullHash(target) in accepted
    if (!source.isFile || accepted.isEmpty()) return false
    val parent = target.parentFile ?: return false
    if ((!parent.isDirectory && !parent.mkdirs()) || !canStore(parent.usableSpace, source.length())) return false
    val temp = File.createTempFile(".offline-", ".tmp", parent)
    try {
        source.inputStream().use { input ->
            temp.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
        }
        if (fullHash(temp) !in accepted) return false
        Files.move(temp.toPath(), target.toPath())
        return true
    } finally {
        temp.delete()
    }
}

/** A reference includes derived previews. A local keep, an active lease, or a retained
 * conversation keeps the object reachable, even after the original Trash deadline. */
internal data class RetentionReference(
    val conversationId: String, val messageCount: Int, val objects: Set<String>,
    val trashAt: Long?, val keep: Boolean, val active: Boolean, val localCopies: Set<String>
)

internal data class CollectionInventory(
    val scope: String, val generation: String, val complete: Boolean,
    val references: List<RetentionReference>
) {
    fun inspect(digest: String, now: Long): RemovalImpact {
        val affected = references.filter { digest in it.objects }
        return RemovalImpact(
            chats = affected.map { it.conversationId }.distinct().size,
            messages = affected.sumOf { it.messageCount },
            copies = affected.flatMap { it.localCopies }.distinct().size,
            eligible = complete && affected.isNotEmpty() && affected.all {
                it.trashAt != null && it.trashAt > 0 && now >= trashDeadline(it.trashAt) &&
                    !it.keep && !it.active
            }
        )
    }

    fun dryRun(now: Long) = references.flatMap { it.objects }.toSet().filterTo(mutableSetOf()) {
        inspect(it, now).eligible
    }
}

internal data class RemovalImpact(val chats: Int, val messages: Int, val copies: Int, val eligible: Boolean)

/** Synthetic transports only. The owner must persist intent before execution. After
 * interruption, absence in a complete listing reconciles the operation without a resend.
 * The storage boundary must make revision validation and removal one atomic operation. */
internal interface CollectionStore {
    fun inventory(): CollectionInventory
    fun removeIfUnchanged(scope: String, generation: String, digest: String): Boolean
}

internal data class CollectionIntent(val scope: String, val digest: String) {
    fun resume(store: CollectionStore, now: Long): Boolean {
        val inventory = store.inventory()
        if (!inventory.complete || scope != inventory.scope) return false
        val impact = inventory.inspect(digest, now)
        if (impact.chats == 0) return true
        if (!impact.eligible || !store.removeIfUnchanged(scope, inventory.generation, digest)) return false
        val after = store.inventory()
        return after.complete && after.scope == scope && after.inspect(digest, now).chats == 0
    }
}
