// Timestamp selection and archival media preparation adapted from ChatStamp
// ad5ad65135139c69d40e6484cf059a3d4029deff (MediaTimestamps.kt, Mp4Timestamps.kt,
// ScopedMediaSaver.kt) for W2T. The metadata writers are the existing W2T adaptations; this file
// only decides which date is correct and publishes the prepared bytes.
package w2t.save

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.AtomicFile
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Where the selected archival timestamp came from. Never inferred from upload or import time. */
enum class TimestampOrigin { CAPTURE, MESSAGE, UNKNOWN }

/** The precision the source actually established. Minute exports never become second-level. */
enum class TimestampPrecision { SECOND, MINUTE, UNKNOWN }

/**
 * The durable preparation result. A successfully uploaded unchanged original after a failed
 * correction is [FAILED], never [CORRECTED]; an unsupported format is [UNSUPPORTED] even though
 * its bytes may still be backed up safely.
 */
enum class MetadataOutcome { PRESERVED, CORRECTED, UNSUPPORTED, FAILED }

/** One independent timestamp concept. Message time and archival time are never merged. */
data class ArchiveTimestamp(
    val epochMillis: Long?,
    val origin: TimestampOrigin,
    val precision: TimestampPrecision,
    val zone: String,
    val offsetPresent: Boolean
)

/**
 * The archival timestamp decision.
 *
 * 1. A reliable capture timestamp inside the media wins and the source bytes stay untouched.
 * 2. Otherwise the matched WhatsApp message time is used with the source zone and precision.
 * 3. Otherwise nothing is written and the limitation is recorded.
 */
object ArchiveTimestampPolicy {
    /** Bumped whenever selection rules or written fields change; stored with every result. */
    const val VERSION = 2

    private val earliest = LocalDate.of(1990, 1, 1).atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()

    /** Known camera and container placeholders that look like dates but are not one. */
    private val placeholders = listOf(LocalDate.of(1904, 1, 1), LocalDate.of(1970, 1, 1),
        LocalDate.of(1980, 1, 1)).map {
        it.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
    }.toSet()

    /** Reject placeholder, pre-1990 and future dates instead of inventing a plausible one. */
    fun plausible(epochMillis: Long?, now: Long = System.currentTimeMillis()): Boolean {
        epochMillis ?: return false
        if (epochMillis in placeholders) return false
        if (epochMillis < earliest) return false
        return epochMillis <= now + 48L * 3600_000
    }

    /** Two independent embedded dates that disagree by more than a day are not one decision. */
    fun contradicts(first: Long?, second: Long?, tolerance: Long = 24L * 3600_000): Boolean =
        first != null && second != null && kotlin.math.abs(first - second) > tolerance

    fun select(
        captureMillis: Long?, captureOffsetPresent: Boolean, messageMillis: Long?,
        precision: TimestampPrecision, zone: String, now: Long = System.currentTimeMillis()
    ): ArchiveTimestamp = when {
        plausible(captureMillis, now) -> ArchiveTimestamp(
            captureMillis!!, TimestampOrigin.CAPTURE, TimestampPrecision.SECOND, zone, captureOffsetPresent
        )
        plausible(messageMillis, now) -> ArchiveTimestamp(
            messageMillis!!, TimestampOrigin.MESSAGE, precision, zone, false
        )
        else -> ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, zone, false)
    }

    /** A transcript time with a seconds field carried it; a minute export cannot claim seconds. */
    fun precisionOf(rawTime: String): TimestampPrecision {
        val match = clockTail.find(rawTime.trim()) ?: return TimestampPrecision.UNKNOWN
        return if (match.groupValues[3].isNotEmpty()) TimestampPrecision.SECOND
        else TimestampPrecision.MINUTE
    }

    private val clockTail = Regex(
        """(?:^|[\s,])\s*(\d{1,2})[:.](\d{2})(?:[:.](\d{2}))?(?:\s*([AP])\.?\s*M\.?)?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** Written values must read back inside the precision the source established. */
    fun toleranceMillis(precision: TimestampPrecision): Long = when (precision) {
        TimestampPrecision.SECOND -> 2_000
        TimestampPrecision.MINUTE -> 59_000
        TimestampPrecision.UNKNOWN -> 0
    }
}

private fun extensionMime(extension: String): String = when (extension) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "mp4" -> "video/mp4"
    "mov" -> "video/quicktime"
    "m4v" -> "video/x-m4v"
    "3gp", "3gpp" -> "video/3gpp"
    else -> ""
}

/** MIME first, then the export filename. An octet-stream attachment still keeps its format. */
internal fun archivalFormat(name: String, mime: String): MediaTimestamps.Format {
    val declared = MediaTimestamps.format(mime.substringBefore(';').trim().lowercase(Locale.ROOT))
    if (declared != MediaTimestamps.Format.OTHER) return declared
    return MediaTimestamps.format(extensionMime(name.substringAfterLast('.', "").lowercase(Locale.ROOT)))
}

/**
 * A previously decided archival artifact. When the bytes on disk already hash to [sha256] the
 * stored decision wins, so a restored corrected file keeps MESSAGE provenance instead of being
 * re-read as a camera capture.
 */
internal data class KnownArtifact(
    val sha256: String,
    val selected: ArchiveTimestamp,
    val embeddedMillis: Long?,
    val outcome: MetadataOutcome,
    val verified: Boolean,
    val failure: String? = null,
    val policy: Int = ArchiveTimestampPolicy.VERSION
)

/**
 * The decision recorded for one occurrence. Local bytes are only reused when they are this exact
 * object or carry the same selected timestamp, so another occurrence's corrected copy is never
 * silently substituted for the requested representation.
 */
internal data class ArchivalDecision(
    val digest: String,
    val epochMillis: Long?,
    val origin: TimestampOrigin,
    val precision: TimestampPrecision,
    val zone: String = ""
) {
    fun compatible(other: KnownArtifact): Boolean =
        digest == other.sha256 || (epochMillis != null && other.selected.epochMillis == epochMillis &&
            other.selected.origin == origin && (zone.isBlank() || other.selected.zone == zone))
}

internal fun isCompatibleArtifact(known: KnownArtifact, request: PrepareRequest, zone: ZoneId): Boolean {
    val expected = request.expected
    if (expected != null) return expected.compatible(known)
    return when (known.selected.origin) {
        TimestampOrigin.CAPTURE -> true
        TimestampOrigin.MESSAGE -> request.messageMillis != null &&
            known.selected.epochMillis == request.messageMillis &&
            known.selected.zone == zone.id &&
            known.selected.precision == request.precision
        TimestampOrigin.UNKNOWN -> request.messageMillis == null &&
            known.outcome == MetadataOutcome.UNSUPPORTED
    }
}

/** Everything the preparation service needs. It does not depend on Compose or Downloads. */
internal data class PrepareRequest(
    val source: File,
    val name: String,
    val mime: String,
    val sourceDigest: String,
    val messageMillis: Long?,
    val precision: TimestampPrecision,
    val zone: String,
    val conversationId: String = "",
    val position: Int = -1,
    /** Stable identity of the message-to-media occurrence this request resolves. */
    val occurrenceKey: String = "",
    /**
     * Every previously decided artifact whose bytes may still be on disk: this occurrence's own
     * result first, then the attachment slot and other occurrences. The candidate whose digest
     * matches the bytes found is the one reused, so a restored copy keeps its recorded decision
     * instead of being re-read as a camera capture.
     */
    val known: List<KnownArtifact> = emptyList(),
    /** The archived representation this occurrence requires, when one was recorded. */
    val expected: ArchivalDecision? = null
)

/**
 * The prepared artifact. [file] is always a readable file: either the untouched source or a
 * durable prepared copy. [sha256] and [bytes] describe the exact archival bytes to upload.
 */
internal data class PreparedMedia(
    val file: File,
    val name: String,
    val sha256: String,
    val bytes: Long,
    val mime: String,
    val sourcePath: String,
    val captureMillis: Long?,
    val selected: ArchiveTimestamp,
    val embeddedMillis: Long?,
    val outcome: MetadataOutcome,
    val verified: Boolean,
    val failure: String? = null,
    val format: MediaTimestamps.Format = MediaTimestamps.Format.OTHER,
    /** Digest of the original import bytes, independent of the prepared bytes. */
    val sourceDigest: String = "",
    val occurrenceKey: String = "",
    val policy: Int = ArchiveTimestampPolicy.VERSION
) {
    /** True when [file] is a derived copy rather than the user's stored attachment. */
    val derived get() = file.path != sourcePath
}

/**
 * Prepares one attachment for archival upload, sharing and explicit device saving.
 *
 * The source is never modified. When no embedded correction is required the source bytes are
 * reused directly. Otherwise a private working copy is written, reopened, verified and published
 * atomically. Prepared copies live in non-disposable app storage and are reused until trimmed.
 */
internal class ArchiveMediaPreparer(
    private val app: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val space: (File) -> Long = { it.usableSpace }
) {
    private val root = File(app.noBackupFilesDir, "archive-media").canonicalFile
    private val index = AtomicFile(File(root, "index.json"))
    private val parts = File(root, "parts").canonicalFile
    private val privateRoots = listOf(
        File(app.noBackupFilesDir, "library"),
        File(app.cacheDir, "chat-media"),
        File(app.noBackupFilesDir, "staging"),
        File(app.filesDir, "drive/payloads"),
        root
    ).map { it.canonicalFile }

    fun authorized(file: File): Boolean {
        if (!file.isFile || !file.canRead()) return false
        return privateRoots.any { file.canonicalPath.startsWith(it.path + File.separator) }
    }

    /** Read-only inspection of reliable embedded capture time without creating prepared copies. */
    fun inspectCaptureMillis(file: File, name: String, zoneId: String, messageMillis: Long? = null): Long? {
        val format = archivalFormat(name, "")
        if (format == MediaTimestamps.Format.OTHER || !authorized(file)) return null
        val zone = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())
        val now = clock()
        val found = inspect(file, format, zone, now)
        val reliable = found.captureMillis?.takeIf { capture ->
            found.fromOriginal || messageMillis == null || capture <= messageMillis + 24L * 3600_000
        } ?: return null
        return reliable.takeIf { ArchiveTimestampPolicy.plausible(it, now) }
    }

    /** Serialized so a share and a background upload cannot publish or trim the same entry. */
    fun prepare(request: PrepareRequest): PreparedMedia = synchronized(lock) { prepareLocked(request) }

    /**
     * Look up an already prepared artifact in the private preparation index without touching
     * [PrepareRequest.source]. Used when the attachment slot on disk holds another occurrence's
     * bytes or was evicted, while this occurrence's own prepared copy is still cached locally.
     */
    fun findPrepared(request: PrepareRequest): PreparedMedia? = synchronized(lock) {
        val declared = request.sourceDigest.takeIf { it.matches(hex64) } ?: return@synchronized null
        val zone = runCatching { ZoneId.of(request.zone) }.getOrDefault(ZoneId.systemDefault())
        val format = archivalFormat(request.name, request.mime)
        if (format == MediaTimestamps.Format.OTHER) return@synchronized null
        val expected = request.expected
        val targetMillis = expected?.epochMillis ?: request.messageMillis ?: return@synchronized null
        val origin = expected?.origin ?: TimestampOrigin.MESSAGE
        if (origin != TimestampOrigin.MESSAGE) return@synchronized null
        val precision = expected?.precision ?: request.precision
        val selected = ArchiveTimestamp(targetMillis, origin, precision, zone.id, false)
        val key = key(declared, selected, format)
        reuse(key, request)?.takeIf { expected == null || expected.digest == it.sha256 }
    }

    private fun prepareLocked(request: PrepareRequest): PreparedMedia {
        val now = clock()
        val zone = runCatching { ZoneId.of(request.zone) }.getOrDefault(ZoneId.systemDefault())
        val format = archivalFormat(request.name, request.mime)
        if (!authorized(request.source)) return failed(request, format, zone, "SOURCE_UNAVAILABLE")
        // The declared digest belongs to the original import. A restored or already prepared file
        // has different bytes, so the digest is always checked against the bytes on disk.
        val actual = fullHashOf(request.source)
        val declared = request.sourceDigest.takeIf { it.matches(hex64) }
        request.known.firstOrNull { it.sha256.length == 64 && it.sha256 == actual }?.let { known ->
            // These bytes already carry a decided timestamp. Reuse them only when that decision is
            // the one this occurrence requires; otherwise they belong to a different occurrence.
            if (isCompatibleArtifact(known, request, zone)) return PreparedMedia(
                request.source, request.name, actual, request.source.length(), request.mime,
                request.source.path, null, known.selected, known.embeddedMillis, known.outcome,
                known.verified, known.failure, format,
                request.sourceDigest.takeIf { it == actual }.orEmpty(), request.occurrenceKey, known.policy
            )
            return rejected(request, format, zone, actual, "SOURCE_CHANGED")
        }
        // Bytes that are neither the recorded source nor a recorded artifact cannot be trusted as
        // input; the caller resolves the archived object instead of re-dating unknown content.
        if (declared != null && actual != declared) {
            return rejected(request, format, zone, actual, "SOURCE_CHANGED")
        }
        val found = inspect(request.source, format, zone, now)
        // Digitized dates without an original capture tag are only accepted conservatively; a
        // post-message digitization timestamp (e.g. a 2026 re-save of a 2018 photo) is rejected.
        val reliableCapture = found.captureMillis?.takeIf { capture ->
            found.fromOriginal || request.messageMillis == null || capture <= request.messageMillis + 24L * 3600_000
        }
        val selected = ArchiveTimestampPolicy.select(
            reliableCapture, found.offsetPresent, request.messageMillis, request.precision, zone.id, now
        )
        val sourceDigest = request.sourceDigest.takeIf { it.matches(hex64) && it == actual } ?: actual
        val untouched = PreparedMedia(
            request.source, request.name, sourceDigest, request.source.length(), request.mime,
            request.source.path, reliableCapture, selected, found.embeddedMillis,
            if (selected.origin == TimestampOrigin.CAPTURE) MetadataOutcome.PRESERVED else MetadataOutcome.UNSUPPORTED,
            verified = selected.origin == TimestampOrigin.CAPTURE, format = format,
            sourceDigest = sourceDigest, occurrenceKey = request.occurrenceKey
        )
        if (selected.origin != TimestampOrigin.MESSAGE) return untouched
        if (format == MediaTimestamps.Format.OTHER) {
            // Nothing can be embedded in this format, so no archival timestamp is claimed.
            return untouched.copy(
                selected = ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, zone.id, false),
                outcome = MetadataOutcome.UNSUPPORTED
            )
        }

        val key = key(sourceDigest, selected, format)
        reuse(key, request)?.let { return it }
        // A fresh installation has no preparation directory yet. Create it before asking how much
        // space it has, and report a creation failure separately from genuinely low storage.
        storageFailure(request.source.length())?.let {
            return untouched.copy(sourceDigest = sourceDigest, outcome = MetadataOutcome.FAILED, failure = it)
        }
        val instant = Instant.ofEpochMilli(selected.epochMillis!!)
        val directory = File(root, key.take(32)).canonicalFile
        val part = try {
            prepareCopy(directory, request, instant, zone, format, found)
        } catch (e: Exception) {
            return untouched.copy(sourceDigest = sourceDigest, outcome = MetadataOutcome.FAILED, failure = failureCode(e))
        }
        val digest = part.sha256
        val target = File(directory, safeName(request.name)).canonicalFile
        check(target.parentFile == directory)
        if (target.isFile) check(target.delete())
        if (!part.file.renameTo(target)) {
            part.file.delete()
            return untouched.copy(sourceDigest = sourceDigest, outcome = MetadataOutcome.FAILED, failure = "IO_ERROR")
        }
        val done = PreparedMedia(
            target, request.name, digest, target.length(), request.mime, request.source.path,
            reliableCapture, selected, part.embedded, part.outcome, part.verified, part.failure, format,
            sourceDigest, request.occurrenceKey
        )
        // A failed index write still leaves valid bytes on disk; the next preparation rewrites them.
        runCatching { remember(key, done, request) }
        return done
    }

    private fun failed(request: PrepareRequest, format: MediaTimestamps.Format, zone: ZoneId, code: String) =
        PreparedMedia(
            request.source, request.name, request.sourceDigest, request.source.length(), request.mime,
            request.source.path, null,
            ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, zone.id, false),
            null, MetadataOutcome.FAILED, verified = false, failure = code, format = format,
            sourceDigest = request.sourceDigest, occurrenceKey = request.occurrenceKey
        )

    /** Bytes that exist but are not a valid input for this occurrence. Nothing is written. */
    private fun rejected(
        request: PrepareRequest, format: MediaTimestamps.Format, zone: ZoneId, actual: String, code: String
    ) = PreparedMedia(
        request.source, request.name, actual, request.source.length(), request.mime,
        request.source.path, null,
        ArchiveTimestamp(null, TimestampOrigin.UNKNOWN, TimestampPrecision.UNKNOWN, zone.id, false),
        null, MetadataOutcome.FAILED, verified = false, failure = code, format = format,
        sourceDigest = request.sourceDigest, occurrenceKey = request.occurrenceKey
    )

    /** Delete durable working copies that are no longer worth keeping. */
    fun trim(maxAgeMillis: Long = 7L * 24 * 3600_000, maxBytes: Long = 512L * 1024 * 1024) =
        synchronized(lock) { trimLocked(maxAgeMillis, maxBytes) }

    private fun trimLocked(maxAgeMillis: Long, maxBytes: Long) {
        val entries = readIndex()
        if (entries.isEmpty()) return
        val now = clock()
        var total = 0L
        val remove = mutableSetOf<String>()
        for ((key, entry) in entries.entries.sortedByDescending { it.value.created }) {
            val file = File(entry.path)
            if (!file.isFile || now - entry.created > maxAgeMillis) {
                file.delete()
                remove += key
                continue
            }
            total += entry.bytes
            if (total > maxBytes) {
                file.delete()
                remove += key
            }
        }
        if (remove.isNotEmpty()) writeIndex(entries - remove)
        parts.listFiles()?.forEach { if (now - it.lastModified() > 3600_000) it.deleteRecursively() }
    }

    private data class Inspection(
        val captureMillis: Long?, val offsetPresent: Boolean, val embeddedMillis: Long?,
        val width: Int, val height: Int, val duration: Long, val fromOriginal: Boolean = true
    )
    private data class Written(
        val file: File, val sha256: String, val embedded: Long?, val outcome: MetadataOutcome,
        val verified: Boolean, val failure: String? = null
    )

    private fun inspect(file: File, format: MediaTimestamps.Format, zone: ZoneId, now: Long): Inspection = when (format) {
        MediaTimestamps.Format.EXIF -> runCatching {
            val exif = ExifInterface(file)
            val date = MediaTimestamps.readExifDate(exif, zone, now)
            val capture = date.instant?.toEpochMilli()
            Inspection(capture, date.offsetPresent, capture,
                exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0),
                exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0), 0, date.fromOriginal)
        }.getOrDefault(Inspection(null, false, null, 0, 0, 0, true))
        MediaTimestamps.Format.CONTAINER -> video(file, now)
        MediaTimestamps.Format.OTHER -> Inspection(null, false, null, 0, 0, 0, true)
    }

    private fun video(file: File, now: Long): Inspection {
        // The container header is authoritative for the date; a decoder that cannot open the file
        // must not discard a header timestamp that was read successfully.
        val capture = runCatching {
            Mp4Timestamps.readCreation(file)?.takeIf { ArchiveTimestampPolicy.plausible(it.toEpochMilli(), now) }
                ?: retriever(file) {
                    MediaTimestamps.readVideo(it)?.takeIf { t -> ArchiveTimestampPolicy.plausible(t.toEpochMilli(), now) }
                }
        }.getOrNull()?.toEpochMilli()
        var width = 0
        var height = 0
        var duration = 0L
        runCatching {
            retriever(file) { reader ->
                width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            }
        }
        return Inspection(capture, capture != null, capture, width, height, duration, true)
    }

    private fun <T> retriever(file: File, block: (MediaMetadataRetriever) -> T): T {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.absolutePath)
            block(reader)
        } finally {
            runCatching { reader.release() }
        }
    }

    private fun prepareCopy(
        directory: File, request: PrepareRequest, instant: Instant, zone: ZoneId,
        format: MediaTimestamps.Format, found: Inspection
    ): Written {
        if (!(directory.isDirectory || directory.mkdirs() || directory.isDirectory)) {
            throw IOException("STORAGE_UNAVAILABLE")
        }
        if (!(parts.isDirectory || parts.mkdirs() || parts.isDirectory)) throw IOException("STORAGE_UNAVAILABLE")
        val part = File.createTempFile("prep-", ".part", parts)
        try {
            request.source.inputStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("INTERRUPTED")
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
            check(part.length() == request.source.length()) { "SOURCE_CHANGED" }
            when (format) {
                MediaTimestamps.Format.EXIF -> MediaTimestamps.writeExif(part, instant, zone)
                MediaTimestamps.Format.CONTAINER -> Mp4Timestamps.rewrite(part, instant)
                else -> throw IOException("UNSUPPORTED")
            }
            // Reopen the closed output: pixels, streams and duration must be unchanged.
            val after = inspect(part, format, zone, clock())
            if (found.width > 0 && (after.width != found.width || after.height != found.height)) {
                throw IOException("MEDIA_CHANGED")
            }
            if (found.duration > 0 && (after.duration <= 0 ||
                kotlin.math.abs(after.duration - found.duration) > 1000)) throw IOException("MEDIA_CHANGED")
            val expected = instant.toEpochMilli()
            val readback = when (format) {
                MediaTimestamps.Format.EXIF -> runCatching {
                    MediaTimestamps.readExif(ExifInterface(part), zone, requireOffset = true)
                }.getOrNull()?.toEpochMilli()
                else -> after.embeddedMillis
            }
            if (readback == null || kotlin.math.abs(readback - expected) > 2_000) {
                throw IOException("METADATA_UNVERIFIED")
            }
            return Written(part, fullHashOf(part), readback, MetadataOutcome.CORRECTED, true)
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
    }

    private fun reuse(key: String, request: PrepareRequest): PreparedMedia? {
        val entry = readIndex()[key] ?: return null
        val file = File(entry.path)
        if (!file.isFile || file.length() != entry.bytes) return null
        if (fullHashOf(file) != entry.sha256) {
            file.delete()
            return null
        }
        return PreparedMedia(
            file, request.name, entry.sha256, entry.bytes, request.mime, request.source.path, entry.capture,
            entry.selected, entry.embedded, entry.outcome, entry.verified, entry.failure, entry.format,
            entry.source.ifBlank { request.sourceDigest }, request.occurrenceKey, entry.policy
        )
    }

    /**
     * Prepare the private working area. Returns null when it is usable and a stable reason code
     * otherwise, so the caller can distinguish an unwritable directory from low storage.
     */
    private fun storageFailure(needed: Long): String? {
        if (!(root.isDirectory || root.mkdirs() || root.isDirectory)) return "STORAGE_UNAVAILABLE"
        if (!(parts.isDirectory || parts.mkdirs() || parts.isDirectory)) return "STORAGE_UNAVAILABLE"
        return if (space(root) <= needed + 16L * 1024 * 1024) "NO_SPACE" else null
    }

    private fun key(digest: String, selected: ArchiveTimestamp, format: MediaTimestamps.Format): String =
        sha256("$digest\u0001${selected.epochMillis}\u0001${selected.origin}\u0001${selected.precision}" +
            "\u0001${selected.zone}\u0001${ArchiveTimestampPolicy.VERSION}\u0001$format")

    private data class Entry(
        val path: String, val sha256: String, val bytes: Long, val created: Long,
        val capture: Long?, val selected: ArchiveTimestamp, val embedded: Long?,
        val outcome: MetadataOutcome, val verified: Boolean, val failure: String?,
        val format: MediaTimestamps.Format, val source: String = "", val policy: Int = ArchiveTimestampPolicy.VERSION
    )

    private fun remember(key: String, media: PreparedMedia, request: PrepareRequest) {
        val entries = readIndex().toMutableMap()
        entries[key] = Entry(media.file.path, media.sha256, media.bytes, clock(), media.captureMillis,
            media.selected, media.embeddedMillis, media.outcome, media.verified, media.failure, media.format,
            media.sourceDigest.ifBlank { request.sourceDigest }, media.policy)
        writeIndex(entries)
    }

    private fun readIndex(): Map<String, Entry> = runCatching {
        val rootJson = JSONObject(index.readFully().toString(Charsets.UTF_8))
        val items = rootJson.optJSONObject("entries") ?: return emptyMap()
        items.keys().asSequence().associateWith { key ->
            val row = items.getJSONObject(key)
            Entry(
                row.getString("path"), row.getString("sha"), row.getLong("bytes"), row.getLong("created"),
                row.optLong("capture").takeIf { it > 0 }, ArchiveTimestamp(
                    row.optLong("selected").takeIf { it > 0 }, TimestampOrigin.valueOf(row.getString("origin")),
                    TimestampPrecision.valueOf(row.getString("precision")), row.getString("zone"),
                    row.optBoolean("offset")
                ),
                row.optLong("embedded").takeIf { it > 0 }, MetadataOutcome.valueOf(row.getString("outcome")),
                row.getBoolean("verified"), row.optString("failure").takeIf { it.isNotBlank() },
                runCatching { MediaTimestamps.Format.valueOf(row.getString("format")) }
                    .getOrDefault(MediaTimestamps.Format.OTHER),
                row.optString("source"), row.optInt("policy", ArchiveTimestampPolicy.VERSION)
            )
        }
    }.getOrDefault(emptyMap())

    private fun writeIndex(entries: Map<String, Entry>) {
        if (!(root.isDirectory || root.mkdirs() || root.isDirectory)) return
        val items = JSONObject()
        for ((key, entry) in entries) {
            items.put(key, JSONObject().put("path", entry.path).put("sha", entry.sha256)
                .put("bytes", entry.bytes).put("created", entry.created)
                .put("capture", entry.capture ?: 0L).put("selected", entry.selected.epochMillis ?: 0L)
                .put("origin", entry.selected.origin.name).put("precision", entry.selected.precision.name)
                .put("zone", entry.selected.zone).put("offset", entry.selected.offsetPresent)
                .put("embedded", entry.embedded ?: 0L).put("outcome", entry.outcome.name)
                .put("verified", entry.verified).put("failure", entry.failure.orEmpty())
                .put("format", entry.format.name).put("source", entry.source).put("policy", entry.policy))
        }
        val bytes = JSONObject().put("version", ArchiveTimestampPolicy.VERSION)
            .put("entries", items).toString().toByteArray()
        val stream = index.startWrite()
        try {
            stream.write(bytes)
            index.finishWrite(stream)
        } catch (e: Exception) {
            index.failWrite(stream)
            throw e
        }
    }

    private fun safeName(value: String): String {
        val base = value.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().trim('.', ' ')
        return base.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "attachment"
    }

    companion object {
        private val lock = Any()
        private val hex64 = Regex("[a-f0-9]{64}")
        private val codes = setOf(
            "SOURCE_UNAVAILABLE", "STORAGE_UNAVAILABLE", "NO_SPACE", "UNSUPPORTED", "SOURCE_CHANGED",
            "MEDIA_CHANGED", "METADATA_UNVERIFIED", "INTERRUPTED", "IO_ERROR"
        )

        /** Stable, non-private failure reason. Raw exception text is never persisted. */
        internal fun failureCode(error: Throwable): String = when {
            error.message in codes -> error.message!!
            error is InterruptedException -> "INTERRUPTED"
            else -> "IO_ERROR"
        }

        internal fun fullHashOf(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}
