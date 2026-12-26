package w2t.cloud

import android.content.SharedPreferences
import com.drdisagree.teledrive.core.telegram.TelegramException
import w2t.drive.ReadbackUnavailable
import w2t.local.Library

private const val MAX_ATTEMPTS = 8

/** RC2 stopped permanently on the very first cache hit. Only revive that specific
 * condition. A missing key, deliberate removal or exhausted budget still needs action. */
internal fun needsReadbackRetry(state: Map<String, *>, entry: String) =
    state["limited/$entry"] == true && state["retry-at/$entry"] == Long.MAX_VALUE &&
        (state["retry-count/$entry"] as? Int ?: 0) < MAX_ATTEMPTS

/** Apply completion under the same lock as import and Trash. A newer version owns
 * its own deadlines. The account-wide rate limit is independent of any one item. */
internal class ArchiveAttempt(
    private val prefs: SharedPreferences,
    private val scope: String,
    private val entry: String,
    private val version: String? = prefs.getString("attempt-version/$entry", null),
    private val current: () -> Boolean
) {
    fun valid() = current() && prefs.getString("binding", null) == scope &&
        entry.startsWith("pending/$scope/") && prefs.contains(entry) &&
        prefs.getString("attempt-version/$entry", null) == version

    fun incomplete(result: ArchivalSyncResult?, now: Long) = Library.withQueueLock {
        if (!valid()) return@withQueueLock
        when {
            result == null -> check(prefs.edit().remove(entry).remove("secure/$entry")
                .remove("attempt-version/$entry").remove("retry-at/$entry")
                .remove("retry-count/$entry").remove("limited/$entry").commit())
            !result.keepPending || !result.recoverableFailure -> stop()
            else -> retry(now, false)
        }
    }

    fun failed(error: Exception, now: Long) = Library.withQueueLock {
        if (!current() || prefs.getString("binding", null) != scope) return@withQueueLock
        val until = when (error) {
            is WritePaused -> error.until
            is TelegramException -> (error.retryAfterSeconds ?: if (error.isRateLimit) 60 else null)
                ?.let { now + it * 1000L }
            else -> null
        }
        if (until != null && until > now) {
            val key = "server-until/$scope"
            check(prefs.edit().putLong(key, maxOf(until, prefs.getLong(key, 0L))).commit())
            return@withQueueLock
        }
        if (!valid()) return@withQueueLock
        if (error is WritePaused && error.until == null || error is MediaPasswordRequired) stop()
        else retry(now, error is ReadbackUnavailable)
    }

    private fun stop() {
        check(prefs.edit().putLong("retry-at/$entry", Long.MAX_VALUE).remove("limited/$entry").commit())
    }

    private fun retry(now: Long, limited: Boolean) {
        val attempts = prefs.getInt("retry-count/$entry", 0).coerceIn(0, MAX_ATTEMPTS - 1) + 1
        val next = if (attempts >= MAX_ATTEMPTS) Long.MAX_VALUE
            else now + (15_000L shl attempts).coerceAtMost(3_600_000L)
        check(prefs.edit().putInt("retry-count/$entry", attempts).putBoolean("limited/$entry", limited)
            .putLong("retry-at/$entry", maxOf(next, prefs.getLong("retry-at/$entry", 0))).commit())
    }
}
