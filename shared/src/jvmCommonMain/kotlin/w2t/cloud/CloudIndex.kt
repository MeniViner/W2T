package w2t.cloud

import com.drdisagree.teledrive.core.common.*
import com.drdisagree.teledrive.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Plaintext metadata only lives in the unlocked session. Relocking invalidates late results. */
class CloudIndex : SyncRepository {
    val connection = MutableStateFlow(com.drdisagree.teledrive.core.telegram.TelegramConnectionState.CONNECTING)
    private val lock = Mutex()
    private var bound: BoundDrive? = null
    private val rows = MutableStateFlow<List<CloudFile>?>(null)
    val files = rows.asStateFlow()
    override val syncing = MutableStateFlow(false)
    override val indexedSoFar = files.map { it?.size ?: 0 }
    override val lockedFileCounts = flowOf(emptyMap<Long,Int>())

    @Synchronized fun attach(drive: BoundDrive, snapshot: List<CloudFile>) {
        bound = drive
        rows.value = snapshot
    }
    @Synchronized fun detach() {
        bound = null
        rows.value = null
    }

    override suspend fun fullResync(): AppResult<SyncStats> = lock.withLock {
        val drive = synchronized(this) { bound } ?: return AppResult.Failure(AppError.AuthenticationRequired)
        syncing.value = true
        try {
            val fresh = withContext(Dispatchers.IO) { drive.files() }
            synchronized(this) {
                if (drive !== bound) return AppResult.Failure(AppError.AuthenticationRequired)
                val before = rows.value.orEmpty().associateBy { it.label }
                val now = fresh.associateBy { it.label }
                val stats = SyncStats((now.keys - before.keys).size,
                    now.count { (k,v) -> k in before && before[k] != v }, (before.keys - now.keys).size)
                rows.value = fresh
                AppResult.Success(stats)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppResult.Failure(AppError.NetworkUnavailable) }
        finally { syncing.value = false }
    }
    override suspend fun incrementalSync() = fullResync()
    override suspend fun syncOnStart() = fullResync()
    override suspend fun catchUpWithRemote() = fullResync()
    override suspend fun followRemoteChanges() = Unit
}
