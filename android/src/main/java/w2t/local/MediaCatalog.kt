package w2t.local

import android.content.Context
import com.drdisagree.teledrive.domain.model.DriveFile
import w2t.chat.MediaKind
import w2t.chat.mediaKind
import w2t.cloud.BackupObject
import w2t.cloud.fullHash
import java.io.File

internal enum class Group { ALL, PICTURES, VIDEOS, AUDIO, DOCUMENTS }
internal enum class Location { ALL, BACKED, LOCAL, ONLINE, SECURE }
internal enum class Ordering { NEWEST, OLDEST, LARGEST, SMALLEST, NAME }

internal data class MediaRow(
    val id: String, val name: String, val source: String, val target: File, val local: Boolean,
    val bytes: Long, val date: Long, val backup: BackupObject? = null,
    val chat: Record? = null, val position: Int = -1, val legacyId: String? = null
) {
    val group = when (mediaKind(name)) {
        MediaKind.PHOTO, MediaKind.STICKER, MediaKind.GIF -> Group.PICTURES
        MediaKind.VIDEO -> Group.VIDEOS
        MediaKind.AUDIO, MediaKind.VOICE -> Group.AUDIO
        else -> Group.DOCUMENTS
    }
}

internal fun List<MediaRow>.filtered(
    query: String, group: Group, location: Location, order: Ordering
): List<MediaRow> {
    val q = query.trim()
    val matches = filter { row ->
        (group == Group.ALL || row.group == group) &&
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
        Ordering.OLDEST -> matches.sortedBy { it.date }
        Ordering.LARGEST -> matches.sortedByDescending { it.bytes }
        Ordering.SMALLEST -> matches.sortedBy { it.bytes }
        Ordering.NAME -> matches.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}

internal data class MediaCatalog(val rows: List<MediaRow>, val remote: List<BackupObject>?) {
    val backed = remote?.distinctBy { it.messageId }
    val backedBytes = backed?.sumOf { it.file.bytes }
    val local = rows.filter { it.local }.distinctBy { it.target.path }
    val localBytes = local.sumOf { it.bytes }
}

internal fun catalog(
    context: Context, library: Library, legacy: List<DriveFile>, remote: List<BackupObject>?
): MediaCatalog {
    val rows = mutableListOf<MediaRow>()
    val linked = mutableSetOf<Long>()
    val media = remote.orEmpty().filter { it.kind != "file" }.associateBy { it.file.sha256 }
    val files = remote.orEmpty().filter { it.kind == "file" }.groupBy { it.file.name }
    for (record in library.records()) {
        val hashes = record.meta.optJSONArray("digests")
        val archival = record.archival()
        for ((i,target) in library.attachments(record)) {
            val local = target.isFile
            // The remote object holds prepared archival bytes; either digest identifies it.
            val source = hashes?.optString(i)?.takeIf { it.length == 64 }
            val digest = archival.getOrNull(i)?.takeIf { it.length == 64 } ?: source
            val backup = digest?.let { media[it] }
                ?: if (local && media.isNotEmpty()) media[fullHash(target)] else null
            if (!local && backup == null) continue
            if (backup != null) linked += backup.messageId
            rows += MediaRow("chat/${record.conversationId}/$i",target.name,record.title,target,local,
                if (local) target.length() else backup!!.file.bytes,
                record.meta.optJSONArray("mediaTimes")?.optLong(i)?.takeIf { it > 0 } ?: record.created,backup,record,i)
        }
    }
    for (item in legacy) {
        val target = item.localPath?.let(::File)?.takeIf(File::isFile) ?: continue
        val backup = files[item.name]?.firstOrNull { it.file.bytes == target.length() && fullHash(target) == it.file.sha256 }
        if (backup != null) linked += backup.messageId
        rows += MediaRow("local/${item.id}",item.name,"",target,true,target.length(),item.modifiedAt,backup,legacyId=item.id)
    }
    for (item in remote.orEmpty()) {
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
    return MediaCatalog(rows,remote)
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
