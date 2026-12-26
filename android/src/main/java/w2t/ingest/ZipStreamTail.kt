package w2t.ingest
import java.io.FilterInputStream
import java.io.InputStream

// Adapted from ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff, StreamingZipImporter.kt.
/** Retains only the bounded end record while raw bytes pass through the single digest stream. */
internal class ZipStreamTail(input: InputStream) : FilterInputStream(input) {
  private val tail = ByteArray(65_557)
  private var position = 0
  private var size = 0
  var consumed = 0L
    private set

  override fun read(): Int {
    val value = `in`.read()
    if (value >= 0) append(byteArrayOf(value.toByte()), 0, 1)
    return value
  }

  override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
    val read = `in`.read(bytes, offset, length)
    if (read > 0) append(bytes, offset, read)
    return read
  }

  private fun append(bytes: ByteArray, offset: Int, length: Int) {
    consumed += length
    // Include the central directory and unsupported payloads in the input bound.
    if (consumed > 9L * 1024 * 1024 * 1024) throw OperationFailure("ARCHIVE_LIMIT", "ZIP too large")
    if (length >= tail.size) {
      System.arraycopy(bytes, offset + length - tail.size, tail, 0, tail.size)
      position = 0
      size = tail.size
      return
    }
    val first = minOf(length, tail.size - position)
    System.arraycopy(bytes, offset, tail, position, first)
    if (first < length) System.arraycopy(bytes, offset + first, tail, 0, length - first)
    position = (position + length) % tail.size
    size = minOf(tail.size, size + length)
  }

  fun verifyEnd(entryCount: Int) {
    val bytes = ByteArray(size)
    val start = if (size == tail.size) position else 0
    val first = minOf(size, tail.size - start)
    System.arraycopy(tail, start, bytes, 0, first)
    if (first < size) System.arraycopy(tail, 0, bytes, first, size - first)
    for (index in bytes.size - 22 downTo 0) {
      if (bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() &&
        bytes[index + 2] == 0x05.toByte() && bytes[index + 3] == 0x06.toByte()) {
        fun word(offset: Int): Int = (bytes[index + offset].toInt() and 255) or
          ((bytes[index + offset + 1].toInt() and 255) shl 8)
        if (index + 22 + word(20) != bytes.size) continue
        if (word(4) != 0 || word(6) != 0 || word(8) != word(10) || (word(10) != entryCount && word(10) != 0xffff)) {
          throw OperationFailure("ZIP_INVALID", "The ZIP end record does not match its entries.")
        }
        return
      }
    }
    throw OperationFailure("ZIP_INVALID", "The ZIP archive has no complete end record.")
  }
}
