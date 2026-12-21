package w2t.drive

import com.drdisagree.teledrive.domain.repository.OfflineStorage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class Node(
    val name: String,
    val parent: String?,
    val id: String = UUID.randomUUID().toString(),
    val blob: String? = null,
    val bytes: Long = 0L,
    val created: Long = System.currentTimeMillis(),
    val modified: Long = created,
    val favorite: Boolean = false,
    val trashed: Long? = null,
    val hidden: Boolean = false,
    val archived: Boolean = false,
    val pinned: Boolean = false,
    val icon: String? = null
)

internal data class DriveInput(val name: String, val size: Long?, val open: () -> InputStream)

private fun valid(raw: String): String {
    val name = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
    require(name.isNotBlank() && name !in setOf(".", "..") && name.toByteArray().size <= 255)
    require(name.none { it == '/' || it == '\\' || it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' })
    return name
}

private fun fresh(name: String, used: MutableSet<String>): String {
    val clean = valid(name)
    val dot = clean.lastIndexOf('.').takeIf { it > 0 } ?: clean.length
    var candidate = clean
    var i = 1
    while (!used.add(candidate.lowercase())) {
        candidate = valid(clean.take(dot) + " (${++i})" + clean.substring(dot))
    }
    return candidate
}

/** Start at the live root. A trashed folder hides its descendants without changing their records. */
internal fun available(items: List<Node>): List<Node> {
    val children = items.filter { it.trashed == null }.groupBy { it.parent }
    val active = children[null].orEmpty().toMutableList()
    var cursor = 0
    while (cursor < active.size) {
        val next = active[cursor++]
        if (next.blob == null) active.addAll(children[next.id].orEmpty())
        check(active.size <= items.size)
    }
    return active
}

/** Inheritance is evaluated over a parent-first snapshot, never written into descendants. */
internal fun withInheritedPins(live: List<Node>): List<Node> {
    val pinnedFolders = hashSetOf<String>()
    return live.map { node ->
        val pinned = node.pinned || node.parent in pinnedFolders
        if (pinned && node.blob == null) pinnedFolders += node.id
        if (pinned == node.pinned) node else node.copy(pinned = pinned)
    }
}

/** Immutable payloads, one atomic index for hierarchy, names, favorites and reversible trash.
 * Copying creates independent records referencing the same bytes. No operation removes a live blob.
 */
internal class DriveStore(private val root: File) {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val index = File(root, "index.json")
    private val objects = File(root, "payloads")
    private val pending = File(root, "pending")
    private companion object {
        val lock = Any()
        val format = Json { encodeDefaults = true }
        const val MAX_ITEMS = 50_000
        const val MAX_INDEX = 32 * 1024 * 1024
    }

    fun payload(item: Node): File {
        val file = File(objects, requireNotNull(item.blob)).canonicalFile
        check(file.parentFile?.parentFile == objects.canonicalFile && file.isFile && file.length() == item.bytes)
        return file
    }

    fun read(): List<Node> = synchronized(lock) {
        val items = if (index.exists()) {
            check(index.length() in 1L..MAX_INDEX.toLong())
            format.decodeFromString<List<Node>>(index.readText())
        } else emptyList()
        check(items.size <= MAX_ITEMS && items.distinctBy { it.id }.size == items.size)
        // Only directories with a matching transaction marker can be reclaimed after a crash.
        pending.listFiles()?.takeIf { it.isNotEmpty() }?.let { markers ->
            val referenced = items.mapNotNull { it.blob?.substringBefore('/') }.toSet()
            for (marker in markers) {
                if (runCatching { UUID.fromString(marker.name).toString() }.getOrNull() != marker.name) continue
                if (marker.name in referenced || File(objects, marker.name).deleteRecursively()) marker.delete()
            }
        }
        items
    }

    private fun commit(items: List<Node>): List<Node> {
        require(items.size <= MAX_ITEMS)
        val bytes = format.encodeToString(items).toByteArray()
        require(bytes.size <= MAX_INDEX)
        check(root.isDirectory || root.mkdirs())
        val temp = File.createTempFile("index-", ".tmp", root)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            revision.value++
        } finally { temp.delete() }
        return items
    }

    private fun List<Node>.names(parent: String?): MutableSet<String> {
        require(parent == null || available(this).any { it.id == parent && it.blob == null })
        return filter { it.parent == parent && it.trashed == null }.mapTo(mutableSetOf()) { it.name.lowercase() }
    }

    fun create(parent: String?, input: String): List<Node> = synchronized(lock) {
        val items = read()
        val name = valid(input)
        require(name.lowercase() !in items.names(parent))
        commit(items + Node(name, parent))
    }

    fun rename(id: String, input: String): List<Node> = synchronized(lock) {
        val items = read()
        val old = available(items).single { it.id == id }
        val name = valid(input)
        require(items.none { it.id != id && it.trashed == null && it.parent == old.parent && it.name.lowercase() == name.lowercase() })
        commit(items.map { if (it.id == id) it.copy(name = name, modified = System.currentTimeMillis()) else it })
    }

    fun favorite(ids: Set<String>, value: Boolean) = synchronized(lock) {
        commit(read().map { if (it.id in ids) it.copy(favorite = value) else it })
    }

    fun trash(ids: Set<String>) = synchronized(lock) {
        val now = System.currentTimeMillis()
        commit(read().map { if (it.id in ids && it.trashed == null) it.copy(trashed = now) else it })
    }

    fun restore(ids: Set<String>): List<Node> = synchronized(lock) {
        val items = read()
        val live = available(items).filter { it.blob == null }.mapTo(hashSetOf()) { it.id }
        val names = mutableMapOf<String?, MutableSet<String>>()
        commit(items.map { item ->
            if (item.id !in ids || item.trashed == null) item else {
                val parent = item.parent?.takeIf { it in live }
                val unique = fresh(item.name, names.getOrPut(parent) { items.names(parent) })
                item.copy(parent = parent, name = unique, trashed = null)
            }
        })
    }

    fun transfer(ids: Set<String>, parent: String?, copy: Boolean): List<Node> = synchronized(lock) {
        val items = read()
        val active = available(items)
        val tree = active.associateBy { it.id }
        require(ids.isNotEmpty() && ids.all { it in tree })
        val names = items.names(parent)
        var cursor = parent
        while (cursor != null) {
            require(cursor !in ids)
            cursor = tree.getValue(cursor).parent
        }
        // If a favorite folder and its child are both selected, keep their relationship.
        val selected = mutableSetOf<String>()
        val descendants = mutableSetOf<String>()
        for (item in active) {
            if (item.parent in descendants) descendants += item.id
            else if (item.id in ids) { selected += item.id; descendants += item.id }
        }
        if (!copy) {
            return@synchronized commit(items.map {
                if (it.id !in selected || it.parent == parent) it
                else {
                    require(names.add(it.name.lowercase()))
                    it.copy(parent = parent, modified = System.currentTimeMillis())
                }
            })
        }
        require(items.size + descendants.size <= MAX_ITEMS)
        val keys = descendants.associateWith { UUID.randomUUID().toString() }
        val now = System.currentTimeMillis()
        commit(items + active.filter { it.id in descendants }.map { item ->
            val top = item.id in selected
            item.copy(id = keys.getValue(item.id), parent = if (top) parent else keys.getValue(requireNotNull(item.parent)),
                name = if (top) fresh(item.name, names) else item.name, created = now, favorite = false)
        })
    }

    fun pin(ids: Set<String>, enabled: Boolean): OfflineStorage.Result = synchronized(lock) {
        val items = read()
        val rows = available(items)
        check(ids.isNotEmpty() && rows.count { it.id in ids } == ids.size)
        if (enabled) {
            val tree = ids.toMutableSet()
            for (node in rows) {
                if (node.id !in tree && node.parent !in tree) continue
                if (node.blob == null) tree.add(node.id)
                else if (runCatching { payload(node) }.isFailure) return@synchronized OfflineStorage.Result.MISSING
            }
        }
        val next = items.map { if (it.id in ids) it.copy(pinned = enabled) else it }
        if (items != next) commit(next)
        when {
            enabled -> OfflineStorage.Result.PINNED
            withInheritedPins(available(next)).any { it.id in ids && it.pinned } -> OfflineStorage.Result.INHERITED
            else -> OfflineStorage.Result.UNPINNED
        }
    }

    private fun cleanupTarget(id: String): Pair<Node, Boolean> {
        val items = read()
        val node = withInheritedPins(available(items)).single { it.id == id && it.blob != null }
        return node to (node.pinned || items.count { it.blob == node.blob } != 1)
    }

    fun inspectCache(cache: StageCache, id: String): StageCache.Plan = synchronized(lock) {
        val (node, isProtected) = cleanupTarget(id)
        if (isProtected) StageCache.Plan(node, true) else cache.review(node, payload(node))
    }

    fun clearCache(cache: StageCache, plan: StageCache.Plan): Long = synchronized(lock) {
        val (node, isProtected) = cleanupTarget(plan.id)
        check(!isProtected && node == plan.node)
        cache.clear(plan, payload(node))
    }

    fun updateFlags(ids: Set<String>, change: (Node) -> Node) = synchronized(lock) {
        commit(read().map { if (it.id in ids) change(it) else it })
        Unit
    }

    // Payloads can be shared by logical copies. Journal removal before replacing the index.
    private fun replace(items: List<Node>, retired: List<Node>): List<Node> {
        val keep = items.mapNotNull { it.blob?.substringBefore('/') }.toSet()
        val obsolete = retired.mapNotNull { it.blob?.substringBefore('/') }
            .distinct().filter { it !in keep && UUID.fromString(it).toString() == it }
        if (obsolete.isNotEmpty()) {
            check(pending.isDirectory || pending.mkdirs())
            obsolete.forEach { File(pending, it).createNewFile() }
        }
        commit(items)
        obsolete.forEach { runCatching { if (File(objects, it).deleteRecursively()) File(pending, it).delete() } }
        return items
    }

    fun purge(ids: Set<String>) = synchronized(lock) {
        val items = read()
        val children = items.groupBy { it.parent }
        val removed = items.filter { it.id in ids && it.trashed != null }.toMutableList()
        var cursor = 0
        while (cursor < removed.size) {
            val current = removed[cursor++]
            // A descendant separately trashed before its parent is already a purge root.
            removed.addAll(children[current.id].orEmpty().filterNot { it.id in ids && it.trashed != null })
            check(removed.size <= items.size)
        }
        val deleted = removed.mapTo(hashSetOf()) { it.id }
        replace(items.filterNot { it.id in deleted }, removed)
        removed.size
    }

    fun add(parent: String?, sources: List<DriveInput>, progress: (Long) -> Unit = {}): List<Node> =
        write(parent, sources, null, progress = progress)

    fun saveNote(id: String?, parent: String?, input: DriveInput): Node = synchronized(lock) {
        val old = id?.let { key -> available(read()).single { it.id == key && it.blob != null } }
        val destination = if (old == null) parent else old.parent
        write(destination, listOf(input), old) {}.last()
    }

    fun addLegacyNote(id: String, source: DriveInput) = synchronized(lock) {
        require(UUID.fromString(id).toString() == id)
        if (read().none { it.id == id }) write(null, listOf(source), null, id) {}
    }

    private fun write(parent: String?, sources: List<DriveInput>, previous: Node?, fixedId: String? = null, progress: (Long) -> Unit): List<Node> = synchronized(lock) {
        val items = read().filterNot { it.id == previous?.id }
        require(sources.isNotEmpty() && sources.size <= MAX_ITEMS - items.size)
        val used = items.names(parent)
        check(pending.isDirectory || pending.mkdirs())
        check(objects.isDirectory || objects.mkdirs())
        val additions = mutableListOf<Node>()
        val created = mutableListOf<File>()
        var committed = false
        try {
            val buffer = ByteArray(128 * 1024)
            var total = 0L
            for (source in sources) {
                val name = fresh(source.name, used)
                val id = UUID.randomUUID().toString()
                val dir = File(objects, id)
                if (source.size != null && source.size > objects.usableSpace) throw IOException("NO_SPACE")
                check(!dir.exists() && File(pending, id).createNewFile())
                check(dir.mkdir())
                created += dir
                val dest = File(dir, name)
                var size = 0L
                source.open().use { input ->
                    dest.outputStream().use { output ->
                        while (true) {
                            progress(total)
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0 || count > dir.usableSpace) throw IOException("WRITE_FAILED")
                            output.write(buffer, 0, count)
                            size += count
                            total += count
                        }
                        output.fd.sync()
                    }
                }
                if (source.size != null && source.size != size) throw IOException("SOURCE_CHANGED")
                additions += Node(name, parent, fixedId ?: id, "$id/$name", size)
            }
            progress(total)
            if (previous == null) commit(items + additions).also { committed = true }
            else {
                val staged = additions.single()
                val updated = previous.copy(name = staged.name, blob = staged.blob,
                    bytes = staged.bytes, modified = staged.modified)
                replace(items + updated, listOf(previous)).also { committed = true }
            }
        } finally {
            for (dir in created) {
                if (committed || dir.deleteRecursively()) File(pending, dir.name).delete()
            }
        }
    }
}
