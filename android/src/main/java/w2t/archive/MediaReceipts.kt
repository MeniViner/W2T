package w2t.archive

import org.json.JSONObject
import w2t.cloud.BackupObject

/** The source digest can differ from each dated archival occurrence. Omitted attachments
 * have no media slot and must never create a missing cloud-object warning. */
internal fun requiredObjects(meta: JSONObject): Set<String> {
    val sources = meta.optJSONArray("digests") ?: return emptySet()
    val canonical = meta.optJSONArray("archival")
    val occurrences = meta.optJSONArray("archiveOccurrences")
    val bySlot = mutableMapOf<Int, MutableSet<String>>()
    if (occurrences != null) for (i in 0 until occurrences.length()) {
        val row = occurrences.getJSONObject(i)
        val slot = row.getInt("attachment")
        require(slot in 0 until sources.length())
        val digest = row.optString("archival")
        if (archiveDigest.matches(digest)) bySlot.getOrPut(slot) { linkedSetOf() } += digest
    }
    return buildSet {
        for (i in 0 until sources.length()) {
            val corrected = canonical?.optString(i)?.takeIf(archiveDigest::matches)
            if (corrected != null) add(corrected)
            val artifacts = bySlot[i].orEmpty()
            addAll(artifacts)
            if (artifacts.isEmpty() && corrected == null) add(sources.getString(i))
        }
    }
}

/** Bind transport proof to the exact archive, message, unique file ID, protection and size.
 * The digest of this reference stays inside the encrypted transcript. */
internal fun BackupObject.receipt(): String {
    require(kind == "raw" || kind == "media")
    require(messageId > 0 && file.bytes >= 0 && archiveDigest.matches(locator))
    return "$kind/$messageId/${file.bytes}/$locator"
}

internal fun missingObjects(
    meta: JSONObject,
    inventory: Map<String, BackupObject>,
    localReceipt: (String) -> String?
): Set<String> {
    val published = meta.optJSONObject("archiveObjects")
    return requiredObjects(meta).filterTo(linkedSetOf()) { digest ->
        val item = inventory[digest]
        val expected = published?.optString(digest) ?: localReceipt(digest)
        item == null || item.kind !in setOf("raw", "media") || item.file.sha256 != digest ||
            expected != null && item.receipt() != expected
    }
}
