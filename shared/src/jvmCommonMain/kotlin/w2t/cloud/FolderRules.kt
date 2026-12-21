package w2t.cloud

import java.net.URI
import java.text.Normalizer
import java.util.Locale

/** Snapshot the caller must refresh before each file, including after a pause or reconnect. */
data class FolderConditions(
    val account: Long?,
    val driveId: Long?,
    val grantedUri: String?,
    val wifi: Boolean,
    val charging: Boolean,
    val metered: Boolean,
    val nowMillis: Long,
    val lastRunMillis: Long? = null
)

data class FolderRules(
    val treeUri: String,
    val account: Long,
    val driveId: Long,
    val enabled: Boolean = false,
    val intervalMinutes: Int = 0,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val allowMetered: Boolean = false,
    val includeHidden: Boolean = false,
    val maxBytes: Long = Long.MAX_VALUE,
    val exclusions: Set<String> = emptySet()
) {
    /** Zero means manual only. A manual start skips only the time check. */
    fun ready(state: FolderConditions, manual: Boolean): Boolean {
        if (!enabled || account <= 0L || driveId == 0L || account != state.account ||
            driveId != state.driveId || treeUri != state.grantedUri || !safeTree(treeUri)) return false
        if ((wifiOnly && !state.wifi) || (chargingOnly && !state.charging) ||
            (!allowMetered && state.metered) || maxBytes < 0L) return false
        if (manual) return true
        if (intervalMinutes < 15 || state.nowMillis < 0L) return false
        val last = state.lastRunMillis ?: return true
        return last >= 0L && state.nowMillis >= last && state.nowMillis - last >= intervalMinutes * 60_000L
    }

    /** Use provider display names beneath the verified tree. Independently reject protected IDs. */
    fun includes(relativePath: String, bytes: Long, protectedPath: Boolean = false): Boolean {
        if (!enabled || protectedPath || bytes !in 0L..maxBytes || !safeTree(treeUri)) return false
        val name = normalize(relativePath)
        if (!safePath(name)) return false
        val parts = name.split('/')
        if (!includeHidden && parts.any { it.startsWith('.') }) return false
        if (parts.last().endsWith(".w2t") || parts.last().startsWith("whatsapp chat") ||
            parts.last().startsWith("שיחת whatsapp") || parts.last() == "_chat.txt") return false
        return exclusions.none { raw ->
            val pattern = normalize(raw.trim().trimEnd('/'))
            if (pattern.isEmpty() || pattern.length > 256) return@none true
            // Match a bare pattern against any segment, and a path against the root and all parents.
            if ('/' !in pattern) parts.any { glob(pattern, it) }
            else matchesPath(pattern.split('/'), parts)
        }
    }

    private fun normalize(value: String) =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun safeTree(value: String) = runCatching {
        val uri = URI(value)
        val root = uri.path.removePrefix("/tree/")
        uri.scheme == "content" && !uri.authority.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && uri.rawPath.matches(Regex("/tree/[^/]+")) &&
            !uri.authority.startsWith("com.menis10tec.w2t") &&
            safePath(normalize(root.substringAfter(':')))
    }.getOrDefault(false)

    private fun safePath(path: String): Boolean {
        if (path.length !in 1..4096 || path.any { it.isISOControl() || it in "\\:%" }) return false
        val parts = path.split('/')
        return parts.size <= 128 && parts.all { part ->
            part.isNotBlank() && part == part.trim() && part !in RESERVED && !part.startsWith("w2t-")
        }
    }

    /** Linear-space wildcard matching, no caller-supplied regular expressions. */
    private fun glob(pattern: String, name: String): Boolean {
        var p = 0
        var n = 0
        var star = -1
        var retry = 0
        while (n < name.length) {
            when {
                p < pattern.length && pattern[p] == '*' -> {
                    star = p++
                    retry = n
                }
                p < pattern.length && (pattern[p] == '?' || pattern[p] == name[n]) -> { p++; n++ }
                star >= 0 -> { p = star + 1; n = ++retry }
                else -> return false
            }
        }
        return pattern.substring(p).all { it == '*' }
    }

    private fun matchesPath(pattern: List<String>, parts: List<String>): Boolean {
        var previous = BooleanArray(parts.size + 1).apply { this[0] = true }
        for (piece in pattern) {
            val next = BooleanArray(parts.size + 1)
            if (piece == "**") {
                next[0] = previous[0]
                for (i in parts.indices) next[i+1] = previous[i+1] || next[i]
            } else {
                for (i in parts.indices) next[i+1] = previous[i] && glob(piece, parts[i])
            }
            previous = next
        }
        return previous.any { it }
    }

    private companion object {
        val RESERVED = setOf(".", "..", "w2t", "chatstamp", "whatsapp", "com.whatsapp",
            "com.whatsapp.w4b", "android", "tdlib", "drive-stage")
    }
}
