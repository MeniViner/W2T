// Output labels and replacement criteria adapted from ChatStamp ad5ad65135139c69d40e6484cf059a3d4029deff SaveRecords.kt.
package w2t.save

import java.security.MessageDigest
import java.util.Locale

enum class DuplicatePolicy { SKIP, KEEP_BOTH, SAFE_REPLACE }

data class SaveOptions(
    val folder: String = "W2T",
    val sender: String? = null,
    val groupBySender: Boolean = false,
    val groupByType: Boolean = false,
    val timestampFolder: String? = null,
    val duplicate: DuplicatePolicy = DuplicatePolicy.SKIP,
    val zoneId: String = "UTC",
    val displayName: String? = null,
    val conversationId: String? = null,
    val combineVisuals: Boolean = true
) {
    internal fun segments(mime: String): List<String> = buildList {
        if (conversationId != null) add("W2T")
        add(cleanLabel(folder, "W2T"))
        if (!timestampFolder.isNullOrBlank()) add(cleanSegment(timestampFolder))
        if (groupBySender) add(cleanLabel(sender.orEmpty(), "Unknown sender"))
        if (groupByType) add(when {
            mime == "image/gif" && conversationId != null -> "GIFs"
            mime == "image/webp" || mime == "image/gif" -> "Stickers"
            !combineVisuals && mime.startsWith("image/") -> "Photos"
            !combineVisuals && mime.startsWith("video/") -> "Videos"
            mime.startsWith("image/") || mime.startsWith("video/") -> "Media"
            conversationId != null && mime.startsWith("audio/") &&
                mime != "audio/opus" && !displayName.orEmpty().endsWith(".opus", ignoreCase = true) -> "Audio"
            mime.startsWith("audio/") -> "Voice notes"
            mime == "application/octet-stream" -> "Other"
            else -> "Documents"
        })
    }
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it) }

internal fun receiptKey(folder: String, name: String, digest: String, epochMillis: Long?): String =
    MessageDigest.getInstance("SHA-256").digest(
        listOf(folder, name, digest, epochMillis.toString()).joinToString("") { "${it.length}:$it" }.toByteArray()
    ).hex()

internal fun cleanSegment(value: String): String = value.replace(Regex("[\\\\/:*?\"<>|\\p{Cc}]"), "_")
  .trim().trim('.').ifBlank { "Imported Chat" }.take(54)

private fun cleanLabel(value: String, fallback: String): String = value
  .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
  .replace(Regex("[\\s\\p{Z}\\uFEFF]+"), " ")
  .trim().trim('.').ifBlank { fallback }.let(::cleanSegment)

internal fun collisionName(filename: String, suffix: String): String {
  val dot = filename.lastIndexOf('.')
  return if (dot > 0) filename.substring(0, dot) + "-$suffix" + filename.substring(dot) else "$filename-$suffix"
}

internal fun mayRemoveReplacedFile(
  bytesVerified: Boolean, hasTarget: Boolean, dateVerification: String, needsCaptureDate: Boolean
): Boolean = bytesVerified && (!hasTarget || dateVerification == "verified" ||
  (!needsCaptureDate && dateVerification == "mtime-only"))

/** Immutable identity at publication. Reject path reuse after a MediaStore rebuild. */
internal data class OutputIdentity(
    val uri: String, val path: String, val name: String, val owner: String,
    val generation: Long, val version: String
) {
    fun authorizes(actual: OutputIdentity?, packageName: String, expected: String, observed: String): Boolean =
        actual == this && owner == packageName && generation > 0 && version.isNotBlank() &&
            path.startsWith("Download/") && expected.isNotBlank() && expected == observed
}

/** Resolve title collisions once. Subsequent renames continue to use the already chosen directory. */
internal fun availableConversationName(title: String, existing: Collection<String>): String {
    val base = cleanLabel(title, "Imported Chat")
    val used = existing.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    if (base.lowercase(Locale.ROOT) !in used) return base
    for (number in 2..used.size + 2) {
        val suffix = " ($number)"
        val candidate = base.take(54 - suffix.length) + suffix
        if (candidate.lowercase(Locale.ROOT) !in used) return candidate
    }
    error("Folder list changed")
}
