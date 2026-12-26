// Adapted from ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff for W2T.
package w2t.save

import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

internal object MediaTimestamps {
  private val localFormat = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
  private val offsetFormat = DateTimeFormatter.ofPattern("xxx", Locale.ROOT)
  private val retrieverFormat = DateTimeFormatterBuilder()
    .appendPattern("uuuuMMdd'T'HHmmss")
    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
    .appendOffset("+HHmm", "Z")
    .toFormatter(Locale.ROOT)

  enum class Format { EXIF, CONTAINER, OTHER }
  data class DateChoice(val instant: Instant?, val source: String)

  fun format(mime: String): Format = when (mime) {
    "image/jpeg", "image/png", "image/webp" -> Format.EXIF
    "video/mp4", "video/quicktime", "video/x-m4v", "video/3gpp" -> Format.CONTAINER
    else -> Format.OTHER
  }

  fun choose(requested: Instant?, source: String, existing: Instant?, alwaysUseMessageDate: Boolean): DateChoice = when {
    requested == null -> DateChoice(null, "none")
    !alwaysUseMessageDate && existing != null -> DateChoice(existing, "capture")
    else -> DateChoice(requested, source)
  }

  fun close(actual: Instant?, expected: Instant?): Boolean =
    actual != null && expected != null && Duration.between(expected, actual).abs() <= Duration.ofSeconds(2)

  /**
   * The file's own capture date. The evidence hierarchy is explicit:
   *
   * 1. `DateTimeOriginal` is the only authoritative original-capture field.
   * 2. `DateTimeDigitized` is accepted conservatively, only when no valid original exists; it
   *    describes when the file was digitized, which for a camera import is the capture time.
   * 3. Generic `DateTime` (the modification tag) is never treated as capture evidence. An editor,
   *    a messaging app or a 2026 export can rewrite it without the photo being taken then.
   *
   * A malformed, placeholder or out-of-range value is skipped instead of reinterpreted, so a
   * conflicting modification tag never replaces a plausible original capture date.
   */
  data class ExifDate(
    val instant: Instant?, val offsetPresent: Boolean, val fromOriginal: Boolean
  )

  fun readExifDate(exif: ExifInterface, zone: ZoneId, now: Long = System.currentTimeMillis()): ExifDate =
    exifDate(zone, now,
      exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
      exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
      exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
      exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED))

  internal fun exifDate(
    zone: ZoneId, now: Long, original: String?, originalOffset: String?,
    digitized: String?, digitizedOffset: String?
  ): ExifDate {
    fun read(value: String?, offset: String?, fromOriginal: Boolean): ExifDate? {
      val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
      val date = runCatching { LocalDateTime.parse(raw, localFormat) }.getOrNull() ?: return null
      val explicit = offset?.trim()?.takeIf { it.isNotEmpty() }
      // An explicit offset can come from a camera in a different zone. Without one,
      // neither a skipped local hour nor either side of a repeated hour is evidence.
      val resolved = if (explicit != null) runCatching { ZoneOffset.of(explicit) }.getOrNull()
        else zone.rules.getValidOffsets(date).singleOrNull()
      val instant = date.toInstant(resolved ?: return null)
      if (!ArchiveTimestampPolicy.plausible(instant.toEpochMilli(), now)) return null
      return ExifDate(instant, explicit != null, fromOriginal)
    }
    return read(original, originalOffset, true) ?: read(digitized, digitizedOffset, false)
      ?: ExifDate(null, false, false)
  }

  fun readExif(exif: ExifInterface, zone: ZoneId, requireOffset: Boolean = false): Instant? {
    val date = readExifDate(exif, zone)
    if (requireOffset && !date.offsetPresent) return null
    return date.instant
  }

  fun writeExif(file: File, date: Instant, zone: ZoneId) {
    val local = date.atZone(zone)
    ExifInterface(file).apply {
      for (tag in listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED)) {
        setAttribute(tag, localFormat.format(local))
      }
      for (tag in listOf(ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED)) {
        setAttribute(tag, offsetFormat.format(local))
      }
      for (tag in listOf(ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED)) {
        setAttribute(tag, null)
      }
      saveAttributes()
    }
  }

  fun readVideo(retriever: MediaMetadataRetriever): Instant? {
    val date = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) ?: return null
    return runCatching { Instant.parse(date) }.getOrElse {
      runCatching { OffsetDateTime.parse(date, retrieverFormat).toInstant() }.getOrNull()
    }
  }
}
