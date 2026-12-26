package w2t.cloud

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.util.UUID

/**
 * For an app-private recovery parent. Force an ownership journal to disk before writing
 * clear bytes. The OS releases its exclusive lease after death. Only the exact journaled
 * staging directory is eligible for cleanup, never a destination or an unmarked sibling.
 */
internal object ProtectionRecovery {
    private val idPattern = "[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"
    private val journalName = Regex("\\.w2t-restore-($idPattern)\\.lease")
    private val partName = Regex(idPattern)
    private val scratchName = Regex("restore-$idPattern")
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun signature(id: String) = "W2T-private-recovery/4/$id".encodeToByteArray()

    /** Call on startup as well as before a subsequent restore. Requires no account key or PIN. */
    fun cleanInterrupted(parent: File) {
        require(parent.isDirectory)
        val journals = checkNotNull(parent.listFiles())
        for (journal in journals) {
            val id = journalName.matchEntire(journal.name)?.groupValues?.get(1) ?: continue
            if (id in active) continue
            if (!Files.isRegularFile(journal.toPath(), NOFOLLOW_LINKS)) continue
            val channel = try {
                FileChannel.open(journal.toPath(), READ, WRITE, NOFOLLOW_LINKS)
            } catch (_: java.nio.file.NoSuchFileException) { continue }
            channel.use {
                val lease = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                lease?.use guard@{
                    val expected = signature(id)
                    if (channel.size() != expected.size.toLong()) return@guard
                    val bytes = ByteBuffer.allocate(expected.size)
                    while (bytes.hasRemaining()) check(channel.read(bytes) > 0)
                    if (bytes.array().contentEquals(expected)) discard(journal, id)
                }
            }
        }
    }

    private fun discard(journal: File, id: String) {
        val directory = File(journal.parentFile, "restore-$id")
        val path = directory.toPath()
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            check(Files.isDirectory(path, NOFOLLOW_LINKS))
            val files = checkNotNull(directory.listFiles())
            check(files.all { it.name.matches(partName) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) })
            files.forEach { Files.delete(it.toPath()) }
            Files.delete(path)
        }
        Files.deleteIfExists(journal.toPath())
    }

    fun stage(destination: File, write: (File) -> Unit) {
        val parent = checkNotNull(destination.absoluteFile.parentFile)
        require(!destination.name.matches(scratchName) && !destination.name.matches(journalName))
        cleanInterrupted(parent)
        check(!Files.exists(destination.toPath(), NOFOLLOW_LINKS))
        val id = UUID.randomUUID().toString()
        val journal = File(parent, ".w2t-restore-$id.lease")
        val directory = File(parent, "restore-$id")
        check(active.add(id))
        try {
            FileChannel.open(journal.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                channel.lock().use {
                    val buffer = ByteBuffer.wrap(signature(id))
                    while (buffer.hasRemaining()) check(channel.write(buffer) > 0)
                    channel.force(true)
                    Files.createDirectory(directory.toPath())
                    try {
                        write(directory)
                        check(!Files.exists(destination.toPath(), NOFOLLOW_LINKS))
                        Files.move(directory.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    } finally { discard(journal, id) }
                }
            }
        } finally { active.remove(id) }
    }
}
