package w2t.local

import java.net.IDN
import java.net.URI
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import w2t.chat.ChatMessage

internal data class MessageLink(val url: String, val start: Int) {
    val endExclusive get() = start + url.length
}

private val webAddress = Regex(
    """(?i)(?<![a-z0-9_])https?://[^\s<>"\p{Cc}\p{Cf}“”«»]+"""
)
private val punctuation = ".,;:!?…'׳״،؛؟"
private val pairs = mapOf(')' to '(', ']' to '[', '}' to '{')

private fun String.trimSentence(): String {
    var end = length
    val excess = pairs.mapValues { (close, open) -> count { it == close } - count { it == open } }.toMutableMap()
    while (end > 0) {
        val c = this[end - 1]
        when {
            c in punctuation -> end--
            excess.getOrDefault(c, 0) > 0 -> { excess[c] = excess.getValue(c) - 1; end-- }
            else -> break
        }
    }
    return substring(0, end)
}

internal fun validWebAddress(url: String): Boolean = runCatching {
    if (url.length !in 8..16_384 || url.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        return false
    val uri = URI(url)
    if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return false
    val authority = uri.rawAuthority ?: return false
    if ('@' in authority || '%' in authority || authority.endsWith(':')) return false
    val parsed = if (uri.host != null) uri else {
        val domain = authority.substringBefore(':')
        val ascii = IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)
        URI("https://" + ascii + authority.removePrefix(domain))
    }
    parsed.host != null && (parsed.port == -1 || parsed.port in 1..65535)
}.getOrDefault(false)

internal fun messageLinks(text: String): List<MessageLink> = webAddress.findAll(text).mapNotNull {
    val url = it.value.trimSentence()
    if (validWebAddress(url)) MessageLink(url, it.range.first) else null
}.toList()

internal data class LinkOccurrence(val row: Int, val url: String, val sender: String?, val time: Long?)

internal suspend fun indexLinks(messages: List<ChatMessage>): List<LinkOccurrence> {
    val context = currentCoroutineContext()
    return buildList {
        for (row in messages.indices.reversed()) {
            context.ensureActive()
            val message = messages[row]
            for (link in messageLinks(message.text)) {
                add(LinkOccurrence(row, link.url, message.sender, message.epochMillis))
            }
        }
    }
}
