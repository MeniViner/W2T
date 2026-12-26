package w2t.archive

import kotlinx.coroutines.CancellationException
import w2t.local.Library

/** Discover once and restore metadata only. A failed entry leaves the rest of the catalog usable. */
internal suspend fun reconcileArchive(
    catalog: ConversationIndex.Catalog,
    archive: TranscriptArchive,
    library: Library,
    scope: String,
    resuming: (String, String) -> Boolean = { _, _ -> false },
    isCurrentAccount: () -> Boolean
): Set<String> {
    val existing = library.allRecords().associateBy { it.conversationId }
    val unavailable = catalog.conflicts.toMutableSet()
    for ((id, record) in existing) {
        if (library.owner(record) == scope && id !in catalog.entries && library.remoteLabel(id) != null) {
            unavailable += id
        }
    }
    for ((id, entry) in catalog.entries) {
        check(isCurrentAccount())
        if (entry.deleted && entry.trashAt == null) {
            if (library.applyRemoteDeletion(id, scope, isCurrentAccount)) unavailable += id
            continue
        }
        val local = existing[id]
        if (local != null && library.owner(local) != scope) {
            unavailable += id
            continue
        }
        val parent = local?.let { library.remoteLabel(id) }
        val history = catalog.ancestry(entry)
        val newer = parent?.let(history::indexOf)
        if (newer == 0) {
            if (parent !in catalog.objects ||
                !library.reconcileTrash(scope, entry, isCurrentAccount)) unavailable += id
            continue
        }
        // The index may have reached the server before local publication. Retry readback of
        // this exact in-flight head only. Never install over an edit or follow a competing head.
        if (local != null && !entry.deleted && entry.history.first() in catalog.objects &&
            (newer == 1 || parent == null && entry.generation == 1L) &&
            resuming(id, entry.history.first())) continue
        if (parent != null && (newer == null || newer < 0 || !library.canAdvanceArchive(id, scope, parent))) {
            unavailable += id
            continue
        }
        var installed = false
        val candidates = when {
            local == null -> entry.history
            newer != null -> history.take(newer)
            else -> entry.history.take(1)
        }
        for (label in candidates) {
            check(isCurrentAccount())
            val document = catalog.objects[label] ?: continue
            try {
                val restored = archive.readForInstall(id, document) ?: continue
                val applied = restored.use {
                    if (local == null || parent != null) {
                        library.installArchive(id, scope, label, restored, parent, isCurrentAccount, entry)
                    } else library.adoptLegacyArchive(id, scope, label, restored, isCurrentAccount)
                }
                if (applied) {
                    installed = true
                    if (label != entry.history.first() ||
                        !library.reconcileTrash(scope, entry, isCurrentAccount)) unavailable += id
                    break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.drdisagree.teledrive.core.telegram.TelegramException) {
                if (e.code != 404) throw e
            } catch (_: Exception) {
                // Keep the old generation recoverable if the new object fails validation or readback.
            }
        }
        if (!installed) unavailable += id
    }
    return unavailable
}
