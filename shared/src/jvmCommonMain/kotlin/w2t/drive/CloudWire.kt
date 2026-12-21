package w2t.drive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File

/** Only a direct refusal of SendMessage qualifies. Timeouts and async failures remain uncertain. */
class SubmissionRefused(val seconds: Int?) : java.io.IOException()

data class CloudDrive(val account: Long, val chatId: Long, val marker: String)

sealed interface Discovery {
    data object Missing : Discovery
    data object Ambiguous : Discovery
    data object Inaccessible : Discovery
    data class Found(val drive: CloudDrive) : Discovery
}

/**
 * Raw, opt-in TDLib boundary. Failed or incomplete lookups throw and never imply Missing.
 * The caller authenticates the marker before use and owns the durable, account-wide write policy.
 * TelegramException carries server waits on immediate and asynchronous failures.
 */
interface CloudWire {
    suspend fun account(): Long
    suspend fun discover(account: Long): Discovery
    suspend fun create(account: Long, marker: String): CloudDrive
    suspend fun verify(drive: CloudDrive)
    suspend fun remove(drive: CloudDrive, document: RemoteDocument): Unit = error("Deletion unsupported")
    suspend fun documents(drive: CloudDrive): List<RemoteDocument>
    suspend fun send(
        drive: CloudDrive,
        file: File,
        caption: String,
        onPending: suspend (Long) -> Unit,
        progress: (Long, Long) -> Unit
    ): RemoteDocument
    suspend fun range(drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int): ByteArray =
        error("Range unsupported")
    suspend fun download(
        drive: CloudDrive,
        document: RemoteDocument,
        target: File,
        progress: (Long, Long) -> Unit
    )
}
