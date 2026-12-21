package w2t.drive

import android.content.Context
import com.drdisagree.teledrive.domain.repository.OfflineStorage
import androidx.paging.PagingData
import androidx.paging.LoadState
import androidx.paging.LoadStates
import com.drdisagree.teledrive.core.common.AppError
import com.drdisagree.teledrive.core.common.AppResult
import com.drdisagree.teledrive.core.files.*
import com.drdisagree.teledrive.domain.model.*
import com.drdisagree.teledrive.domain.repository.FileRepository
import com.drdisagree.teledrive.domain.repository.TrashRepository
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

internal val localFilesModule = module {
    single { DriveStore(File(androidContext().filesDir, "drive")) }
    single<FileImporter> { ScopedImporter(androidContext()) }
    single { LocalFiles(androidContext(), get(), get()) }
    single<FileRepository> { get<LocalFiles>() }
    single<TrashRepository> { get<LocalFiles>() }
}

/** One atomic DriveStore revision feeds all original TeleDrive view models, including Trash. */
internal class LocalFiles(
    context: Context,
    private val store: DriveStore,
    private val importer: FileImporter
) : FileRepository, TrashRepository, OfflineStorage {
    private val migrated by lazy { w2t.local.includeLegacyNotes(context, store) }
    private fun <T> observe(block: (List<Node>) -> T) = store.changes.map {
        migrated
        block(store.read())
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun <T> live(block: (List<Node>) -> T) = observe { block(withInheritedPins(available(it))) }

    private suspend fun <T> result(block: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        try {
            AppResult.Success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchElementException) {
            AppResult.Failure(AppError.NotFound)
        } catch (_: IllegalArgumentException) {
            AppResult.Failure(AppError.FolderNameTaken)
        } catch (_: SecurityException) {
            AppResult.Failure(AppError.PermissionDenied())
        } catch (_: Exception) {
            AppResult.Failure(AppError.TransferFailed())
        }
    }

    // A previously emitted revision may outlive an edit or a purge. Never expose a stale path.
    private fun file(n: Node) = n.asFile(runCatching { store.payload(n) }.getOrNull())
    private fun folders(nodes: List<Node>): List<DriveFolder> {
        val children = nodes.groupBy { it.parent }
        return nodes.filter { it.blob == null }.map { it.asFolder(children[it.id].orEmpty()) }
    }

    // available() visits parents before their children, so each excluded tree is traversed once.
    private fun visible(nodes: List<Node>, spec: FileQuerySpec): List<Node> {
        val excluded = hashSetOf<String>()
        return nodes.filter { n ->
            val skip = n.parent in excluded || (!spec.showHidden && n.hidden) || (!spec.showArchived && n.archived)
            if (n.blob == null && (skip || (spec.favoritesOnly && n.favorite) ||
                    (spec.archivedOnly && n.archived) || (spec.hiddenOnly && n.hidden) ||
                    (spec.availableOfflineOnly && n.pinned))) excluded += n.id
            !skip
        }
    }

    override fun observeFiles(spec: FileQuerySpec) = live { nodes ->
        val order: Comparator<DriveFile> = when (spec.sortField) {
            FileSortField.NAME -> compareBy<DriveFile> { it.name.lowercase() }
            FileSortField.SIZE -> compareBy { it.sizeBytes }
            FileSortField.DATE_MODIFIED -> compareBy { it.modifiedAt }
            FileSortField.DATE_TAKEN -> compareBy { it.createdAt }
            FileSortField.DATE_ADDED -> compareBy { it.addedAt }
            FileSortField.TYPE -> compareBy { it.mimeType }
            FileSortField.BACKUP_STATUS -> compareBy { it.backupState }
        }
        val sorted = if (spec.sortDirection == SortDirection.ASCENDING) order else order.reversed()
        visible(nodes, spec).asSequence().filter { n ->
            n.blob != null && !spec.backedUpOnly && spec.chatId == null &&
                (!spec.filterByFolder || spec.folderId == n.parent) &&
                (!spec.hiddenOnly || n.hidden) && (!spec.archivedOnly || n.archived) &&
                (!spec.favoritesOnly || n.favorite) && (!spec.availableOfflineOnly || n.pinned) &&
                (spec.nameQuery.isNullOrBlank() || n.name.contains(spec.nameQuery.orEmpty(), true)) &&
                (spec.extension.isNullOrBlank() || n.name.endsWith(".${spec.extension}", true)) &&
                n.bytes in (spec.minSizeBytes ?: 0L)..(spec.maxSizeBytes ?: Long.MAX_VALUE) &&
                n.modified in (spec.modifiedAfter ?: Long.MIN_VALUE)..(spec.modifiedBefore ?: Long.MAX_VALUE)
        }.map(::file).filter { spec.categories.isEmpty() || it.category in spec.categories }
            .sortedWith(sorted.thenBy { it.id }).toList()
    }

    // The entire bounded local snapshot is available, including an empty collection.
    private val complete = LoadState.NotLoading(endOfPaginationReached = true)
    private val loaded = LoadStates(LoadState.NotLoading(false), complete, complete)

    override fun pagedFiles(spec: FileQuerySpec) = observeFiles(spec).map { PagingData.from(it, loaded) }
    private fun days(spec: FileQuerySpec) = observeFiles(spec).map { rows ->
        val zone = ZoneId.systemDefault()
        rows.groupBy {
            val time = if (spec.sortField == FileSortField.DATE_ADDED) it.addedAt else it.createdAt
            Instant.ofEpochMilli(time).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }.flowOn(Dispatchers.Default)

    override fun pagedGallery(spec: FileQuerySpec) = days(spec).map { groups ->
        PagingData.from(buildList<GalleryEntry> {
            groups.forEach { (date, files) ->
                add(GalleryEntry.Day(date))
                files.forEach { add(GalleryEntry.Item(it)) }
            }
        }, loaded)
    }.flowOn(Dispatchers.Default)

    override fun galleryDays(spec: FileQuerySpec) = days(spec).map { groups ->
        groups.map { GalleryDay(it.key, it.value.size) }
    }

    override suspend fun fileIdsInTree(folderId: String) = live { nodes ->
        val tree = hashSetOf(folderId)
        nodes.filter { n ->
            if (n.parent in tree && n.blob == null) tree += n.id
            n.parent in tree && n.blob != null
        }.map { it.id }
    }.first()

    override suspend fun fileIds(spec: FileQuerySpec) = observeFiles(spec).first().map { it.id }
    override fun observeFile(id: String) = live { it.firstOrNull { n -> n.id == id && n.blob != null }?.let(::file) }
    override suspend fun getFile(id: String) = observeFile(id).first()
    override fun observeFilesByIds(ids: List<String>) = live { nodes ->
        val map = nodes.associateBy { it.id }
        ids.mapNotNull { id -> map[id]?.takeIf { it.blob != null }?.let(::file) }
    }
    override suspend fun filesByIds(ids: List<String>) = observeFilesByIds(ids).first()
    override suspend fun getFiles(ids: List<String>) = filesByIds(ids)
    override fun observeRecent(limit: Int) = live { nodes ->
        visible(nodes, FileQuerySpec()).filter { it.blob != null }.sortedByDescending { it.modified }.take(limit).map(::file)
    }
    override fun observeAlbums(showHidden: Boolean, showArchived: Boolean) = live { nodes ->
        val names = nodes.associate { it.id to it.name }
        visible(nodes, FileQuerySpec(showHidden = showHidden, showArchived = showArchived))
            .filter { it.blob != null }.map(::file)
            .filter { it.category == FileCategory.IMAGE || it.category == FileCategory.VIDEO }
            .groupBy { it.folderId }.map { (id, group) ->
                val cover = group.maxBy { it.createdAt }
                MediaAlbum(id, id?.let(names::get), group.size, cover.id, cover.createdAt)
            }.sortedByDescending { it.latestAt }
    }
    override fun observeFolders(parentId: String?, showHidden: Boolean, showArchived: Boolean,
        sortField: FileSortField, sortDirection: SortDirection) = live { nodes ->
        val order: Comparator<DriveFolder> = when (sortField) {
            FileSortField.DATE_ADDED, FileSortField.DATE_TAKEN -> compareBy<DriveFolder> { it.createdAt }
            FileSortField.DATE_MODIFIED -> compareBy { it.modifiedAt }
            FileSortField.SIZE -> compareBy { it.fileCount + it.folderCount }
            else -> compareBy { it.name.lowercase() }
        }
        folders(nodes).filter { it.parentId == parentId && (!it.isArchived || showArchived) &&
            (!it.isHidden || showHidden) }.sortedWith(if (sortDirection == SortDirection.ASCENDING) order else order.reversed())
    }
    override fun searchFolders(nameQuery: String, showHidden: Boolean, showArchived: Boolean) = live { nodes ->
        folders(visible(nodes, FileQuerySpec(showHidden = showHidden, showArchived = showArchived)))
            .filter { it.name.contains(nameQuery, true) }.sortedBy { it.name.lowercase() }
    }
    override fun observeStorageByCategory() = live { nodes ->
        nodes.filter { it.blob != null }.distinctBy { it.blob }.map(::file)
            .groupBy { it.category }.map { (type, group) -> StorageSlice(type, group.size, group.sumOf { it.sizeBytes }) }
            .sortedByDescending { it.totalBytes }
    }
    override fun observeFolder(id: String) = live { nodes -> folders(nodes).firstOrNull { it.id == id } }
    override suspend fun getFolder(id: String) = observeFolder(id).first()
    override fun observeFavoriteFolders() = live { folders(visible(it, FileQuerySpec(favoritesOnly = true))).filter { f -> f.isFavorite } }
    override fun observeAvailableOfflineFolders() = live { folders(visible(it, FileQuerySpec(availableOfflineOnly = true))).filter { f -> f.isAvailableOffline } }
    override fun observeArchivedFolders() = live { folders(visible(it, FileQuerySpec(archivedOnly = true, showArchived = true))).filter { f -> f.isArchived } }
    override fun observeHiddenFolders() = live { folders(visible(it, FileQuerySpec(hiddenOnly = true, showHidden = true))).filter { f -> f.isHidden } }
    override fun observeAvailableOfflineMissingIds() = live { nodes ->
        val pinned = hashSetOf<String>()
        nodes.filter { n ->
            if (n.pinned || n.parent in pinned) pinned += n.id
            n.blob != null && n.id in pinned && !file(n).hasLocalCopy
        }.map { it.id }
    }

    override suspend fun createFolder(parentId: String?, name: String) = result {
        store.create(parentId, name).last().asFolder(emptyList())
    }
    override suspend fun folderNamesIn(parentId: String?) = live { nodes ->
        nodes.filter { it.parent == parentId && it.blob == null }.map { it.name }
    }.first()
    override suspend fun fileIdsNamed(folderId: String?, name: String) = live { nodes ->
        nodes.filter { it.parent == folderId && it.blob != null && it.name.equals(name, true) }.map { it.id }
    }.first()
    override suspend fun renameFile(id: String, newName: String) = result { store.rename(id, newName); Unit }
    override suspend fun renameFolder(id: String, newName: String) = renameFile(id, newName)
    override suspend fun moveFiles(ids: List<String>, targetFolderId: String?) = result {
        store.transfer(ids.toSet(), targetFolderId, false)
        Unit
    }
    override suspend fun copyFiles(ids: List<String>, targetFolderId: String?) = result {
        store.transfer(ids.toSet(), targetFolderId, true)
        ids.distinct().size
    }
    override suspend fun moveFolder(id: String, targetParentId: String?) = moveFiles(listOf(id), targetParentId)
    private suspend fun change(ids: List<String>, update: (Node) -> Node) =
        withContext(Dispatchers.IO) { store.updateFlags(ids.toSet(), update) }
    override suspend fun setFilesFavorite(ids: List<String>, favorite: Boolean) = change(ids) { it.copy(favorite = favorite) }
    override suspend fun setFilesHidden(ids: List<String>, hidden: Boolean) = change(ids) { it.copy(hidden = hidden) }
    override suspend fun setFilesArchived(ids: List<String>, archived: Boolean) = change(ids) { it.copy(archived = archived) }
    override suspend fun setFilesAvailableOffline(ids: List<String>, available: Boolean) {
        if (ids.isNotEmpty()) pin(ids.toSet(), available)
    }
    override suspend fun pin(ids: Set<String>, available: Boolean) = result { store.pin(ids, available) }

    override suspend fun inspectCache(id: String): AppResult<OfflineStorage.Review> =
        result { store.inspectCache((importer as ScopedImporter).stageCache, id) }

    override suspend fun clearCache(review: OfflineStorage.Review) =
        result { store.clearCache((importer as ScopedImporter).stageCache, review as StageCache.Plan) }
    override suspend fun setFolderFavorite(id: String, favorite: Boolean) = setFilesFavorite(listOf(id), favorite)
    override suspend fun setFolderHidden(id: String, hidden: Boolean) = setFilesHidden(listOf(id), hidden)
    override suspend fun setFolderArchived(id: String, archived: Boolean) = setFilesArchived(listOf(id), archived)
    override suspend fun setFolderAvailableOffline(id: String, available: Boolean) = setFilesAvailableOffline(listOf(id), available)
    override suspend fun setFolderIcon(id: String, icon: String?) = change(listOf(id)) { it.copy(icon = icon) }

    override suspend fun importLocalFile(localPath: String, folderId: String?, displayName: String?) = result {
        val source = File(localPath)
        val name = displayName ?: source.name
        val input = DriveInput(name, source.length()) { source.inputStream() }
        val item = store.add(folderId, listOf(input)).last()
        if (importer.isStaged(localPath)) importer.discard(ImportedFile(localPath, name, item.bytes))
        file(item)
    }

    override suspend fun saveNote(fileId: String?, folderId: String?, title: String, body: String) = result {
        val name = FileNameUtils.sanitize(title.ifBlank { body.substringBefore('\n').take(60).ifBlank { "Note" } })
        val filename = if (name.endsWith(".md", true)) name else "$name.md"
        store.saveNote(fileId, folderId, DriveInput(FileNameUtils.fitBytes(filename, 240), null) {
            body.byteInputStream()
        }).id
    }
    override suspend fun readNote(fileId: String) = result {
        val n = available(store.read()).single { it.id == fileId && it.blob != null }
        require(n.bytes <= 8L * 1024 * 1024)
        store.payload(n).readText()
    }
    override suspend fun resolveImportFolder(relativePath: String, parentId: String?) = withContext(Dispatchers.IO) {
        var parent = parentId
        for (part in relativePath.split('/').filter { it.isNotBlank() }) {
            val name = FileNameUtils.fitBytes(FileNameUtils.sanitize(part), 240)
            parent = available(store.read()).firstOrNull {
                it.parent == parent && it.blob == null && it.name.equals(name, true)
            }?.id ?: store.create(parent, name).last().id
        }
        parent
    }
    override suspend fun findDuplicate(localPath: String): DriveFile? = withContext(Dispatchers.IO) {
        val input = File(localPath)
        available(store.read()).firstOrNull { n ->
            n.blob != null && n.bytes == input.length() && n.name == input.name &&
                runCatching { equalBytes(input, store.payload(n)) }.getOrDefault(false)
        }?.let(::file)
    }
    private fun equalBytes(a: File, b: File): Boolean {
        val left = ByteArray(65536)
        val right = ByteArray(65536)
        a.inputStream().use { one ->
            b.inputStream().use { two ->
                while (true) {
                    val size = one.read(left)
                    if (size != two.read(right)) return false
                    if (size < 0) return true
                    if (!left.contentEquals(right)) return false
                }
            }
        }
    }

    // Immutable app-private payloads have no remote fallback, no link fetches and no reclaimable copies.
    override suspend fun reconcileLocalCopies(ids: List<String>) = Unit
    override suspend fun linkPreview(url: String): LinkMetadata? = null
    override suspend fun sweepImportOrphans() = Unit
    override suspend fun reviveTrashedCopy(localPath: String, folderId: suspend () -> String?): DriveFile? = null
    override suspend fun deleteLocalCopy(ids: List<String>): AppResult<LocalCleanup> = AppResult.Failure(AppError.NoRemoteCopy)
    override fun observeReclaimableBytes() = flowOf(0L)
    override suspend fun freeUpSpace() = AppResult.Success(LocalCleanup(0))
    override fun needsLocalCopyConsent() = false

    private fun trashNode(n: Node, children: List<Node>): TrashItem =
        if (n.blob == null) TrashItem.Folder(n.asFolder(children)) else TrashItem.File(file(n))

    override fun observeTrash() = observe { nodes ->
        val children = nodes.groupBy { it.parent }
        val live = available(nodes).mapTo(hashSetOf()) { it.id }
        nodes.filter { it.trashed != null && (it.parent == null || it.parent in live) }
            .sortedByDescending { it.trashed }.map { trashNode(it, children[it.id].orEmpty()) }
    }
    override suspend fun repairTrashTree() = Unit
    override suspend fun trashedChildCounts(folderIds: List<String>) = observe { nodes ->
        val children = nodes.groupingBy { it.parent }.eachCount()
        folderIds.associateWith { children[it] ?: 0 }
    }.first()
    override suspend fun trashedChildren(folderId: String) = observe { nodes ->
        val children = nodes.groupBy { it.parent }
        children[folderId].orEmpty().map { trashNode(it, children[it.id].orEmpty()) }
    }.first()
    override suspend fun moveFilesToTrash(ids: List<String>) = result { store.trash(ids.toSet()); Unit }
    override suspend fun moveFolderToTrash(id: String) = moveFilesToTrash(listOf(id))
    override suspend fun restoreFiles(ids: List<String>) = result { store.restore(ids.toSet()); Unit }
    override suspend fun restoreFolder(id: String) = restoreFiles(listOf(id))
    override suspend fun deleteFilesPermanently(ids: List<String>) = result { store.purge(ids.toSet()); Unit }
    override suspend fun deleteFolderPermanently(id: String) = deleteFilesPermanently(listOf(id))
    override suspend fun emptyTrash() = result {
        store.purge(store.read().filter { it.trashed != null }.mapTo(hashSetOf()) { it.id })
        Unit
    }
    override suspend fun clearExpired(days: Int) = result {
        require(days > 0)
        val before = System.currentTimeMillis() - days * 86400000L
        store.purge(store.read().filter { (it.trashed ?: Long.MAX_VALUE) < before }.mapTo(hashSetOf()) { it.id })
    }
}
