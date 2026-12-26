package w2t.cloud

import java.io.File
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import w2t.local.ArchivalRecord
import w2t.local.Library
import w2t.local.Snapshot
import w2t.local.TransferTarget
import w2t.local.archivalRecord
import w2t.local.archivalRequest
import w2t.local.archivalTarget
import w2t.local.exportName
import w2t.local.isCanonical
import w2t.local.occurrence
import w2t.local.pinnedOccurrence
import w2t.local.transferTargets
import w2t.save.ArchiveMediaPreparer
import w2t.save.MetadataOutcome
import w2t.save.PrepareRequest
import w2t.save.PreparedMedia
import w2t.save.TimestampOrigin
import w2t.save.isCompatibleArtifact

internal interface ArchivalTransport {
    suspend fun inventory(): List<BackupObject>
    suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?)
    suspend fun verifiedMedia(digest: String): Boolean = false
    suspend fun checkMedia(digest: String)
    suspend fun restoreMedia(digest: String, target: File)
}

internal interface ArchivalPreparerPort {
    fun prepare(request: PrepareRequest): PreparedMedia
    fun findPrepared(request: PrepareRequest): PreparedMedia?
}

internal data class ArchivalSyncResult(
    val complete: Boolean,
    val keepPending: Boolean,
    val recoverableFailure: Boolean,
    val newlyReady: Boolean
)

/**
 * Production occurrence-aware preparation, transfer, verification and sharing orchestrator.
 *
 * Physical attachments are expanded into message occurrences ([Snapshot.transferTargets]) so
 * identical source bytes requiring different embedded dates produce distinct verified objects, while
 * compatible artifacts (e.g. a shared reliable capture date or identical timestamp) deduplicate to
 * one upload and one independent verification.
 */
internal object ArchivalTransfer {
    private val RECOVERABLE_FAILURES = setOf(
        "NO_SPACE", "STORAGE_UNAVAILABLE", "INTERRUPTED", "SOURCE_CHANGED", "SOURCE_UNAVAILABLE"
    )
    private val hex64 = Regex("[a-f0-9]{64}")

    private data class PreparedTarget(val target: TransferTarget, val prepared: PreparedMedia)

    private fun recordsFor(chat: Snapshot, group: List<PreparedTarget>): List<ArchivalRecord> {
        val info = OccurrenceDetails.read(group.first().prepared.file)
        return group.map { (target, prepared) ->
            chat.archivalRecord(target.attachment, target.row, prepared).copy(
                bytes = prepared.bytes, durationMs = info.durationMs, width = info.width, height = info.height
            )
        }
    }

    suspend fun syncConversation(
        snapshot: Snapshot,
        encrypted: Boolean,
        transport: ArchivalTransport,
        preparer: ArchivalPreparerPort,
        acceptsTarget: (Snapshot, File) -> Boolean,
        occurrenceStageFile: (Snapshot, String, String) -> File,
        isLocalRemoved: (String, Int) -> Boolean,
        isRemoteRemoved: (String) -> Boolean,
        recordArchival: (String, String, List<ArchivalRecord>) -> Boolean,
        publishVerified: suspend (String, String) -> Library.PublishOutcome,
        onProgress: (verified: Int, total: Int) -> Unit = { _, _ -> },
        verifyRemoteOnly: Boolean = false
    ): ArchivalSyncResult {
        val targets = snapshot.transferTargets()
        if (targets.isEmpty()) {
            val outcome = if (snapshot.digests.size == snapshot.media.size && snapshot.digests.all { it.matches(hex64) }) {
                publishVerified(snapshot.conversationId, snapshot.hash)
            } else Library.PublishOutcome(committed = false, newlyReady = false)
            return ArchivalSyncResult(
                complete = outcome.committed,
                keepPending = !outcome.committed,
                recoverableFailure = false,
                newlyReady = outcome.newlyReady
            )
        }

        val inventory = transport.inventory()
        val remoteByDigest = inventory.filter { it.kind != "file" }.associateBy { it.file.sha256 }
        val unprotected = if (encrypted) inventory.filter { it.kind == "raw" }
            .mapTo(hashSetOf()) { it.file.sha256 } else emptySet()

        var complete = true
        var recoverableFailure = false
        var revisionChanged = false
        val remoteOnlyDigests = linkedSetOf<String>()
        val uploadTargets = mutableListOf<PreparedTarget>()

        for (target in targets) {
            currentCoroutineContext().ensureActive()
            val attachment = target.attachment
            val file = snapshot.media[attachment]
            val sourceDigest = snapshot.digests.getOrNull(attachment)?.takeIf { it.matches(hex64) }
                ?: if (file.isFile) fullHash(file) else ""
            if (isLocalRemoved(snapshot.conversationId, target.slot)) {
                complete = false
                continue
            }

            if (!file.isFile) {
                check(acceptsTarget(snapshot, file))
                val verifiedRemote = verifiedRemoteDigest(snapshot, target, sourceDigest)
                if (verifiedRemote != null && verifiedRemote in remoteByDigest) {
                    if (isRemoteRemoved(sourceDigest) || isRemoteRemoved(verifiedRemote)) {
                        complete = false
                        continue
                    }
                    remoteOnlyDigests += verifiedRemote
                    continue
                }
                val request = snapshot.archivalRequest(attachment, target.row)
                val cachedPrepared = preparer.findPrepared(request)
                val prepared = if (cachedPrepared != null) {
                    cachedPrepared
                } else if (sourceDigest.matches(hex64) && sourceDigest in remoteByDigest &&
                    !isRemoteRemoved(sourceDigest)) {
                    ensureParent(file)
                    if (!file.exists()) transport.restoreMedia(sourceDigest, file)
                    preparer.prepare(request)
                } else {
                    complete = false
                    recoverableFailure = true
                    continue
                }
                collectPrepared(
                    snapshot, target, prepared, sourceDigest,
                    isRemoteRemoved, recordArchival, uploadTargets
                )?.let { (revChanged, recFailure) ->
                    complete = false
                    if (revChanged) revisionChanged = true
                    if (recFailure) recoverableFailure = true
                }
                continue
            }

            val request = snapshot.archivalRequest(attachment, target.row)
            var prepared = preparer.prepare(request)
            if (prepared.failure == "SOURCE_CHANGED") {
                val cachedPrepared = preparer.findPrepared(request)
                if (cachedPrepared != null) {
                    prepared = cachedPrepared
                } else if (sourceDigest.matches(hex64) && sourceDigest in remoteByDigest &&
                    !isRemoteRemoved(sourceDigest)) {
                    val staged = occurrenceStageFile(snapshot, sourceDigest, snapshot.exportName(attachment))
                    ensureParent(staged)
                    if (!staged.isFile || fullHash(staged) != sourceDigest) {
                        if (staged.exists()) staged.delete()
                        transport.restoreMedia(sourceDigest, staged)
                    }
                    prepared = preparer.prepare(request.copy(source = staged))
                }
            }
            collectPrepared(
                snapshot, target, prepared, sourceDigest,
                isRemoteRemoved, recordArchival, uploadTargets
            )?.let { (revChanged, recFailure) ->
                complete = false
                if (revChanged) revisionChanged = true
                if (recFailure) recoverableFailure = true
            }
        }

        val groups = uploadTargets.groupBy { it.prepared.sha256 }
        // Existing plaintext is not evidence of protected backup. Do not publish, remove or
        // overwrite a different representation in order to satisfy a new protection request.
        if (unprotected.any { it in remoteOnlyDigests || it in groups }) {
            return ArchivalSyncResult(false, keepPending = true, recoverableFailure = false, newlyReady = false)
        }
        // A remote-only and a newly supplied occurrence can resolve to the same
        // physical object. Verify that digest once, in the local group.
        remoteOnlyDigests.removeAll(groups.keys)
        val total = remoteOnlyDigests.size + groups.size
        // A cached upload cannot certify independent recovery. It must not prevent
        // unrelated files from transferring or lose their verified checkpoints.
        var limited = false
        var verified = 0
        if (verifyRemoteOnly) for (digest in remoteOnlyDigests) {
            currentCoroutineContext().ensureActive()
            try {
                if (!transport.verifiedMedia(digest)) transport.checkMedia(digest)
                verified++
            } catch (_: w2t.drive.ReadbackUnavailable) {
                limited = true
            }
        } else verified = remoteOnlyDigests.size
        onProgress(verified, total)

        for ((digest, group) in groups) {
            currentCoroutineContext().ensureActive()
            if (digest !in remoteByDigest) {
                val representative = group.first()
                transport.syncMedia(representative.prepared.file, digest, encrypted, representative.target.messageMillis)
            }
            if (encrypted && digest !in remoteByDigest) requireProtected(transport, digest)
            try {
                if (digest !in remoteByDigest || !transport.verifiedMedia(digest)) transport.checkMedia(digest)
            } catch (_: w2t.drive.ReadbackUnavailable) {
                limited = true
                continue
            }
            val records = recordsFor(snapshot, group)
            if (!recordArchival(snapshot.conversationId, snapshot.hash, records)) {
                revisionChanged = true
            }
            verified++
            onProgress(verified, total)
        }

        if (limited) throw w2t.drive.ReadbackUnavailable()
        val validDigests = snapshot.digests.size == snapshot.media.size && snapshot.digests.all { it.matches(hex64) }
        val eligible = complete && !revisionChanged && validDigests
        val outcome = if (eligible) publishVerified(snapshot.conversationId, snapshot.hash)
            else Library.PublishOutcome(committed = false, newlyReady = false)
        return ArchivalSyncResult(
            complete = outcome.committed,
            // A deliberate removal is terminal, not a reason to retry or recreate the object.
            keepPending = !outcome.committed && (eligible || revisionChanged || recoverableFailure || !validDigests),
            recoverableFailure = recoverableFailure,
            newlyReady = outcome.newlyReady
        )
    }

    suspend fun backupAttachment(
        chat: Snapshot,
        index: Int,
        encrypted: Boolean,
        transport: ArchivalTransport,
        preparer: ArchivalPreparerPort,
        recordArchival: (String, String, List<ArchivalRecord>) -> Boolean
    ): List<String> {
        val targets = chat.transferTargets(only = setOf(index))
        val uploadTargets = mutableListOf<PreparedTarget>()
        for (target in targets) {
            currentCoroutineContext().ensureActive()
            val prepared = preparer.prepare(chat.archivalRequest(target.attachment, target.row))
            if (prepared.sha256.length != 64 ||
                (prepared.outcome == MetadataOutcome.FAILED && prepared.failure in RECOVERABLE_FAILURES)) {
                recordArchival(chat.conversationId, chat.hash,
                    listOf(chat.archivalRecord(target.attachment, target.row, prepared)))
                throw IOException(prepared.failure ?: "PREPARATION_FAILED")
            }
            uploadTargets += PreparedTarget(target, prepared)
        }
        val groups = uploadTargets.groupBy { it.prepared.sha256 }
        val touchedDigests = linkedSetOf<String>()
        chat.sourceDigest(index).takeIf { it.matches(hex64) }?.let(touchedDigests::add)
        for ((digest, group) in groups) {
            currentCoroutineContext().ensureActive()
            val representative = group.first()
            transport.syncMedia(representative.prepared.file, digest, encrypted, representative.target.messageMillis)
            if (encrypted) requireProtected(transport, digest)
            transport.checkMedia(digest)
            val records = recordsFor(chat, group)
            recordArchival(chat.conversationId, chat.hash, records)
            touchedDigests += digest
        }
        return touchedDigests.toList()
    }

    private suspend fun requireProtected(transport: ArchivalTransport, digest: String) {
        val found = transport.inventory().filter { it.kind != "file" && it.file.sha256 == digest }
        check(found.singleOrNull()?.kind == "media") { "Media protection not verified" }
    }

    suspend fun resolveShare(
        chat: Snapshot,
        item: ShareItem,
        transport: ArchivalTransport?,
        preparer: ArchivalPreparerPort,
        acceptsTarget: (Snapshot, File) -> Boolean,
        occurrenceStageFile: (Snapshot, String, String) -> File
    ): File {
        require(item.attachment in chat.media.indices)
        require(item.message == null || chat.links.linked[item.message] == item.attachment)
        val file = chat.media[item.attachment]
        check(acceptsTarget(chat, file))
        val request = chat.archivalRequest(item.attachment, item.message)
        val target = chat.archivalTarget(item.attachment, item.message)
        target?.let {
            val durable = chat.pinnedOccurrence(it.digest)
            if (durable.isFile && fullHash(durable) == it.digest) return durable
        }
        val sourceDigest = chat.sourceDigest(item.attachment)
        val exportName = chat.exportName(item.attachment)

        fun intact(prepared: PreparedMedia): Boolean =
            (target == null || prepared.sha256 == target.digest) &&
                prepared.file.isFile && prepared.file.canRead() && prepared.file.length() == prepared.bytes &&
                fullHash(prepared.file) == prepared.sha256

        if (file.isFile) {
            if (target != null && fullHash(file) == target.digest) return file
            val prepared = preparer.prepare(request)
            if (prepared.failure == null || prepared.failure !in RECOVERABLE_FAILURES) {
                if (intact(prepared)) return prepared.file
            } else if (prepared.failure != "SOURCE_CHANGED") {
                throw IOException(prepared.failure)
            }
        }

        preparer.findPrepared(request)?.let { cached ->
            if (intact(cached)) return cached.file
        }

        if (target != null) {
            for (name in listOf(exportName, "repair-$exportName")) {
                val staged = occurrenceStageFile(chat, target.digest, name)
                if (staged.isFile && fullHash(staged) == target.digest) return staged
            }
        }

        val remoteTransport = checkNotNull(transport) { "Cloud drive is disconnected" }
        val remoteByDigest = remoteTransport.inventory().filter { it.kind != "file" }.associateBy { it.file.sha256 }
        val remote = candidateDigests(chat, item.attachment, item.message, request, target?.digest, sourceDigest)
            .firstOrNull { it in remoteByDigest }
            ?: throw IllegalStateException("No recoverable object for this occurrence")

        // Never overwrite an existing local file that holds another occurrence's artifact.
        var destination = if (!file.exists() && chat.isCanonical(item.attachment, item.message)) file
            else occurrenceStageFile(chat, remote, exportName)
        if (destination.exists() && (!destination.isFile || fullHash(destination) != remote)) {
            // Preserve the suspect file for any other reader. Repair into a separate bounded slot.
            destination = occurrenceStageFile(chat, remote, "repair-$exportName")
        }
        ensureParent(destination)
        if (!destination.exists()) remoteTransport.restoreMedia(remote, destination)
        check(destination.isFile && fullHash(destination) == remote)
        if (remote == target?.digest) return destination
        val prepared = preparer.prepare(request.copy(source = destination))
        if (prepared.failure in RECOVERABLE_FAILURES) throw IOException(prepared.failure)
        check(intact(prepared))
        return prepared.file
    }

    suspend fun restoreForViewing(
        chat: Snapshot,
        index: Int,
        message: Int?,
        transport: ArchivalTransport,
        acceptsTarget: (Snapshot, File) -> Boolean
    ) {
        require(message == null || chat.links.linked[message] == index)
        val file = chat.media[index]
        check(acceptsTarget(chat, file))
        if (file.exists()) {
            val digest = fullHash(file)
            check(digest == chat.sourceDigest(index) || digest == chat.mediaDigest(index, message))
            return
        }
        ensureParent(file)
        val request = chat.archivalRequest(index, message)
        val target = chat.archivalTarget(index, message)
        val sourceDigest = chat.sourceDigest(index)
        val remoteByDigest = transport.inventory().filter { it.kind != "file" }.associateBy { it.file.sha256 }
        val remote = candidateDigests(chat, index, message, request, target?.digest, sourceDigest)
            .firstOrNull { it in remoteByDigest }
            ?: throw IllegalStateException("No recoverable object for this occurrence")
        if (!file.exists()) transport.restoreMedia(remote, file)
        check(acceptsTarget(chat, file) && fullHash(file) == remote)
    }

    private fun candidateDigests(
        chat: Snapshot,
        attachment: Int,
        message: Int?,
        request: PrepareRequest,
        targetDigest: String?,
        sourceDigest: String
    ): List<String> {
        val zone = runCatching { ZoneId.of(request.zone) }.getOrDefault(ZoneId.systemDefault())
        val occ = chat.occurrence(attachment, message)
        val compatibleKnown = request.known
            .filter { isCompatibleArtifact(it, request, zone) }
            .map { it.sha256 }
        return buildList {
            targetDigest?.takeIf { it.matches(hex64) }?.let(::add)
            occ?.archival?.takeIf { it.matches(hex64) && it == sourceDigest }?.let(::add)
            addAll(compatibleKnown)
            if (chat.isCanonical(attachment, message)) {
                chat.archivalDigest(attachment).takeIf { it.matches(hex64) }?.let(::add)
            }
            sourceDigest.takeIf { it.matches(hex64) }?.let(::add)
        }.distinct()
    }

    private fun verifiedRemoteDigest(
        snapshot: Snapshot, target: TransferTarget, sourceDigest: String
    ): String? {
        snapshot.archivalTarget(target.attachment, target.row)?.let { return it.digest }
        val occ = snapshot.occurrence(target.attachment, target.row)
        if (occ != null) {
            if ((occ.verified || occ.outcome == MetadataOutcome.UNSUPPORTED.name) &&
                occ.outcome != MetadataOutcome.FAILED.name &&
                occ.archival.matches(hex64)) {
                return occ.archival
            }
            return null
        }
        if (snapshot.archivalOccurrences.isEmpty() && snapshot.isCanonical(target.attachment, target.row)) {
            return snapshot.archivalDigest(target.attachment).takeIf { it.matches(hex64) }
                ?: sourceDigest.takeIf { it.matches(hex64) }
        }
        return null
    }

    private fun collectPrepared(
        snapshot: Snapshot,
        target: TransferTarget,
        prepared: PreparedMedia,
        sourceDigest: String,
        isRemoteRemoved: (String) -> Boolean,
        recordArchival: (String, String, List<ArchivalRecord>) -> Boolean,
        uploadTargets: MutableList<PreparedTarget>
    ): Pair<Boolean, Boolean>? {
        val digest = prepared.sha256
        if (digest.length != 64 ||
            (prepared.outcome == MetadataOutcome.FAILED && prepared.failure in RECOVERABLE_FAILURES)) {
            val revChanged = !recordArchival(snapshot.conversationId, snapshot.hash,
                listOf(snapshot.archivalRecord(target.attachment, target.row, prepared)))
            return revChanged to true
        }
        if (isRemoteRemoved(sourceDigest) || isRemoteRemoved(digest)) {
            return false to false
        }
        uploadTargets += PreparedTarget(target, prepared)
        return null
    }

    private fun ensureParent(file: File) {
        val parent = file.absoluteFile.parentFile ?: return
        check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
    }

    internal fun boundPreparer(app: android.content.Context): ArchivalPreparerPort {
        val preparer = ArchiveMediaPreparer(app)
        return object : ArchivalPreparerPort {
            override fun prepare(request: PrepareRequest) = preparer.prepare(request)
            override fun findPrepared(request: PrepareRequest) = preparer.findPrepared(request)
        }
    }
}
