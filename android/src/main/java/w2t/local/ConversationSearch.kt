package w2t.local

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import w2t.chat.ChatMessage
import w2t.chat.Transcript

internal data class SearchHit(val revision: String, val row: Int?, val excerpt: String?)
internal data class SearchResults(
    val hits: Map<String, SearchHit>, val incomplete: Boolean = false
)

/**
 * A session-local, byte-bounded cache of just the searchable fields. MessagePages
 * stores offsets in the open Snapshot, so reopening it for every edit would rewrite
 * all pages. Reuse open snapshots, otherwise stream once without creating page files.
 * Oversized histories still search to the end, without retaining an oversized index.
 */
internal class ConversationSearch(
    private val budget: Int = 8 * 1024 * 1024,
    private val onOpen: (File) -> Unit = {}
) {
    private data class Revision(
        val id: String, val hash: String, val title: String, val transcript: File,
        val zone: String, val dayFirst: Boolean, val size: Long, val modified: Long
    )
    private data class Packed(val rows: Int, val bytes: ByteArray)
    private val cache = LinkedHashMap<Revision, Packed>(16, 0.75f, true)
    private val lock = Mutex()
    private var epoch = 0L
    var retainedBytes = 0
        private set

    @Synchronized fun clear() {
        epoch++
        cache.clear()
        retainedBytes = 0
    }

    @Synchronized fun retain(ids: Set<String>) {
        val iterator = cache.keys.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.id !in ids) iterator.remove()
        }
        retainedBytes = cache.values.sumOf { it.bytes.size }
    }

    private fun revision(record: Record): Revision {
        val file = File(record.dir, record.meta.getString("transcript")).canonicalFile
        require(file.toPath().startsWith(record.dir.canonicalFile.toPath()) && file.isFile)
        require(file.length() in 1..MAX_SOURCE_BYTES)
        return Revision(record.conversationId, record.meta.getString("hash"), record.title,
            file, record.zone(), record.meta.getBoolean("dayFirst"), file.length(), file.lastModified())
    }

    @Synchronized private fun save(key: Revision, packed: Packed, version: Long) {
        if (epoch != version || packed.bytes.size > budget) return
        cache.keys.removeAll { it.id == key.id }
        retainedBytes = cache.values.sumOf { it.bytes.size }
        while (cache.isNotEmpty() && (retainedBytes + packed.bytes.size > budget || cache.size >= 512)) {
            retainedBytes -= cache.remove(cache.keys.first())!!.bytes.size
        }
        cache[key] = packed
        retainedBytes += packed.bytes.size
    }

    private fun matchingExcerpt(query: String, sender: String, text: String): String? {
        val position = text.indexOf(query, ignoreCase = true)
        if (position < 0 && !sender.contains(query, true)) return null
        val from = (position - 30).coerceAtLeast(0)
        val snippet = text.substring(from, minOf(text.length, from + 120)).replace('\n', ' ')
        return listOf(sender.take(50), if (from > 0) "…$snippet" else snippet)
            .filter(String::isNotBlank).joinToString(" · ")
    }

    private fun DataInputStream.field(): String {
        val size = readInt()
        require(size in 0..1024 * 1024)
        return ByteArray(size).also { readFully(it) }.decodeToString()
    }

    private suspend fun Packed.lookup(query: String, hash: String): SearchHit? {
        val context = currentCoroutineContext()
        DataInputStream(InflaterInputStream(bytes.inputStream()).buffered()).use { input ->
            repeat(rows) { row ->
                context.ensureActive()
                val found = matchingExcerpt(query, input.field(), input.field())
                if (found != null) return SearchHit(hash, row, found)
            }
        }
        return null
    }

    private suspend fun scan(
        key: Revision, version: Long, messages: Sequence<ChatMessage>, query: String?
    ): SearchHit? {
        val context = currentCoroutineContext()
        var hit: SearchHit? = null
        val output = ByteArrayOutputStream()
        val limit = minOf(4 * 1024 * 1024, budget)
        var store = limit > 0
        var rows = 0
        DataOutputStream(DeflaterOutputStream(output).buffered()).use { packed ->
            for (message in messages) {
                context.ensureActive()
                val sender = message.sender.orEmpty()
                if (query != null && hit == null) {
                    matchingExcerpt(query, sender, message.text)?.let { hit = SearchHit(key.hash, rows, it) }
                }
                if (store) {
                    for (field in listOf(sender, message.text)) {
                        val bytes = field.encodeToByteArray()
                        require(bytes.size <= 1024 * 1024)
                        packed.writeInt(bytes.size)
                        packed.write(bytes)
                    }
                    if (output.size() > limit) store = false
                } else if (hit != null || query == null) break
                rows++
            }
        }
        context.ensureActive()
        if (store && rows > 0 && output.size() <= limit) save(key, Packed(rows, output.toByteArray()), version)
        return hit
    }

    suspend fun remember(snapshot: Snapshot) {
        if (!snapshot.saved) return
        val version = synchronized(this) { epoch }
        lock.withLock {
            val file = snapshot.transcript.canonicalFile
            val key = Revision(snapshot.conversationId, snapshot.hash, snapshot.title, file,
                snapshot.zone, snapshot.dayFirst, file.length(), file.lastModified())
            if (synchronized(this) { epoch != version || key in cache }) return
            scan(key, version, snapshot.messages.asSequence(), null)
        }
    }

    suspend fun find(records: List<Record>, value: String): SearchResults {
        val needle = value.trim()
        if (needle.isEmpty()) return SearchResults(emptyMap())
        val context = currentCoroutineContext()
        val version = synchronized(this) { epoch }
        val hits = linkedMapOf<String, SearchHit>()
        var incomplete = false
        return lock.withLock {
            for (record in records) {
                context.ensureActive()
                if (version != synchronized(this) { epoch }) throw CancellationException()
                try {
                    val hash = record.meta.getString("hash")
                    if (record.title.contains(needle, true)) {
                        hits[record.conversationId] = SearchHit(hash, null, null)
                        continue
                    }
                    val key = revision(record)
                    val packed = synchronized(this) { cache[key] }
                    val found = if (packed != null) packed.lookup(needle, hash) else {
                        key.transcript.inputStream().use { stream ->
                            onOpen(key.transcript)
                            val reader = stream.reader(Charsets.UTF_8).buffered()
                            val lines = reader.lineSequence().onEach { context.ensureActive() }
                            scan(key, version, Transcript.stream(lines, key.zone, key.dayFirst), needle)
                        }
                    }
                    if (found != null) hits[key.id] = found
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    incomplete = true
                }
            }
            if (version != synchronized(this) { epoch }) throw CancellationException()
            SearchResults(hits, incomplete)
        }
    }
}
