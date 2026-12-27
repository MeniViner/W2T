package w2t.local

import android.content.Context
import androidx.compose.runtime.*
import org.json.JSONArray
import w2t.chat.MediaKind
import w2t.chat.mediaKind

internal enum class ChatFolder { HOME, ARCHIVED, LOCKED }

internal enum class SearchKind {
    PHOTOS, VIDEOS, SOUND, DOCUMENTS;

    fun matches(record: Record): Boolean {
        val paths = record.meta.optJSONArray("paths") ?: return false
        return (0 until paths.length()).any {
            when (mediaKind(paths.optString(it))) {
                MediaKind.PHOTO, MediaKind.GIF, MediaKind.STICKER -> this == PHOTOS
                MediaKind.VIDEO -> this == VIDEOS
                MediaKind.AUDIO, MediaKind.VOICE -> this == SOUND
                else -> this == DOCUMENTS
            }
        }
    }
}

// Opaque conversation IDs only. Never persist authentication, queries, titles or snippets.
internal class ChatFolders(context: Context) {
    private val prefs = context.getSharedPreferences("chat-folders", Context.MODE_PRIVATE)
    private fun ids(key: String) = prefs.getStringSet(key, emptySet()).orEmpty().toSet()
    var locked by mutableStateOf(ids("locked"))
        private set
    var archived by mutableStateOf(ids("archived"))
        private set
    var starred by mutableStateOf(ids("starred"))
        private set
    var recent by mutableStateOf(runCatching {
        val array = JSONArray(prefs.getString("recent", "[]")!!)
        List(array.length()) { array.getString(it) }
    }.getOrDefault(emptyList()))
        private set
    var folder by mutableStateOf(ChatFolder.HOME)
        private set
    var favorites by mutableStateOf(false)
    var kind by mutableStateOf<SearchKind?>(null)

    fun enter(target: ChatFolder) {
        folder = target
        favorites = false
        kind = null
    }

    fun accessible(id: String) = id !in locked || folder == ChatFolder.LOCKED
    fun includes(id: String) = when (folder) {
        ChatFolder.HOME -> id !in locked && id !in archived
        ChatFolder.ARCHIVED -> id !in locked && id in archived
        ChatFolder.LOCKED -> id in locked
    }

    private fun toggle(key: String, set: Set<String>, id: String): Set<String> {
        val next = if (id in set) set - id else set + id
        prefs.edit().putStringSet(key, next).apply()
        return next
    }

    fun archive(id: String) { archived = toggle("archived", archived, id) }
    fun star(id: String) { starred = toggle("starred", starred, id) }
    fun changeLock(id: String) {
        locked = toggle("locked", locked, id)
        if (id in locked) saveRecent(recent - id)
    }

    private fun saveRecent(value: List<String>) {
        recent = value
        prefs.edit().putString("recent", JSONArray(value).toString()).apply()
    }

    fun rememberHit(id: String) {
        if (id !in locked) saveRecent((listOf(id) + (recent - id)).take(12))
    }
    fun clearRecent() = saveRecent(emptyList())
}
