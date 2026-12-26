package w2t.cloud

import com.drdisagree.teledrive.core.crypto.StreamCrypto
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest

internal fun verifyDigest(part: ProtectedPart, size: Long, digest: MessageDigest) {
    require(size == part.size && digest.digest().joinToString("") { "%02x".format(it) } == part.digest)
}

/** Fail the slot transaction on mutation, truncation or account change. */
internal class VerifiedSource(
    input: InputStream, private val part: ProtectedPart, private val checkpoint: () -> Unit
) : FilterInputStream(input) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0L
    override fun read(): Int = error("Block input required")
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        checkpoint()
        val n = super.read(bytes, offset, length)
        if (n > 0) {
            count += n
            require(count <= part.size)
            digest.update(bytes, offset, n)
        }
        return n
    }

    fun finish() = verifyDigest(part, count, digest)
}

/**
 * Same authenticated frame API as BoundDrive.stream. Rotate every content key during a
 * change or disable, never spool a decrypted document or expose an unverified frame.
 */
internal class ProtectedInputStream(
    raw: InputStream, private val key: ByteArray, private val size: Long, private val crypto: StreamCrypto
) : InputStream() {
    private val input = DataInputStream(raw)
    private var frame = 0
    private var remaining = size
    private var buffer = ByteArray(0)
    private var cursor = 0
    private var salt: ByteArray? = null

    override fun read(): Int = error("Block input required")
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (cursor == buffer.size) {
            buffer.fill(0)
            if (frame > 0 && remaining == 0L) return -1
            val header = salt ?: crypto.saltOf(ByteArray(crypto.headerSize()).also(input::readFully)).also { salt = it }
            val plainSize = minOf(remaining, StreamCrypto.CHUNK_SIZE.toLong()).toInt()
            val sealed = ByteArray(crypto.frameStoredSize(plainSize)).also(input::readFully)
            remaining -= plainSize
            require((sealed.first().toInt() < 0) == (remaining == 0L))
            buffer = crypto.decryptFrame(key, header, frame++, sealed)
            require(buffer.size == plainSize)
            if (remaining == 0L) require(input.read() == -1)
            cursor = 0
            if (buffer.isEmpty()) return -1
        }
        val n = minOf(buffer.size - cursor, length)
        buffer.copyInto(bytes, offset, cursor, cursor + n)
        cursor += n
        return n
    }

    override fun close() {
        buffer.fill(0)
        input.close()
    }
}
