package w2t.local

import java.security.MessageDigest
import java.util.Locale
import w2t.chat.ChatMessage
import w2t.save.ArchivalDecision
import w2t.save.ArchiveTimestamp
import w2t.save.ArchiveTimestampPolicy
import w2t.save.KnownArtifact
import w2t.save.MetadataOutcome
import w2t.save.PreparedMedia
import w2t.save.PrepareRequest
import w2t.save.TimestampOrigin
import w2t.save.TimestampPrecision

/**
 * Bridge between a stored conversation and the archival preparation service. Message time stays
 * a property of the transcript; the archival timestamp is decided by the preparation policy.
 *
 * A physical attachment may be referenced by several messages. Each reference is an occurrence
 * with its own original timestamp and its own preparation result, while the source digest stays
 * a property of the stored bytes.
 */

/** Stable identity for one message-to-media occurrence. Survives merges that keep the message. */
internal fun messageKey(message: ChatMessage): String = sha256Hex(
    listOf(message.sender.orEmpty(), message.time, message.text, message.attachment.orEmpty())
        .joinToString("\u0001")
)

private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(Locale.ROOT, it) }

/** The canonical occurrence (first linked message) when no explicit row is supplied. */
internal fun Snapshot.occurrenceRow(attachment: Int, message: Int?): Int? =
    message?.takeIf { it in occurrences[attachment].orEmpty() } ?: messageByAttachment[attachment]

internal fun Snapshot.messageFor(attachment: Int, message: Int? = null): ChatMessage? =
    occurrenceRow(attachment, message)?.let { messages.getOrNull(it) }

internal fun Snapshot.occurrence(attachment: Int, message: Int?): ArchivalOccurrence? {
    val row = occurrenceRow(attachment, message)
    val key = row?.let { messageKey(messages[it]) }.orEmpty()
    val slot = positions.getOrElse(attachment) { attachment }
    return archivalOccurrences.firstOrNull { it.key == key && it.attachment == slot }
}

/** The recorded, verified archival object for one occurrence. A preserved capture has none. */
internal data class ArchivalTarget(
    val digest: String,
    val selected: ArchiveTimestamp,
    val outcome: MetadataOutcome
)

private fun Snapshot.firstLink(attachment: Int, message: Int?): Boolean =
    message == null || occurrenceRow(attachment, message) == messageByAttachment[attachment]

/** Only inherit stored slot metadata if it still belongs to the first link.
 * A new preparation replaces the slot for the first link even after a prepend. */
internal fun Snapshot.isCanonical(attachment: Int, message: Int?): Boolean =
    firstLink(attachment, message) && compatibleSlot(attachment)

/**
 * The exact archival object recorded for the requested occurrence, or null when the occurrence
 * is not archived yet or is a preserved capture whose bytes are the original source.
 *
 * Legacy records only carry attachment-level arrays; those describe the canonical occurrence.
 */
internal fun Snapshot.archivalTarget(attachment: Int, message: Int? = null): ArchivalTarget? {
    val source = sourceDigest(attachment)
    archivable(occurrence(attachment, message))?.let { return it }
    if (!isCanonical(attachment, message)) return null
    val archival = archival.getOrNull(attachment)?.takeIf { it.length == 64 && it != source }
        ?: return null
    val epoch = archivalTimes.getOrNull(attachment)?.takeIf { it > 0 } ?: return null
    val origin = runCatching { TimestampOrigin.valueOf(archivalOrigins.getOrNull(attachment).orEmpty()) }
        .getOrDefault(TimestampOrigin.MESSAGE)
    if (origin == TimestampOrigin.UNKNOWN) return null
    val precision = if (epoch % 60_000L == 0L) TimestampPrecision.MINUTE else TimestampPrecision.SECOND
    return ArchivalTarget(archival, ArchiveTimestamp(epoch, origin, precision, zone, false),
        MetadataOutcome.CORRECTED)
}

private fun Snapshot.archivable(record: ArchivalOccurrence?): ArchivalTarget? {
    record ?: return null
    val source = record.source.takeIf { it.length == 64 } ?: sourceDigest(record.attachment)
    if (!record.verified || record.archival.length != 64 || record.archival == source ||
        record.epochMillis <= 0) return null
    val origin = runCatching { TimestampOrigin.valueOf(record.origin) }.getOrDefault(TimestampOrigin.UNKNOWN)
    if (origin == TimestampOrigin.UNKNOWN) return null
    val precision = runCatching { TimestampPrecision.valueOf(record.precision) }
        .getOrDefault(TimestampPrecision.UNKNOWN)
    val outcome = runCatching { MetadataOutcome.valueOf(record.outcome) }
        .getOrDefault(MetadataOutcome.CORRECTED)
    return ArchivalTarget(record.archival,
        ArchiveTimestamp(record.epochMillis, origin, precision, record.zone.ifBlank { zone },
            record.offsetPresent), outcome)
}

/** Every decision already made for bytes that may still be on disk, most specific first: this
 * occurrence's own result, then the attachment slot, then the other occurrences of the same
 * attachment. The preparation service reuses only the candidate that matches both the bytes it
 * found and the recorded decision for the requested occurrence.
 */
internal fun Snapshot.knownArtifact(attachment: Int, message: Int?): List<KnownArtifact> {
    val source = sourceDigest(attachment)
    val slot = positions.getOrElse(attachment) { attachment }
    val found = LinkedHashMap<String, KnownArtifact>()
    fun add(record: ArchivalOccurrence) {
        if (record.archival.length != 64 || record.archival == source || record.epochMillis <= 0) return
        val origin = runCatching { TimestampOrigin.valueOf(record.origin) }.getOrDefault(TimestampOrigin.UNKNOWN)
        if (origin == TimestampOrigin.UNKNOWN) return
        val precision = runCatching { TimestampPrecision.valueOf(record.precision) }
            .getOrDefault(TimestampPrecision.UNKNOWN)
        val outcome = runCatching { MetadataOutcome.valueOf(record.outcome) }
            .getOrDefault(MetadataOutcome.CORRECTED)
        found.putIfAbsent(record.archival, KnownArtifact(
            record.archival,
            ArchiveTimestamp(record.epochMillis, origin, precision, record.zone.ifBlank { zone },
                record.offsetPresent),
            record.embedded, outcome, record.verified, record.failure, record.policy
        ))
    }
    occurrence(attachment, message)?.let(::add)
    // 0.0.10 records only carry slot-level arrays. They are still a verified decision.
    val archival = archival.getOrNull(attachment)?.takeIf { it.length == 64 }
    if (archival != null && archival != source) {
        val epoch = archivalTimes.getOrNull(attachment)?.takeIf { it > 0 }
        val origin = runCatching { TimestampOrigin.valueOf(archivalOrigins.getOrNull(attachment).orEmpty()) }
            .getOrDefault(TimestampOrigin.MESSAGE)
        if (epoch != null && origin != TimestampOrigin.UNKNOWN) {
            val precision = if (epoch % 60_000L == 0L) TimestampPrecision.MINUTE else TimestampPrecision.SECOND
            found.putIfAbsent(archival, KnownArtifact(archival,
                ArchiveTimestamp(epoch, origin, precision, zone, false), null,
                MetadataOutcome.CORRECTED, verified = true))
        }
    }
    // A restored copy may hold another occurrence's artifact for the same stored bytes. Its
    // recorded decision still beats re-reading the written tag as a camera capture.
    for (record in archivalOccurrences) {
        if (record.attachment == slot) add(record)
    }
    return found.values.toList()
}

/** The original export name, never the prepared file name. */
internal fun Snapshot.exportName(attachment: Int): String =
    paths.getOrNull(attachment)?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: media.getOrNull(attachment)?.name.orEmpty()

internal fun Snapshot.archivalRequest(attachment: Int, message: Int? = null): PrepareRequest {
    val row = occurrenceRow(attachment, message)
    val chat = row?.let { messages.getOrNull(it) }
    val target = archivalTarget(attachment, message)
    return PrepareRequest(
        source = media[attachment],
        name = exportName(attachment),
        mime = "",
        sourceDigest = sourceDigest(attachment),
        messageMillis = chat?.epochMillis,
        precision = ArchiveTimestampPolicy.precisionOf(chat?.time.orEmpty()),
        zone = zone,
        conversationId = conversationId,
        position = positions.getOrElse(attachment) { attachment },
        occurrenceKey = row?.let { messageKey(messages[it]) }.orEmpty(),
        known = knownArtifact(attachment, message),
        expected = target?.let {
            ArchivalDecision(it.digest, it.selected.epochMillis, it.selected.origin, it.selected.precision,
                it.selected.zone)
        }
    )
}

/** Persistable result of preparing one occurrence, built from the actual prepared bytes. */
internal fun Snapshot.archivalRecord(
    attachment: Int, message: Int?, prepared: PreparedMedia
): ArchivalRecord {
    val row = occurrenceRow(attachment, message)
    return ArchivalRecord(
        sha256 = prepared.sha256,
        epochMillis = prepared.selected.epochMillis ?: 0L,
        origin = prepared.selected.origin.name,
        sourceDigest = prepared.sourceDigest.ifBlank { sourceDigest(attachment) },
        precision = prepared.selected.precision.name,
        zone = prepared.selected.zone,
        embeddedMillis = prepared.embeddedMillis,
        outcome = prepared.outcome.name,
        verified = prepared.verified,
        failure = prepared.failure,
        messageKey = row?.let { messageKey(messages[it]) }.orEmpty(),
        policy = prepared.policy,
        offsetPresent = prepared.selected.offsetPresent,
        slot = positions.getOrElse(attachment) { attachment },
        canonical = firstLink(attachment, message)
    )
}

/**
 * The archival work for a conversation: one target per message-to-media occurrence, plus one for
 * each supplied attachment no message references. Repeated references to identical bytes are
 * separate targets because each keeps its own message time; the transfer deduplicates only the
 * final artifacts.
 */
internal data class TransferTarget(
    val attachment: Int, val slot: Int, val row: Int?, val key: String, val messageMillis: Long?
)

internal fun Snapshot.transferTargets(only: Set<Int>? = null): List<TransferTarget> = buildList {
    val seen = mutableSetOf<String>()
    for (attachment in media.indices) {
        if (only != null && attachment !in only) continue
        val slot = positions.getOrElse(attachment) { attachment }
        val linkedRows = occurrences[attachment].orEmpty()
        if (linkedRows.isNotEmpty()) {
            for (row in linkedRows) {
                val key = messageKey(messages[row])
                if (!seen.add("$attachment:$key")) continue
                add(TransferTarget(attachment, slot, row, key, messages[row].epochMillis))
            }
        } else {
            add(TransferTarget(attachment, slot, null, "", null))
        }
    }
}

internal data class ArchivalCarry(
    val archival: List<String>, val times: List<Long>, val origins: List<String>
)

/**
 * Extend the attachment-level archival arrays as pool slots are appended. Existing records are
 * never cleared. An appended slot that repeats already prepared bytes with the same compatible
 * decision copies that decision; a genuinely new slot starts unprepared.
 *
 * [appended] holds one entry per appended pool slot: the existing slot index whose bytes it
 * repeats, or null for new bytes.
 */
internal fun carryArchival(existing: Snapshot, appended: List<Int?>): ArchivalCarry {
    // Snapshot arrays are indexed by pool slot when `positions` is identity, but an opened
    // record may present a filtered, explicitly mapped slot order. Resolve through that mapping
    // instead of assuming array index == slot.
    val slots = if (existing.positions.size == existing.media.size) existing.positions
        else existing.media.indices.toList()
    fun <T> carried(values: List<T>, fallback: T): MutableList<T> =
        MutableList(existing.media.size) { values.getOrElse(it) { fallback } }
    val archival = carried(existing.archival, "")
    val times = carried(existing.archivalTimes, 0L)
    val origins = carried(existing.archivalOrigins, "")
    for (source in appended) {
        // A new slot repeating already prepared bytes keeps that verified decision; genuinely
        // new bytes start unprepared and are prepared by the next upload.
        val index = source?.let { slot -> slots.indexOf(slot).takeIf { it >= 0 } }
        archival += index?.let { archival[it] } ?: ""
        times += index?.let { times[it] } ?: 0L
        origins += index?.let { origins[it] } ?: ""
    }
    return ArchivalCarry(archival, times, origins)
}

/** Drop occurrence results whose message is no longer part of the merged transcript. */
internal fun pruneOccurrences(
    records: List<ArchivalOccurrence>, messages: List<ChatMessage>
): List<ArchivalOccurrence> {
    if (records.isEmpty()) return records
    val keys = messages.mapTo(HashSet()) { messageKey(it) }
    return records.filter { it.key.isEmpty() || it.key in keys }
}

/** A merge can prepend another occurrence ahead of the former first message. */
internal fun Snapshot.compatibleSlot(attachment: Int): Boolean {
    val origin = archivalOrigins.getOrNull(attachment)
    if (origin != TimestampOrigin.MESSAGE.name) return true
    val time = archivalTimes.getOrNull(attachment) ?: return true
    if (matchesSlotDecision(origin, time, messageFor(attachment)?.epochMillis)) return true
    return occurrence(attachment, null)?.let { it.verified && it.archival == archival.getOrNull(attachment) } == true
}
