package com.drdisagree.teledrive.core.telegram

import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal const val PHOTO_BYTES = 192 * 1024
internal const val CONTACT_LIMIT = 6

internal fun normalizedContact(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFC)
        .replace(Regex("[\u200e\u200f\u202a-\u202e\u2066-\u2069]"), "")
        .trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT).let {
            if (it.matches(Regex("""\+?[0-9() -]+""")) && it.count(Char::isDigit) >= 8)
                it.filter(Char::isDigit) else it
        }

/** The transcript carries sender labels only. Do not guess which member represents a group. */
internal fun contactQuery(title: String, participants: Collection<String>): String? {
    val name = normalizedContact(title)
    if (name.length !in 1..128 || name.any(Char::isISOControl) || participants.size !in 1..2) return null
    return name.takeIf { participants.any { normalizedContact(it) == name } }
}

internal class ContactPhoto(val name: String, val identity: String, val bytes: ByteArray)

/** No write operation, arbitrary user search, file ID or TDLib request crosses this boundary. */
internal interface ContactDirectory {
    suspend fun search(query: String): List<Long>
    suspend fun contact(id: Long): Contact?
}

internal class Contact(
    val name: String, val username: String?, val phone: String, val thumbnail: suspend () -> ByteArray?
)

internal sealed interface PhotoResult {
    class Options(val photos: List<ContactPhoto>) : PhotoResult
    data object NoMatch : PhotoResult
    data object NoPhoto : PhotoResult
    data object Unavailable : PhotoResult
    data object Wait : PhotoResult
}

internal class PhotoLookup(
    private val owner: Long,
    private val active: () -> Boolean,
    private val contacts: ContactDirectory
) {
    private suspend fun checkSession() {
        currentCoroutineContext().ensureActive()
        check(active())
    }

    suspend fun find(query: String): PhotoResult {
        require(query.length in 1..128 && query == normalizedContact(query))
        return withTimeoutOrNull(15_000) {
            checkSession()
            val ids = contacts.search(query).take(CONTACT_LIMIT).distinct()
            checkSession()
            val results = mutableListOf<ContactPhoto>()
            var matched = false
            for (id in ids) {
                if (id <= 0 || id == owner) continue
                checkSession()
                val contact = contacts.contact(id)
                checkSession()
                if (contact == null) continue
                val number = normalizedContact(contact.phone)
                if (normalizedContact(contact.name) != query &&
                    !(query.length >= 8 && query.all(Char::isDigit) && query == number)) continue
                matched = true
                checkSession()
                val bytes = contact.thumbnail()
                checkSession()
                if (bytes == null || bytes.size !in 1..PHOTO_BYTES) continue
                val identity = contact.username?.takeIf { it.isNotBlank() }?.let { "@$it" }
                    ?: number.takeIf { it.length >= 4 }?.let { "•••" + it.takeLast(4) }
                    ?: "#$id"
                results += ContactPhoto(contact.name, identity, bytes)
                if (results.size == 3) break
            }
            checkSession()
            when {
                results.isNotEmpty() -> PhotoResult.Options(results)
                matched -> PhotoResult.NoPhoto
                else -> PhotoResult.NoMatch
            }
        } ?: PhotoResult.Unavailable
    }
}

/** TDLib keeps DownloadFile results even when the chooser is cancelled. Only release a
 * new, private local download. A pre-existing file, partial download or other reader owns its copy. */
internal suspend fun <T> withPhotoPreview(
    temporary: Boolean, stillExclusive: () -> Boolean, discardLocal: suspend () -> Unit, read: suspend () -> T
): T = try {
    read()
} finally {
    if (temporary && stillExclusive()) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            withTimeoutOrNull(2_000) {
                if (stillExclusive()) discardLocal()
            }
        }
    }
}
