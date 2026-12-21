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
        publishVerified: (String, String) -> Library.PublishOutcome,
        onProgress: (verified: Int, total: Int) -> Unit = { _, _ -> }
    ): ArchivalSyncResult {
        val targets = snapshot.transferTargets()
        if (targets.isEmpty()) {
            val outcome = if (snapshot.digests.size == snapshot.media.size && snapshot.digests.all { it.length == 64 }) {
                publishVerified(snapshot.conversationId, snapshot.hash)
            } else Library.PublishOutcome(committed = true, newlyReady = false)
            return ArchivalSyncResult(
                complete = outcome.committed,
                keepPending = !outcome.committed,
                recoverableFailure = false,
                newlyReady = outcome.newlyReady
            )
        }

        val inventory = transport.inventory()
        val remoteByDigest = inventory.filter { it.kind != "file" }.associateBy { it.file.sha256 }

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
        val total = remoteOnlyDigests.size + groups.size
        var verified = remoteOnlyDigests.size
        onProgress(verified, total)

        for ((digest, group) in groups) {
            currentCoroutineContext().ensureActive()
            if (digest !in remoteByDigest) {
                val representative = group.first()
                transport.syncMedia(representative.prepared.file, digest, encrypted, representative.target.messageMillis)
                transport.checkMedia(digest)
            }
            val records = group.map { snapshot.archivalRecord(it.target.attachment, it.target.row, it.prepared) }
            if (!recordArchival(snapshot.conversationId, snapshot.hash, records)) {
                revisionChanged = true
            }
            verified++
            onProgress(verified, total)
        }

        var newlyReady = false
        if (complete && !revisionChanged &&
            snapshot.digests.size == snapshot.media.size &&
            snapshot.digests.all { it.matches(hex64) }) {
            val outcome = publishVerified(snapshot.conversationId, snapshot.hash)
            if (!outcome.committed) revisionChanged = true
            newlyReady = outcome.newlyReady
        }
        return ArchivalSyncResult(
            complete = complete && !revisionChanged,
            keepPending = revisionChanged || recoverableFailure,
            recoverableFailure = recoverableFailure,
            newlyReady = newlyReady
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
            transport.checkMedia(digest)
            val records = group.map { chat.archivalRecord(it.target.attachment, it.target.row, it.prepared) }
            recordArchival(chat.conversationId, chat.hash, records)
            touchedDigests += digest
        }
        return touchedDigests.toList()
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
        val file = chat.media[item.attachment]
        check(acceptsTarget(chat, file))
        val request = chat.archivalRequest(item.attachment, item.message)
        val target = chat.archivalTarget(item.attachment, item.message)
        val sourceDigest = chat.sourceDigest(item.attachment)
        val exportName = chat.exportName(item.attachment)

        if (file.isFile) {
            val prepared = preparer.prepare(request)
            if (prepared.failure == null || prepared.failure !in RECOVERABLE_FAILURES) {
                if (prepared.file.isFile && prepared.file.canRead()) return prepared.file
            } else if (prepared.failure != "SOURCE_CHANGED") {
                throw IOException(prepared.failure)
            }
        }

        preparer.findPrepared(request)?.let { cached ->
            if (cached.file.isFile && cached.file.canRead()) return cached.file
        }

        if (target != null) {
            val staged = occurrenceStageFile(chat, target.digest, exportName)
            if (staged.isFile && fullHash(staged) == target.digest) {
                val prepared = preparer.prepare(request.copy(source = staged))
                if (prepared.failure == null || prepared.failure !in RECOVERABLE_FAILURES) {
                    if (prepared.file.isFile && prepared.file.canRead()) return prepared.file
                }
            }
        }

        val remoteTransport = checkNotNull(transport) { "Cloud drive is disconnected" }
        val remoteByDigest = remoteTransport.inventory().filter { it.kind != "file" }.associateBy { it.file.sha256 }
        val remote = candidateDigests(chat, item.attachment, item.message, request, target?.digest, sourceDigest)
            .firstOrNull { it in remoteByDigest }
            ?: throw IllegalStateException("No recoverable object for this occurrence")

        // Never overwrite an existing local file that holds another occurrence's artifact.
        val destination = if (!file.exists()) file else occurrenceStageFile(chat, remote, exportName)
        ensureParent(destination)
        if (!destination.isFile || fullHash(destination) != remote) {
            if (!destination.exists()) remoteTransport.restoreMedia(remote, destination)
        }
        check(fullHash(destination) == remote)
        val prepared = preparer.prepare(request.copy(source = destination))
        if (prepared.failure in RECOVERABLE_FAILURES) throw IOException(prepared.failure)
        check(prepared.file.isFile && prepared.file.canRead())
        return prepared.file
    }

    suspend fun restoreForViewing(
        chat: Snapshot,
        index: Int,
        message: Int?,
        transport: ArchivalTransport,
        acceptsTarget: (Snapshot, File) -> Boolean
    ) {
        val file = chat.media[index]
        check(acceptsTarget(chat, file))
        if (file.exists()) return
        ensureParent(file)
        val request = chat.archivalRequest(index, message)
        val target = chat.archivalTarget(index, message)
        val sourceDigest = chat.sourceDigest(index)
        val remoteByDigest = transport.inventory().filter { it.kind != "file" }.associateBy { it.file.sha256 }
        val remote = candidateDigests(chat, index, message, request, target?.digest, sourceDigest)
            .firstOrNull { it in remoteByDigest }
            ?: throw IllegalStateException("No recoverable object for this occurrence")
        if (!file.exists()) transport.restoreMedia(remote, file)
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
