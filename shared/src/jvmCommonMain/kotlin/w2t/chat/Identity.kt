package w2t.chat

import java.text.Normalizer
import java.util.Locale

/**
 * Independent evidence about whether two exports describe the same conversation.
 *
 * Every field is derived from the ordered alignment produced by [Transcript.merge], so a
 * generic repeated message cannot inflate the count: [uniqueBodies] and [longestRun] describe
 * how much of the overlap is distinct and contiguous. A name, a shared participant or a single
 * identical line is never enough to merge automatically.
 */
data class IdentityEvidence(
    val overlap: Int,
    val uniqueBodies: Int,
    val longestRun: Int,
    val attachmentMatches: Int,
    val attachmentConflict: Boolean,
    val sharedSenders: Int,
    val existingSize: Int,
    val incomingSize: Int
) {
    /**
     * Automatic merge requires ordered, distinct and repeated evidence. Tuning targets real
     * conversation continuity, not a confidence percentage.
     */
    val automatic: Boolean
        get() = !attachmentConflict && sharedSenders > 0 && (
            (attachmentMatches >= 2 && overlap >= 2 && uniqueBodies >= 1) ||
                (overlap >= 3 && uniqueBodies >= 2 && (attachmentMatches >= 1 || longestRun >= 3)) ||
                (overlap >= 4 && uniqueBodies >= 3) ||
                (overlap >= 6 && uniqueBodies >= 2)
            )
}

private fun body(message: ChatMessage): String =
    Normalizer.normalize(message.text.replace(Regex("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069\\ufeff]"), ""),
        Normalizer.Form.NFC).trim().lowercase(Locale.ROOT)

/** Compare an existing history with a staged export that already aligned. */
fun identityEvidence(
    previous: List<ChatMessage>, incoming: List<ChatMessage>, alignment: MergeResult
): IdentityEvidence {
    val bodies = HashSet<String>()
    var overlap = 0
    var run = 0
    var longest = 0
    var attachments = 0
    var conflict = false
    var lastPrevious = -2
    var lastIncoming = -2
    for (entry in alignment.entries) {
        val a = entry.previousIndex
        val b = entry.incomingIndex
        if (a == null || b == null) {
            run = 0
            continue
        }
        val old = previous[a]
        val new = incoming[b]
        overlap++
        bodies += (old.sender.orEmpty() + "\u0001" + body(old))
        if (old.attachment != null && new.attachment != null) {
            if (old.attachment.equals(new.attachment, ignoreCase = true)) attachments++ else conflict = true
        } else if (old.attachment != null || new.attachment != null) {
            attachments++
        }
        run = if (a == lastPrevious + 1 && b == lastIncoming + 1) run + 1 else 1
        if (run > longest) longest = run
        lastPrevious = a
        lastIncoming = b
    }
    val incomingSenders = incoming.mapNotNullTo(linkedSetOf()) { it.sender?.trim()?.takeIf(String::isNotEmpty) }
    val previousSenders = previous.mapNotNullTo(linkedSetOf()) { it.sender?.trim()?.takeIf(String::isNotEmpty) }
    return IdentityEvidence(
        overlap, bodies.size, longest, attachments, conflict,
        previousSenders.intersect(incomingSenders).size, previous.size, incoming.size
    )
}

/** Result of comparing an existing display title with a newer export's title. */
data class TitleDecision(val title: String, val aliases: List<String>)

private val exportNoise = setOf(
    "chat", "_chat", "whatsapp", "whatsapp chat", "whatsapp chat with", "imported chat", "untitled",
    "exported chat", "צ'אט", "צאט", "צ'אט whatsapp", "וואטסאפ"
)
private val extension = Regex("""(?i)\.(zip|txt)$""")
private val marks = Regex("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069\\ufeff]")

/** A title worth showing. A generic export filename is never an identity or a rename. */
fun meaningfulTitle(value: String): Boolean {
    val clean = Normalizer.normalize(marks.replace(value, ""), Normalizer.Form.NFC)
        .replace(extension, "").trim().replace(Regex("\\s+"), " ")
    return clean.length in 1..200 && clean.lowercase(Locale.ROOT) !in exportNoise
}

/**
 * Choose the display title for a confidently identified conversation.
 *
 * A newer export may rename the conversation; an older export must never revert a newer title.
 * When chronology cannot be established the existing title stays and the incoming title is
 * recorded as an alias only.
 */
fun chooseTitle(
    existing: String, incoming: String, existingLastEpoch: Long?, incomingLastEpoch: Long?,
    previousAliases: List<String> = emptyList()
): TitleDecision {
    val aliases = (previousAliases + listOf(existing) + listOf(incoming)).distinct()
    if (!meaningfulTitle(incoming) || incoming == existing) return TitleDecision(existing, aliases)
    // Only a strictly newer export may rename: an export that ends at the same message may
    // merely add older history and must not replace the current title.
    val newer = existingLastEpoch != null && incomingLastEpoch != null &&
        incomingLastEpoch > existingLastEpoch
    return if (newer) TitleDecision(incoming.trim(), aliases) else TitleDecision(existing, aliases)
}

/** Stored self-identity values. [Stored.cleared] records an explicit user reset. */
sealed interface StoredName {
    data class Value(val name: String) : StoredName
    data object Cleared : StoredName
    data object Absent : StoredName
}

/**
 * Resolve the "my name" preference for one conversation.
 *
 * `conversationId` is the primary key. A legacy title key is migrated only when exactly one
 * compatible conversation can claim it and the name exists in that conversation. Ambiguous or
 * unusable legacy values are never applied and never override an explicit reset.
 */
fun resolveSelfName(
    conversationId: String, stored: StoredName, legacy: String?, participants: Collection<String>,
    titleOwners: Collection<String>
): String? {
    val names = participants.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
    val current = when (stored) {
        is StoredName.Value -> stored.name.takeIf { it in names }
        StoredName.Cleared, StoredName.Absent -> null
    }
    if (stored is StoredName.Value || stored is StoredName.Cleared) return current
    val candidate = legacy?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (candidate !in names) return null
    if (titleOwners.toSet() != setOf(conversationId)) return null
    return candidate
}

/** True when a legacy title value may be claimed by exactly one existing conversation. */
fun legacyNameClaimable(conversationId: String, legacy: String?, participants: Collection<String>,
                        titleOwners: Collection<String>): Boolean {
    val candidate = legacy?.trim()?.takeIf(String::isNotEmpty) ?: return false
    if (candidate !in participants.map { it.trim() }) return false
    return titleOwners.toSet() == setOf(conversationId)
}
