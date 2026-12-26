package w2t.firebase

import android.app.Activity
import com.drdisagree.teledrive.core.telegram.TelegramUser
import w2t.archive.digestArchiveBytes

internal const val GOOGLE_OWNER = "google-active"
internal fun ownerKey(uid: String) = digestArchiveBytes("w2t-user:$uid".toByteArray())

/** Display hints are never used to authenticate a Telegram account. */
internal data class TelegramHint(val scope: String, val name: String, val handle: String, val last4: String) {
    fun caption(): String = listOf(name, handle.takeIf { it.isNotEmpty() }?.let { "@$it" }
        ?: last4.takeIf { it.length == 4 }?.let { "••••$it" }).filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
    companion object {
        fun from(scope: String, user: TelegramUser) = TelegramHint(scope,
            listOf(user.firstName, user.lastName).joinToString(" ").trim().take(120),
            user.username.orEmpty().removePrefix("@").take(64),
            user.phoneNumber.filter { it in '0'..'9' }.takeIf { user.username.isNullOrBlank() && it.length > 4 }
                ?.takeLast(4).orEmpty())
    }
}
internal interface GoogleStore : TextBackend {
    val owner: String
    val email: String
    fun active(): Boolean
    suspend fun previousTelegram(): TelegramHint?
    suspend fun bindTelegram(hint: TelegramHint)
    suspend fun readerNames(): Map<String, String>
    suspend fun saveName(id: String, previous: String?, value: String): Boolean
    suspend fun settings(): String?
    suspend fun saveSettings(previous: String?, json: String): Boolean
}
internal class GoogleAccountUnavailable : Exception()

internal interface GoogleProvider {
    fun signedIn(): GoogleStore?
    suspend fun login(activity: Activity): GoogleStore
    suspend fun logout()
}
