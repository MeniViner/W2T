package w2t.drive

import com.drdisagree.teledrive.domain.repository.OfflineStorage
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** Only staging directories already present before the first import are eligible.
 * Live copies, clipboard data, chat media, provider URIs and remote downloads are outside this root.
 */
internal class StageCache(private val root: File) {
    private val previous by lazy {
        if (Files.isSymbolicLink(root.toPath())) emptySet()
        else root.list().orEmpty().filterTo(hashSetOf()) {
            runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
        }
    }

    fun beforeImport() { previous }

    internal class Plan(
        val node: Node,
        override val isProtected: Boolean,
        val originalDigest: ByteArray? = null,
        val copies: List<File> = emptyList()
    ) : OfflineStorage.Review {
        override val id = node.id
        override val name = node.name
        override val bytes = Math.multiplyExact(node.bytes, copies.size.toLong())
    }

    private fun candidate(file: File, size: Long): Boolean {
        val folder = file.parentFile ?: return false
        return folder.name in previous && folder.parentFile == root &&
            !Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(folder.toPath()) &&
            !Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() == size &&
            folder.list()?.size == 1
    }

    private fun digest(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer)
                if (count == -1) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest()
    }

    fun review(node: Node, payload: File): Plan {
        if (node.bytes <= 0) return Plan(node, false)
        val candidates = previous.map { File(File(root, it), payload.name) }
            .filter { candidate(it, node.bytes) && !Files.isSameFile(it.toPath(), payload.toPath()) }
        if (candidates.isEmpty()) return Plan(node, false)
        val expected = digest(payload)
        return Plan(node, false, expected, candidates.filter { expected.contentEquals(digest(it)) })
    }

    /** Under the store lock, check the original, the frozen list and every digest again. */
    fun clear(plan: Plan, payload: File): Long {
        require(!plan.isProtected && plan.copies.isNotEmpty())
        val expected = requireNotNull(plan.originalDigest)
        check(expected.contentEquals(digest(payload)))
        var removed = 0L
        for (copy in plan.copies) {
            if (candidate(copy, plan.node.bytes) && !Files.isSameFile(copy.toPath(), payload.toPath()) &&
                expected.contentEquals(digest(copy)) && copy.delete()) {
                removed += plan.node.bytes
                copy.parentFile?.delete()
            }
        }
        return removed
    }
}
