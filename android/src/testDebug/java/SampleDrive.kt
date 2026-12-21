package com.menis10tec.w2t

import androidx.compose.runtime.*
import com.drdisagree.teledrive.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

internal data class SampleEntry(
    val id: String, val parent: String?, val name: String, val text: String? = null
) {
    fun file() = DriveFile(
        id, parent, name, requireNotNull(text).toByteArray().size.toLong(), "text/plain",
        FileCategory.DOCUMENT, null, null, null, null, null, null, BackupState.NONE,
        false, false, false, isEncrypted = false, width = null, height = null,
        durationMs = null, trashedAt = null, createdAt = 1797120000000,
        modifiedAt = 1797120000000, addedAt = 1797120000000
    )
    fun folder(entries: List<SampleEntry>) = DriveFolder(id, parent, name, false, false,
        id == "trip", trashedAt = null, createdAt = 1797120000000, modifiedAt = 1797120000000,
        fileCount = entries.count { it.parent == id && it.text != null },
        folderCount = entries.count { it.parent == id && it.text == null })
}

/** Session-only QA tree. No file paths, disk access or transport. */
internal class SampleDrive {
    var entries by mutableStateOf(listOf(
        SampleEntry("trip", null, "Haifa · חיפה"),
        SampleEntry("maps", "trip", "Maps · מפות"),
        SampleEntry("route", "trip", "מסלול.txt", "09:00 · תחנת רכבת מרכז השמונה\n10:00 · המושבה הגרמנית\n12:30 · טיילת לואי"),
        SampleEntry("notes", "trip", "Notes.md", "Bring water and a camera.\nRemember the train tickets."),
        SampleEntry("coast", "maps", "Coast.txt", "Bat Galim → Stella Maris")
    ))
        private set
    var current by mutableStateOf<String?>(null)
        private set
    var selected by mutableStateOf(emptySet<String>())
        private set
    var clipboard by mutableStateOf(emptySet<String>())
        private set
    var renameId by mutableStateOf<String?>(null)
    var editing by mutableStateOf(false)
    var invalid by mutableStateOf(false)
    var columns by mutableIntStateOf(1)
    val children get() = entries.filter { it.parent == current }.sortedBy { it.name.lowercase() }
    val clickSelection = MutableStateFlow(false)
    private var range = emptySet<String>()

    fun open(id: String?) {
        require(id == null || entries.any { it.id == id && it.text == null })
        clearSelection()
        current = id
    }

    private fun conflicts(parent: String?, name: String, except: String? = null) =
        entries.any { it.id != except && it.parent == parent && it.name.equals(name, true) }

    fun save(raw: String): Boolean {
        val name = raw.trim()
        val id = renameId
        if (name.isEmpty() || name == "." || name == ".." || name.toByteArray().size > 255 ||
            name.any { it == '/' || it == '\\' || it.isISOControl() } || conflicts(current, name, id)) return false
        entries = if (id == null) entries + SampleEntry(UUID.randomUUID().toString(), current, name)
        else entries.map { if (it.id == id) it.copy(name = name) else it }
        editing = false
        renameId = null
        clearSelection()
        return true
    }

    fun requestRename(fileId: String?, folderId: String?) {
        renameId = fileId ?: folderId
        editing = true
    }
    fun cutSelected() {
        if (selected.isNotEmpty()) clipboard = selected
        clearSelection()
    }
    fun cancelMove() { clipboard = emptySet() }
    fun paste() {
        if (clipboard.isEmpty()) return
        val moving = entries.filter { it.id in clipboard }
        var ancestor = current
        while (ancestor != null) {
            if (ancestor in clipboard) { invalid = true; return }
            ancestor = entries.first { it.id == ancestor }.parent
        }
        if (moving.any { conflicts(current, it.name, it.id) }) { invalid = true; return }
        entries = entries.map { if (it.id in clipboard) it.copy(parent = current) else it }
        clipboard = emptySet()
        clearSelection()
    }

    fun toggleSelection(fileId: String) {
        selected = if (fileId in selected) selected - fileId else selected + fileId
    }
    fun toggleFolderSelection(folderId: String) = toggleSelection(folderId)
    fun clearSelection() { selected = emptySet(); clickSelection.value = false }
    fun selectAll() { selected = children.map { it.id }.toSet() }
    fun selectOnly(fileId: String?, folderId: String?, byClick: Boolean) {
        selected = listOfNotNull(fileId, folderId).toSet()
        clickSelection.value = byClick
    }
    fun selectRange(fileIds: List<String>, folderIds: List<String>) {
        selected = (fileIds + folderIds).toSet()
    }
    fun startRangeSelection() { range = selected }
    fun extendRangeSelection(fileIds: List<String>, folderIds: List<String>) {
        selected = range + fileIds + folderIds
    }
    fun endRangeSelection() { range = emptySet() }
    fun zoomIn() { columns = (columns - 1).coerceAtLeast(1) }
    fun zoomOut() { columns = (columns + 1).coerceAtMost(5) }
}
