package w2t.recovery

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import w2t.archive.CloudChatVault
import w2t.cloud.CloudDocuments
import w2t.local.Library

/** Only call after explicit confirmation of the entire retained chat library. */
internal class CloudChats(
    context: Context,
    private val documents: CloudDocuments,
    private val driveId: String
) {
    private val app = context.applicationContext

    /** Returns the number of new immutable documents, including the generation commit. */
    suspend fun backup(password: CharArray): Int = withContext(Dispatchers.IO) {
        val source = File(app.noBackupFilesDir, "library")
        val scratch = File(app.noBackupFilesDir, "cloud-chat-ciphertext")
        val roots = runInterruptible { snapshotRoots(source) }
        CloudChatVault(documents, driveId, scratch).backup(source, roots, password)
    }

    /** Only add fully authenticated, parsed records. Existing local snapshots are never replaced. */
    suspend fun restore(password: CharArray): Int = withContext(Dispatchers.IO) {
        val work = RecoveryWork(app)
        try {
            work.start()
            val plan = work.restoreCloud(documents, driveId, password)
            currentCoroutineContext().ensureActive()
            if (plan.additions.isNotEmpty()) work.merge(plan)
            plan.additions.size
        } finally {
            work.close()
        }
    }

    /**
     * Map each retained directory to its durable conversation identity. Merge history lives
     * inside the conversation directory, so one directory is one archive root.
     */
    private fun snapshotRoots(source: File): Map<String, String> {
        val library = Library(app)
        val records = library.records().sortedBy { it.created }
        check(records.isNotEmpty() && records.size == requireNotNull(source.listFiles()).size)
        return records.associate { record ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val next = library.open(record)
            check(next.media.size == record.meta.getJSONArray("media").length())
            val allowed = (next.media + next.transcript + File(next.dir, "record.json")).toSet()
            val actual = next.dir.walkTopDown().onEnter { it.name != ".w2t-pages" }
                .onFail { _, e -> throw e }.filter { it.isFile }.toSet()
            // Do not silently include a raw export or unrelated file in a retained directory.
            check(actual == allowed)
            record.dir.name to record.conversationId
        }
    }
}
