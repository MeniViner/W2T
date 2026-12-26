package w2t.local

import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class PinStatus(
    val done: Int = 0, val total: Int = 0, val neededBytes: Long = 0,
    val active: Boolean = false, val incomplete: Boolean = false
) {
    fun encode() = "$done/$total/$neededBytes"
    companion object {
        fun read(value: String?, token: String?): PinStatus {
            val parsed = value?.split('/')
            val live = token != null && token in activePins
            return PinStatus(
                parsed?.getOrNull(0)?.toIntOrNull() ?: 0,
                parsed?.getOrNull(1)?.toIntOrNull() ?: 0,
                parsed?.getOrNull(2)?.toLongOrNull() ?: 0,
                live, token != null && !live
            )
        }
    }
}

// A persisted UUID with no process-local worker represents resumable work, never a live lease.
internal val activePins: MutableSet<String> = ConcurrentHashMap.newKeySet()

internal data class PinFile(
    val attachment: Int, val message: Int?, val target: File, val existing: File?,
    val accepted: List<String>, val bytes: Long
)

/**
 * Durable copies plus the transport's cache and one staged plaintext/ciphertext pair.
 * A missing size is an unavailable estimate, never a zero-cost remote attachment.
 */
internal fun pinSpace(files: List<PinFile>): Long {
    var total = 0L
    var largest = 0L
    for (file in files.distinctBy { it.target }) {
        if (file.target.isFile) continue
        val size = file.existing?.length() ?: file.bytes
        if (size < 0) return -1L
        if (size > Long.MAX_VALUE - total) return Long.MAX_VALUE
        total += size
        if (file.existing == null) {
            if (size > Long.MAX_VALUE - total) return Long.MAX_VALUE
            total += size
            largest = maxOf(size, largest)
        }
    }
    return if (largest > (Long.MAX_VALUE - total) / 2) Long.MAX_VALUE else total + 2 * largest
}

internal fun Snapshot.pinnedOccurrence(digest: String): File = offlineOccurrence(dir, digest)

internal fun offlineOccurrence(dir: File, digest: String): File {
    require(w2t.archive.archiveDigest.matches(digest))
    val keep = File(dir, ".offline").canonicalFile
    require(keep.parentFile == dir.canonicalFile)
    return File(keep, digest).canonicalFile.also { require(it.parentFile == keep) }
}
