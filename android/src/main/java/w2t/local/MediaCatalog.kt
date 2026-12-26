package w2t.local

import android.content.Context
import com.drdisagree.teledrive.domain.model.DriveFile
import w2t.chat.MediaKind
import w2t.chat.mediaKind
import w2t.archive.receipt
import w2t.cloud.BackupObject
import w2t.cloud.fullHash
import java.io.File

internal enum class Group { ALL, PICTURES, VIDEOS, AUDIO, DOCUMENTS, GALLERY, VOICE, STICKERS, GIFS, OTHER }
internal enum class Location { ALL, BACKED, LOCAL, ONLINE, SECURE }
internal enum class Ordering { NEWEST, OLDEST, LARGEST, SMALLEST, NAME, TYPE }

internal data class MediaRow(
    val id: String, val name: String, val source: String, val target: File, val local: Boolean,
    val bytes: Long, val date: Long, val backup: BackupObject? = null,
    val chat: Record? = null, val position: Int = -1, val legacyId: String? = null,
    val occurrenceKey: String? = null, val message: Int? = null,
    val decision: ArchivalOccurrence? = null, val reclaimableBytes: Long = 0L,
    val deviceBytes: Long = if (!local) 0L else if (target.isFile) target.length() else bytes,
    val occurrenceDigest: String? = null,
    val verifiedKind: String? = null
) {
    val verifiedPreview: String? get() = when {
        backup != null -> backup.takeIf { it.kind == "raw" }?.file?.sha256
        verifiedKind == "raw" -> occurrenceDigest
        else -> null
    }
    val group = when (mediaKind(name)) {
        MediaKind.PHOTO -> Group.PICTURES
        MediaKind.VIDEO -> Group.VIDEOS
        MediaKind.AUDIO -> Group.AUDIO
        MediaKind.VOICE -> Group.VOICE
        MediaKind.DOCUMENT -> Group.DOCUMENTS
        MediaKind.STICKER -> Group.STICKERS
        MediaKind.GIF -> Group.GIFS
        MediaKind.UNKNOWN -> Group.OTHER
    }
}

internal fun List<MediaRow>.filtered(
    query: String, group: Group, location: Location, order: Ordering
): List<MediaRow> {
    val q = query.trim()
    val matches = filter { row ->
        (group == Group.ALL || row.group == group || group == Group.AUDIO && row.group == Group.VOICE ||
            group == Group.GALLERY && row.group in setOf(Group.PICTURES, Group.VIDEOS)) &&
            (row.name.contains(q,true) || row.source.contains(q,true)) &&
            when (location) {
                Location.ALL -> true
                Location.BACKED -> row.backup != null
                Location.LOCAL -> row.local && row.backup == null
                Location.ONLINE -> !row.local && row.backup != null
                Location.SECURE -> row.backup?.encrypted == true
            }
    }
    return when (order) {
        Ordering.NEWEST -> matches.sortedByDescending { it.date }
        Ordering.OLDEST -> matches.sortedBy { it.date.takeIf { date -> date > 0 } ?: Long.MAX_VALUE }
        Ordering.LARGEST -> matches.sortedByDescending { it.bytes }
        Ordering.SMALLEST -> matches.sortedBy { it.bytes }
        Ordering.TYPE -> matches.sortedWith(compareBy({ it.group.ordinal }, { it.name.lowercase() }))
        Ordering.NAME -> matches.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}

internal data class MediaCatalog(
    val rows: List<MediaRow>, val remote: List<BackupObject>?, val extraBytes: Long = 0L,
    val stale: Boolean = false
) {
    val backed = remote?.distinctBy { it.messageId }
    val backedBytes = backed?.sumOf { it.file.bytes }
    val reclaimableBytes = rows.asSequence().filter { it.reclaimableBytes > 0 }
        .distinctBy { it.target.path }.sumOf { it.reclaimableBytes }
    val local = rows.filter { it.local }.distinctBy { it.target.path }
    val localBytes = local.sumOf { it.deviceBytes } + extraBytes
    val byType = local.groupBy { it.group }.mapValues { (_, rows) -> rows.sumOf { it.deviceBytes } }
        .toMutableMap().apply { put(Group.OTHER, getOrDefault(Group.OTHER, 0L) + extraBytes) }
        .filterValues { it > 0 }.toList().sortedByDescending { it.second }
}

/** Colors are assigned to occupied segments, independent of enum order and virtual groups. */
internal fun <T> MediaCatalog.segments(palette: List<T>): List<Pair<Float, T>> {
    require(palette.isNotEmpty())
    return byType.mapIndexed { index, (_, bytes) -> bytes.toFloat() / localBytes to palette[index % palette.size] }
}

internal fun catalog(
    context: Context, library: Library, legacy: List<DriveFile>, remote: List<BackupObject>?,
    chatsOnly: Boolean = false
): MediaCatalog {
    val rows = mutableListOf<MediaRow>()
    val linked = mutableSetOf<Long>()
    val media = remote.orEmpty().filter { it.kind == "media" || it.kind == "raw" }
        .groupBy { it.file.sha256 }.mapNotNull { (key, matches) ->
            matches.singleOrNull()?.let { key to it }
        }.toMap()
    val files = remote.orEmpty().filter { it.kind == "file" }.groupBy { it.file.name }
    val all = library.allRecords()
    val references = if (remote == null) null else library.references(all)
    val prefs = context.getSharedPreferences("media-sync", 0)
    val scope = prefs.getString("binding", null)
    var stale = false
    for (record in all) {
        if (!(if (chatsOnly) library.readable(record) else library.isVisible(record))) continue
        val id = record.conversationId
        val missing = prefs.getStringSet("missing/$scope/$id", null).orEmpty()
        val blocked = scope != null && Library.archiveBlocked(prefs, scope, id)
        if (blocked) stale = true
        val disposable = references != null && !blocked && library.disposable(record)
        val entries = record.occurrenceRows(library.attachments(record), media, chatsOnly) {
            library.open(record).fileLinks()
        }
        for (row in entries) {
            val item = row.backup
            if (item == null || item.file.sha256 in missing) {
                rows += if (item == null) row else row.copy(backup = null)
                continue
            }
            if (chatsOnly) {
                val proof = prefs.getString("readback/$scope/${item.file.sha256}", null)
                if (scope == null || library.owner(record) != scope || proof == null ||
                    proof != runCatching { item.receipt() }.getOrNull() ||
                    (prefs.getBoolean("protect/$scope", false) && !item.encrypted)) {
                    stale = true
                    // An intentional open can still fetch the expected digest via the
                    // transcript. Don't advertise an unverified row as backed up.
                    rows += row.copy(backup = null)
                    continue
                }
            }
            linked += item.messageId
            val bytes = if (disposable) library.eligibleBytes(row, record, requireNotNull(references)) else 0L
            rows += row.copy(reclaimableBytes = bytes)
        }
    }
    if (chatsOnly) return MediaCatalog(rows, remote?.filter { it.messageId in linked },
        additionalDeviceBytes(context, rows), stale)
    for (item in legacy) {
        val target = item.localPath?.let(::File)?.takeIf(File::isFile) ?: continue
        val backup = files[item.name]?.firstOrNull { it.file.bytes == target.length() && fullHash(target) == it.file.sha256 }
        if (backup != null) linked += backup.messageId
        rows += MediaRow("local/${item.id}",item.name,"",target,true,target.length(),item.modifiedAt,backup,legacyId=item.id)
    }
    for (item in remote.orEmpty().filter { it.kind == "file" }) {
        if (item.messageId in linked) continue
        val name = item.file.name.takeIf { it.isNotBlank() && item.kind != "media" }
            ?: context.getString(com.drdisagree.teledrive.R.string.f_file) + " · " + item.messageId
        val dir = File(context.cacheDir,"chat-media/remote/${item.file.sha256}").canonicalFile
        require(item.file.sha256.matches(Regex("[0-9a-f]{64}")))
        val target = File(dir,name.substringAfterLast('/')).canonicalFile
        require(target.parentFile == dir)
        rows += MediaRow("remote/${item.messageId}",name,"Telegram",target,target.isFile,
            item.file.bytes,item.date,item)
    }
    return MediaCatalog(rows,remote?.filter { it.messageId in linked || it.kind == "file" })
}

/**
 * True while this attachment exists only locally and has no verified cloud copy for the
 * current binding. Such copies are protected from cleanup and delete shortcuts; an explicit
 * confirmed deletion still works and is remembered so a re-import cannot resurrect it.
 */
internal fun isProtectedOnlyLocal(context: Context, library: Library, row: MediaRow): Boolean {
    val chat = row.chat ?: return false
    if (row.backup != null) return false
    val record = library.records().singleOrNull { it.dir == chat.dir } ?: return false
    val prefs = context.getSharedPreferences("media-sync",0)
    val binding = prefs.getString("binding", null)
    val conversationId = record.conversationId
    // Only a verified copy under the active binding makes remote cleanup safe.
    return binding == null || prefs.getString("verified/$conversationId", null) != binding
}

internal fun deleteLocal(context: Context, library: Library, row: MediaRow, confirmed: Boolean = false): Boolean {
    require(row.local && row.legacyId == null)
    if (!confirmed && isProtectedOnlyLocal(context, library, row)) return false
    val chat = row.chat
    val refreshed: Record?
    if (chat != null) {
        val record = library.records().single { it.dir == chat.dir }
        refreshed = record
        check(library.attachments(record).single { it.first == row.position }.second == row.target)
    } else {
        refreshed = null
        require(row.target.canonicalFile.toPath().startsWith(File(context.cacheDir,"chat-media/remote").canonicalFile.toPath()))
    }
    check(row.target.isFile && row.target.delete())
    if (refreshed != null && row.backup == null) {
        context.getSharedPreferences("media-sync",0).edit()
            .putBoolean("local-removed/${refreshed.conversationId}/${row.position}",true).apply()
    }
    return true
}
