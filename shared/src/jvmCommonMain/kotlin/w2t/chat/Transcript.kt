package w2t.chat

import java.text.Normalizer
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId

/** W2T port of ChatStamp ad5ad651 chatParser.ts and whatsappDate.ts.
 * [time] retains source precision. Null epoch means no unique, valid instant.
 */
data class ChatMessage(
    val sender: String?,
    val text: String,
    val time: String,
    val epochMillis: Long?,
    val attachment: String?
)

/** One merged occurrence. [fromIncoming] selects the source block whose raw lines are kept. */
data class MergedEntry(
    val message: ChatMessage,
    val previousIndex: Int?,
    val incomingIndex: Int?,
    val fromIncoming: Boolean
)

/** Result of aligning two exports of one conversation. Existing-only entries are never dropped. */
data class MergeResult(
    val entries: List<MergedEntry>,
    val overlap: Int,
    val incomingOnly: Int,
    val previousOnly: Int,
    val attachmentFills: Int
)

/** Keys are occurrence indexes, not message contents. Values are caller-supplied path indexes. */
data class Links(
    val linked: Map<Int, Int>,
    val ambiguous: Set<Int>,
    val missing: Set<Int>,
    val unlinked: Set<Int>,
    val excluded: Set<Int>,
    val unsupported: Set<Int>
)

object Transcript {
    private val marks = Regex("[\u200e\u200f\u202a-\u202e\u2066-\u2069\ufeff]")
    private val header = Regex(
        """(\[?)((\d{4}[./-]\d{1,2}[./-]\d{1,2}|\d{1,2}[./-]\d{1,2}[./-](?:\d{4}|\d{2})),?\s*(\d{1,2})[:.](\d{2})(?:[:.](\d{2}))?(?:\s*([AP])\.?\s*M\.?)?)\s*(\]\s*-?|-)(.*)""",
        RegexOption.IGNORE_CASE
    )
    private val ios = Regex("""<attached:\s*([^>]+)>""", RegexOption.IGNORE_CASE)
    private val android = Regex("""\s\((?:file attached|הקובץ מצורף|מצורף קובץ)\)$""", RegexOption.IGNORE_CASE)
    private val noticeException = Regex(
        """(?:<Media omitted>|<המדיה לא נכללה>|מדיה לא נכללה|(?:image|video|audio|sticker|GIF|document|Contact card) omitted|(?:This message was deleted|You deleted this message)\.?)""",
        RegexOption.IGNORE_CASE
    )
    private fun clean(value: String) = marks.replace(value, "").replace('\u202f', ' ').replace('\u00a0', ' ')
    private fun key(path: String) = Normalizer.normalize(clean(path).trim().replace('\\','/'), Normalizer.Form.NFC).lowercase()
    private fun reference(body: String): String? {
        val line = body.trim()
        val name = ios.matchEntire(line)?.groupValues?.get(1)
            ?: android.find(line)?.let { line.substring(0, it.range.first) }
            ?: return null
        return name.trim().takeIf { path ->
            path.none { it.isISOControl() } && path.split('/', '\\').none { it.isEmpty() || it == "." || it == ".." }
        }
    }

    private fun instant(fields: List<String>, zone: ZoneId, dayFirst: Boolean): Long? {
        val parts = fields[3].split('.', '/', '-')
        val yearFirst = parts[0].length == 4
        val year = if (yearFirst) parts[0].toInt() else parts[2].toInt().let {
            if (parts[2].length == 4) it else it + if (it >= 70) 1900 else 2000
        }
        val month = parts[if (yearFirst || dayFirst) 1 else 0].toInt()
        val day = parts[if (yearFirst) 2 else if (dayFirst) 0 else 1].toInt()
        var hour = fields[4].toInt()
        if (fields[7].isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (fields[7].equals("P", true)) 12 else 0
        }
        return try {
            val wall = LocalDateTime.of(year, month, day, hour, fields[5].toInt(), fields[6].toIntOrNull() ?: 0)
            zone.rules.getValidOffsets(wall).singleOrNull()?.let { wall.toInstant(it).toEpochMilli() }
        } catch (_: DateTimeException) { null }
    }

    fun parse(text: String, zoneId: String, dayFirst: Boolean): List<ChatMessage> =
        stream(text.lineSequence(), zoneId, dayFirst).toList()

    /** The caller retains ownership of the reader and enforces the transcript byte limit. */
    fun stream(lines: Sequence<String>, zoneId: String, dayFirst: Boolean): Sequence<ChatMessage> = sequence {
        val zone = ZoneId.of(zoneId)
        var fields: List<String>? = null
        var notice = false
        val body = StringBuilder()
        fun finish(f: List<String>): ChatMessage {
            val full = body.toString().trimEnd('\n')
            val first = full.substringBefore('\n')
            val split = when {
                first.startsWith("<attached:", true) -> -1
                first.contains("<attached:", true) -> first.substringBefore('<').trimEnd().lastIndexOf(':')
                android.containsMatchIn(first) -> first.lastIndexOf(": ").takeIf { it > 0 } ?: first.indexOf(':')
                else -> first.indexOf(':')
            }
            val candidate = if (split > 0) first.substring(split + 1).trim() else ""
            val system = split <= 0 || (notice && reference(candidate) == null && !noticeException.matches(candidate))
            val sender = if (system) null else first.substring(0, split).trim().ifEmpty { null }
            val content = if (sender == null) full else full.substring(split + 1).trimStart(' ', '\t')
            val attachment = if (sender == null) null else content.lineSequence().mapNotNull(::reference).distinct().singleOrNull()
            return ChatMessage(sender, content, f[2], instant(f, zone, dayFirst), attachment)
        }
        for (raw in lines) {
            val normalized = clean(raw)
            val f = header.matchEntire(normalized.trimStart())?.groupValues
            if (f == null || f[1].isNotEmpty() != f[8].startsWith(']')) {
                if (fields != null) body.append('\n').append(normalized)
                continue
            }
            fields?.let { yield(finish(it)) }
            fields = f
            notice = f[1].isNotEmpty() && raw.contains(": \u200e")
            body.clear().append(f[9].trimStart())
        }
        fields?.let { yield(finish(it)) }
    }

    fun match(messages: List<ChatMessage>, paths: List<String>, skipped: List<String> = emptyList()): Links {
        val index = mutableMapOf<String, MutableList<Int>>()
        val mentioned = mutableSetOf<String>()
        fun keys(path: String) = key(path).let { setOf(it, it.substringAfterLast('/')) }
        paths.forEachIndexed { i, p -> keys(p).forEach { index.getOrPut(it) { mutableListOf() }.add(i) } }
        val omitted = skipped.flatMap(::keys).toSet()
        val linked = mutableMapOf<Int,Int>()
        val missing = mutableSetOf<Int>()
        val ambiguous = mutableSetOf<Int>()
        val excluded = mutableSetOf<Int>()
        val unsupported = mutableSetOf<Int>()
        val unlinked = paths.indices.toMutableSet()
        messages.forEachIndexed { i, message ->
            val names = when {
                message.sender == null -> emptyList()
                message.attachment != null -> listOf(key(message.attachment))
                else -> message.text.lineSequence().mapNotNull(::reference).map(::key).distinct().toList()
            }
            if (names.isEmpty()) return@forEachIndexed
            names.forEach { name -> if (mentioned.add(name)) index[name]?.forEach { id -> unlinked.remove(id) } }
            val name = names.first()
            val ids = index[name].orEmpty()
            when {
                names.size > 1 || ids.size > 1 || (ids.isNotEmpty() && name in omitted) -> ambiguous.add(i)
                mediaKind(name) == MediaKind.UNKNOWN -> unsupported.add(i)
                name in omitted -> excluded.add(i)
                ids.isEmpty() -> missing.add(i)
                else -> linked[i] = ids.single()
            }
        }
        return Links(linked, ambiguous, missing, unlinked, excluded, unsupported)
    }

    /** Only call after the user has confirmed the conversation identity.
     * A null result requires review. Missing history is never a deletion.
     */
    fun newTail(previous: List<ChatMessage>, incoming: List<ChatMessage>): List<ChatMessage>? {
        if (previous.isEmpty()) return incoming
        if (previous == incoming) return emptyList()
        if (incoming.isEmpty()) return null
        // KMP prefix function keeps repeated-message scans linear.
        val prefix = IntArray(incoming.size)
        fun advance(at: Int, row: ChatMessage): Int {
            var n = at
            while (n > 0 && (n == incoming.size || row != incoming[n])) n = prefix[n-1]
            return if (row == incoming[n]) n + 1 else n
        }
        for (i in 1 until incoming.size) prefix[i] = advance(prefix[i-1], incoming[i])
        val overlap = previous.fold(0, ::advance)
        if (overlap < 3 || prefix[overlap-1] != 0) return null
        var n = 0
        for (i in 0 until previous.lastIndex) {
            n = advance(n, previous[i])
            if (n == overlap) return null
        }
        return incoming.drop(overlap)
    }

    private fun alignmentText(message: ChatMessage): String = message.text.lineSequence()
        .map { clean(it).trimEnd() }
        .filter { line -> reference(line) == null && !noticeException.matches(line.trim()) }
        .joinToString("\n").trim('\n')

    private fun alignmentKey(message: ChatMessage): List<Any?> = listOf(
        message.sender?.let { clean(it).trim() },
        clean(message.time).trim(),
        alignmentText(message)
    )

    /**
     * Align an existing sequence with an incoming export of the same conversation.
     * Returns null when the placement of any span is ambiguous; the caller must ask the user
     * instead of guessing. Source order is preserved (never sorted), identical consecutive
     * messages keep their multiplicity, existing-only messages are retained, and a pair that
     * differs only by attachment coverage is filled from the side that carries the file.
     */
    fun merge(previous: List<ChatMessage>, incoming: List<ChatMessage>): MergeResult? {
        if (previous.isEmpty()) return MergeResult(
            incoming.mapIndexed { i, m -> MergedEntry(m, null, i, true) }, 0, incoming.size, 0, 0)
        if (incoming.isEmpty()) return MergeResult(
            previous.mapIndexed { i, m -> MergedEntry(m, i, null, false) }, 0, 0, previous.size, 0)
        val a = previous.map(::alignmentKey)
        val b = incoming.map(::alignmentKey)
        val pairs = align(a, b, 0, a.size, 0, b.size, 0) ?: return null
        var overlap = 0
        var incomingOnly = 0
        var previousOnly = 0
        var fills = 0
        val entries = ArrayList<MergedEntry>(pairs.size)
        for ((i, j) in pairs) {
            when {
                i != null && j != null -> {
                    val old = previous[i]
                    val new = incoming[j]
                    val oldAttachment = old.attachment?.let(::key)
                    val newAttachment = new.attachment?.let(::key)
                    if (oldAttachment != null && newAttachment != null && oldAttachment != newAttachment) return null
                    if ((old.attachment == null) != (new.attachment == null)) fills++
                    val fromIncoming = new.attachment != null || old.attachment == null
                    entries += MergedEntry(if (fromIncoming) new else old, i, j, fromIncoming)
                    overlap++
                }
                i != null -> { entries += MergedEntry(previous[i], i, null, false); previousOnly++ }
                else -> { entries += MergedEntry(incoming[j!!], null, j, true); incomingOnly++ }
            }
        }
        return MergeResult(entries, overlap, incomingOnly, previousOnly, fills)
    }

    private fun align(
        a: List<List<Any?>>, b: List<List<Any?>>,
        aLo: Int, aHi: Int, bLo: Int, bHi: Int, depth: Int
    ): List<Pair<Int?, Int?>>? {
        if (depth > 512) return null
        var prefix = 0
        while (aLo + prefix < aHi && bLo + prefix < bHi && a[aLo + prefix] == b[bLo + prefix]) prefix++
        var suffix = 0
        while (suffix < aHi - aLo - prefix && suffix < bHi - bLo - prefix &&
            a[aHi - 1 - suffix] == b[bHi - 1 - suffix]) suffix++
        val aMidLo = aLo + prefix
        val aMidHi = aHi - suffix
        val bMidLo = bLo + prefix
        val bMidHi = bHi - suffix
        val head = List(prefix) { (aLo + it) to (bLo + it) }
        val tail = List(suffix) { (aMidHi + it) to (bMidHi + it) }
        if (aMidLo == aMidHi && bMidLo == bMidHi) return head + tail
        if (aMidLo == aMidHi) return head + List(bMidHi - bMidLo) { null to (bMidLo + it) } + tail
        if (bMidLo == bMidHi) return head + List(aMidHi - aMidLo) { (aMidLo + it) to null } + tail
        // Both middles remain: only a unique longest common run can anchor the merge.
        val positions = HashMap<List<Any?>, MutableList<Int>>()
        for (j in bMidLo until bMidHi) positions.getOrPut(b[j]) { mutableListOf() }.add(j)
        var best = 0
        var bestPair: Pair<Int, Int>? = null
        var steps = 0L
        for (i in aMidLo until aMidHi) {
            for (j in positions[a[i]].orEmpty()) {
                var length = 0
                while (i + length < aMidHi && j + length < bMidHi && a[i + length] == b[j + length]) {
                    length++
                    if (++steps > 20_000_000L) return null
                }
                if (length > best) { best = length; bestPair = i to j }
                else if (length == best && length > 0 && bestPair != (i to j)) return null
            }
        }
        val (runA, runB) = bestPair ?: return null
        val left = align(a, b, aMidLo, runA, bMidLo, runB, depth + 1) ?: return null
        val right = align(a, b, runA + best, aMidHi, runB + best, bMidHi, depth + 1) ?: return null
        val run = List(best) { (runA + it) to (runB + it) }
        return head + left + run + right + tail
    }

    /**
     * Split raw transcript text into one block of lines per parsed message, mirroring the
     * header and bracket-consistency rules of [stream]. Lines before the first header are
     * dropped, exactly as the parser drops them.
     */
    fun messageBlocks(text: String): List<List<String>> {
        // String.lineSequence keeps the final newline as an empty element; a block reader over a
        // file does not see it. Drop exactly that marker before reading, never a blank line.
        val lines = text.lineSequence().toList().let { if (it.lastOrNull() == "") it.dropLast(1) else it }
        val reader = BlockReader(lines.iterator())
        val blocks = mutableListOf<List<String>>()
        while (true) blocks += reader.next() ?: break
        return blocks
    }

    /**
     * Forward-only block reader for merge output. Alignment entries are ordered, so both source
     * transcripts can be streamed in one pass instead of being held in memory as full text.
     * [blocks] counts the blocks already returned.
     */
    class BlockReader(private val lines: Iterator<String>) {
        private var buffer: MutableList<String>? = null
        private var carry: String? = null
        var blocks: Int = 0
            private set

        fun next(): List<String>? {
            while (true) {
                val raw = carry ?: if (lines.hasNext()) lines.next() else null
                carry = null
                if (raw == null) return buffer?.also { buffer = null; blocks++ }
                val normalized = clean(raw)
                val f = header.matchEntire(normalized.trimStart())?.groupValues
                if (f != null && (f[1].isNotEmpty() == f[8].startsWith(']'))) {
                    val current = buffer
                    if (current == null) buffer = mutableListOf(raw)
                    else {
                        carry = raw
                        buffer = null
                        blocks++
                        return current
                    }
                } else buffer?.add(raw)
            }
        }
    }
}
