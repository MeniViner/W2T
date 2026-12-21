package w2t.archive

import java.io.*
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * Streaming transport for encrypted Vault files. SHA-256 detects transfer damage only.
 * Vault.restore must authenticate all contents before any imported data is used.
 * Callers own the streams. The destination is always a new private directory.
 */
object Portable {
    private const val MAGIC = 0x57325431 // W2T1
    private const val MAX_FILES = 100_000
    private const val MAX_BYTES = 64L * 1024 * 1024 * 1024
    private const val RESERVE = 64L * 1024 * 1024

    private val objectPath = Regex("w2t-v1[.]key|b-[a-f0-9]{64}|v-[0-9]{8}-[a-f0-9]{64}")

    private fun validate(path: String) {
        require(objectPath.matches(path))
    }

    private fun copy(input: InputStream, output: OutputStream, length: Long, buf: ByteArray, done: (Int) -> Unit) {
        var left = length
        while (left > 0) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val read = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (read <= 0) throw EOFException()
            output.write(buf, 0, read)
            left -= read
            done(read)
        }
    }

    fun pack(root: File, output: OutputStream, progress: (Long) -> Unit = {}) {
        require(root.isDirectory && !Files.isSymbolicLink(root.toPath()))
        val entries = requireNotNull(root.listFiles()).filterNot {
            it.name.startsWith(".pending-") && it.name.endsWith(".part")
        }.sortedBy { it.name }
        require(entries.size in 1..MAX_FILES)
        require(entries.all { !Files.isSymbolicLink(it.toPath()) && it.isFile && objectPath.matches(it.name) })
        val sha = MessageDigest.getInstance("SHA-256")
        val stream = DataOutputStream(DigestOutputStream(output, sha))
        stream.writeInt(MAGIC)
        stream.writeInt(entries.size)
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        for (file in entries) {
            val name = file.relativeTo(root).invariantSeparatorsPath
            validate(name)
            val size = file.length()
            require(size in 0..(MAX_BYTES - total))
            stream.writeUTF(name)
            stream.writeLong(size)
            file.inputStream().use { input ->
                copy(input, stream, size, buffer) { total += it; progress(total) }
                require(input.read() == -1)
            }
        }
        stream.flush()
        output.write(sha.digest())
        output.flush()
    }

    fun unpack(input: InputStream, root: File, progress: (Long) -> Unit = {}) {
        require(root.mkdir())
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val stream = DataInputStream(DigestInputStream(input, sha))
            require(stream.readInt() == MAGIC)
            val count = stream.readInt()
            require(count in 1..MAX_FILES)
            val buffer = ByteArray(128 * 1024)
            var total = 0L
            val parent = root.canonicalFile
            repeat(count) {
                val path = stream.readUTF()
                validate(path)
                val file = File(parent, path)
                require(file.canonicalFile == file && file.toPath().startsWith(parent.toPath()))
                val size = stream.readLong()
                require(size in 0..(MAX_BYTES - total) && size <= root.usableSpace - RESERVE)
                val directory = requireNotNull(file.parentFile)
                check(directory.isDirectory || directory.mkdirs())
                check(file.createNewFile())
                file.outputStream().use { output ->
                    copy(stream, output, size, buffer) { total += it; progress(total) }
                }
            }
            val expected = ByteArray(32)
            DataInputStream(input).readFully(expected)
            require(MessageDigest.isEqual(expected, sha.digest()) && input.read() == -1)
        } catch (e: Throwable) {
            root.deleteRecursively()
            throw e
        }
    }
}
