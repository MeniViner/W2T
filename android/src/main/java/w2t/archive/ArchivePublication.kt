package w2t.archive

import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import w2t.cloud.CloudDocuments
import w2t.cloud.WritePaused

private fun Exception.isServerWait() = this is WritePaused || (this is TelegramException && isRateLimit)

/** Send once, then reconcile a possibly accepted send by reading independent bytes. */
internal suspend fun CloudDocuments.writeAndVerify(label: String, bytes: ByteArray, scratch: File, index: Boolean = false) {
    val staged = File(scratch, "archive-send-${UUID.randomUUID()}.tmp")
    try {
        staged.writeBytes(bytes)
        verifyStaged(label, staged, scratch, index, streamed = false)
    } finally {
        staged.delete()
    }
}

internal suspend fun CloudDocuments.verifyStaged(label: String, staged: File, scratch: File, index: Boolean, streamed: Boolean) {
    val readback = File(scratch, "archive-read-${UUID.randomUUID()}.tmp")
    try {
        val sendError = try {
            when {
                index -> uploadIndex(label, staged)
                streamed -> uploadStreamedTranscript(label, staged)
                else -> uploadTranscript(label, staged)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isServerWait()) throw e
            e
        }
        try {
            readBack(label, readback)
            check(readback.length() == staged.length() && w2t.cloud.fullHash(readback) == label) {
                "Archive read-back does not match"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The drain loop needs the deadline even if the preceding send timed out.
            if (e.isServerWait()) {
                if (sendError != null && sendError !== e) e.addSuppressed(sendError)
                throw e
            }
            if (sendError != null) {
                if (sendError !== e) sendError.addSuppressed(e)
                throw sendError
            }
            throw e
        }
    } finally {
        readback.delete()
    }
}

/** Commit the discoverable index only after the current transcript is independently verified. */
internal suspend fun publishArchive(
    archive: TranscriptArchive,
    index: ConversationIndex,
    source: TranscriptArchive.Source,
    acceptsPrevious: (String?) -> Boolean = { true },
    checkpoint: (String) -> Unit = {},
    isCurrent: suspend () -> Boolean
): String? {
    if (!isCurrent()) return null
    if (index.catalog().blocked(source.snapshot.conversationId) || !isCurrent()) return null
    val label = archive.backup(source, index::noteTranscript) ?: return null
    if (!isCurrent()) return null
    checkpoint(label)
    return label.takeIf { index.register(source.snapshot.conversationId, label, isCurrent, acceptsPrevious) &&
        isCurrent() }
}

/** Final publication used by automatic backup and the two-device archive test. */
internal suspend fun publishCommittedArchive(
    library: w2t.local.Library,
    archive: TranscriptArchive,
    index: ConversationIndex,
    id: String,
    revision: String,
    scope: String,
    expectedTranscript: File? = null,
    proof: suspend (String) -> String?,
    checkpoint: (String, String) -> Unit,
    isCurrentAccount: () -> Boolean
): w2t.local.Library.PublishOutcome {
    val incomplete = w2t.local.Library.PublishOutcome(false, false)
    val source = library.captureForArchive(id, revision, expectedTranscript) ?: return incomplete
    val capturedRevision = digestArchiveBytes(source.recordText.toByteArray())
    val prior = library.remoteLabel(id)
    val meta = org.json.JSONObject(source.recordText)
    val receipts = linkedMapOf<String, String>()
    for (digest in requiredObjects(meta)) receipts[digest] = proof(digest) ?: return incomplete
    val portable = if (receipts.isEmpty()) source else {
        meta.put("archiveObjects", org.json.JSONObject(receipts))
        source.copy(recordText = meta.toString())
    }
    val label = publishArchive(archive, index, portable, { it == prior }, { checkpoint(capturedRevision, it) }) {
        isCurrentAccount() && library.currentPublicationRevision(id) == capturedRevision &&
            receipts.all { (digest, identity) -> proof(digest) == identity }
    } ?: return incomplete
    return library.publishVerified(id, revision, scope, capturedRevision, label, isCurrentAccount)
}
