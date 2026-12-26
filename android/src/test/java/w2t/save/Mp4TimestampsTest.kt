// Adapted from ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff for W2T.
package w2t.save

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import kotlinx.coroutines.runBlocking
import w2t.cloud.fullHash
import w2t.local.SHARE_RESERVE
import w2t.local.SharePlan
import w2t.local.ShareRef
import w2t.local.ShareSpaceException
import w2t.local.stageShareCopy

class Mp4TimestampsTest {
  @get:Rule val temporary = TemporaryFolder()

  @Test fun rewritesBothWidthsAcrossTracksWithAnExtendedMovieAfterMedia() {
    val file = temporary.newFile()
    val media = box("mdat", byteArrayOf(9, 3, 4, 7))
    file.writeBytes(media + movie(0))
    val target = Instant.parse("2020-03-17T10:00:00Z")
    Mp4Timestamps.rewrite(file, target)
    val quickTimeSeconds = 3_667_284_000L
    assertArrayEquals(media + movie(quickTimeSeconds), file.readBytes())
    assertEquals(target, Mp4Timestamps.readCreation(file))
  }

  @Test fun lateReaderCanReopenBothDatedBatchesAfterFailedStagingAndRetry() = runBlocking {
    val original = temporary.newFile("trip.mp4")
    val stream = box("mdat", ByteArray(300) { it.toByte() })
    val pristine = movie(0) + stream
    original.writeBytes(pristine)
    val dates = listOf(Instant.parse("2018-03-12T12:32:00Z"), Instant.parse("2018-08-18T14:12:00Z"))
    val prepared = dates.mapIndexed { index, date ->
      original.copyTo(File(temporary.root, "ready-$index.mp4")).apply { Mp4Timestamps.rewrite(this, date) }
    }
    val hashes = prepared.map(::fullHash)
    assertEquals(2, hashes.distinct().size)
    val outgoing = temporary.newFolder()
    fun lease(row: Int) = File(outgoing, "$row.mp4")
    val plan = SharePlan(List(101) { ShareRef("family", "rev", 0, it, original.length()) })
    suspend fun deliver(ref: ShareRef, room: Long = Long.MAX_VALUE) {
      val row = requireNotNull(ref.row)
      stageShareCopy(prepared[row % 2], lease(row), hashes[row % 2], room)
    }
    plan.prepare(Long.MAX_VALUE, {}) { deliver(it) }
    val offered = plan.copy(offered = true)
    val replay = runCatching { offered.prepare(Long.MAX_VALUE, {}) { fail("Unrequested replay") } }
    assertTrue(replay.exceptionOrNull() is IllegalStateException)
    val last = offered.next()
    val failure = runCatching { last.prepare(Long.MAX_VALUE, {}) { deliver(it, SHARE_RESERVE) } }
    assertTrue(failure.exceptionOrNull() is ShareSpaceException)
    assertFalse(lease(100).exists())
    val damaged = runCatching { stageShareCopy(prepared[1], lease(100), hashes[0], Long.MAX_VALUE) }
    assertTrue(damaged.isFailure)
    assertFalse(lease(100).exists())
    last.prepare(Long.MAX_VALUE, {}) { deliver(it) }
    prepared.forEach { check(it.delete()) }
    for (row in 0..100) {
      // Read the mvhd creation field independently, after the producers have gone away.
      val bytes = lease(row).readBytes()
      val seconds = ByteBuffer.wrap(bytes).getInt(16 + 8 + 4).toUInt().toLong() - 2_082_844_800L
      assertEquals(dates[row % 2], Instant.ofEpochSecond(seconds))
      assertEquals(hashes[row % 2], fullHash(lease(row)))
      assertArrayEquals(stream, bytes.copyOfRange(bytes.size - stream.size, bytes.size))
    }
    assertArrayEquals(pristine, original.readBytes())
  }

  @Test fun validatesEveryTrackBeforeWriting() {
    val file = temporary.newFile()
    val malformed = box("moov", dates("mvhd", 0, 0) + track(1, 0) +
      box("trak", dates("tkhd", 0, 0) + box("mdia", box("mdhd", byteArrayOf(0, 0)))))
    file.writeBytes(malformed)
    assertThrows(IllegalArgumentException::class.java) {
      Mp4Timestamps.rewrite(file, Instant.parse("2019-02-16T09:30:00Z"))
    }
    assertArrayEquals(malformed, file.readBytes())
  }

  @Test fun rejectsTruncatedBoxesAndVersionZeroOverflowWithoutMutation() {
    val file = temporary.newFile()
    for (source in listOf(movie(0), movie(0).dropLast(1).toByteArray())) {
      file.writeBytes(source)
      assertThrows(IllegalArgumentException::class.java) {
        Mp4Timestamps.rewrite(file, Instant.parse("2080-01-01T00:00:00Z"))
      }
      assertArrayEquals(source, file.readBytes())
    }
  }

  @Test fun usesTheFullVersionOneRange() {
    val file = temporary.newFile()
    val target = Instant.parse("2080-01-01T00:00:00Z")
    file.writeBytes(box("moov", dates("mvhd", 1, 0) + track(1, 0)))
    Mp4Timestamps.rewrite(file, target)
    assertEquals(target, Mp4Timestamps.readCreation(file))
  }

  @Test fun aFailedReplacementKeepsThePreviousFile() {
    assertFalse(mayRemoveReplacedFile(false, true, "verified", true))
    assertFalse(mayRemoveReplacedFile(true, true, "mtime-only", true))
    assertFalse(mayRemoveReplacedFile(true, true, "unverified", false))
    assertTrue(mayRemoveReplacedFile(true, true, "verified", true))
    assertTrue(mayRemoveReplacedFile(true, false, "unverified", false))
  }

  private fun movie(time: Long) = box("moov", dates("mvhd", 0, time) + track(0, time) + track(1, time), wide = true)
  private fun track(version: Int, time: Long) =
    box("trak", dates("tkhd", version, time) + box("mdia", dates("mdhd", version, time)))

  private fun dates(name: String, version: Int, time: Long) = box(name, bytes {
    writeInt(version shl 24)
    repeat(2) { if (version == 0) writeInt(time.toInt()) else writeLong(time) }
    writeInt(48000)
  })

  private fun box(name: String, payload: ByteArray, wide: Boolean = false) = bytes {
    writeInt(if (wide) 1 else payload.size + 8)
    writeBytes(name)
    if (wide) writeLong(payload.size + 16L)
    write(payload)
  }

  private fun bytes(write: DataOutputStream.() -> Unit): ByteArray {
    val stream = ByteArrayOutputStream()
    DataOutputStream(stream).use(write)
    return stream.toByteArray()
  }
}
