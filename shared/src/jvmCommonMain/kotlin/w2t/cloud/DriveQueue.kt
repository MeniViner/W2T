package w2t.cloud

import com.drdisagree.teledrive.core.common.*
import com.drdisagree.teledrive.core.crypto.StreamCrypto
import com.drdisagree.teledrive.domain.model.*
import com.drdisagree.teledrive.domain.repository.FileRepository
import com.drdisagree.teledrive.domain.repository.TransferRepository
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Only explicit actions can queue work. Every process restart requires an unlocked drive and resume. */
class DriveQueue(private val files: FileRepository) : TransferRepository {
    override val automaticImports = false

    @Serializable
    private data class Row(
        val id: String, val incoming: Boolean, val source: String, val name: String,
        val size: Long, val created: Long = System.currentTimeMillis(),
        val updated: Long = created, val bytes: Long = 0, val state: String = "QUEUED",
        val expected: String
    ) {
        fun task() = TransferTask(
            id, if (incoming) TransferType.DOWNLOAD else TransferType.UPLOAD,
            if (incoming) null else source, name, size, bytes, TransferState.valueOf(state),
            0, null, 0, createdAt = created, updatedAt = updated,
            completedAt = updated.takeIf { state == "COMPLETED" }
        )
    }

    private class Session(val drive: BoundDrive, val dir: File, val key: ByteArray) {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val journal = File(dir, "transfers.bin")
        val drain = Mutex()
        var active: Pair<String,Job>? = null
        fun save(rows: List<Row>) {
            val data = StreamCrypto().encryptBytes(key, Json.encodeToString(rows).toByteArray())
            val temp = File(dir,"transfers.tmp")
            FileOutputStream(temp).use { it.write(data); it.fd.sync() }
            Files.move(temp.toPath(), journal.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        }
    }

    private val rows = MutableStateFlow<List<Row>>(emptyList())
    private val lock = Mutex()
    @Volatile private var current: Session? = null
    val tasks = rows.map { list -> list.map { it.task() } }

    suspend fun attach(drive: BoundDrive, directory: File, key: ByteArray) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(current == null)
            val session = Session(drive, directory, key.copyOf())
            val restored = if (session.journal.exists()) {
                Json.decodeFromString<List<Row>>(StreamCrypto().decryptBytes(key, session.journal.readBytes()).decodeToString())
            } else emptyList()
            rows.value = restored.map { if (it.task().state.isActive) it.copy(state="PAUSED") else it }
            current = session
        }
    }

    suspend fun detach() = lock.withLock {
        current?.let { it.scope.cancel(); it.key.fill(0); it.drive.close() }
        current = null
        rows.value = emptyList()
    }

    private suspend fun mutate(session: Session, change: (List<Row>) -> List<Row>) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                check(current === session)
                val updated = change(rows.value)
                session.save(updated)
                rows.value = updated
            }
        }

    private suspend fun enqueue(session: Session, row: Row): AppResult<String> {
        var id = row.id
        mutate(session) { old ->
            val duplicate = old.firstOrNull { it.source == row.source && it.incoming == row.incoming &&
                it.expected == row.expected && !it.task().state.isTerminal }
            if (duplicate != null) { id = duplicate.id; old } else old + row
        }
        run(session)
        return AppResult.Success(id)
    }

    override suspend fun enqueueUpload(fileId: String, priority: Int) = enqueueLocal(fileId, null)

    suspend fun enqueueFolderUpload(expectedDrive: BoundDrive, fileId: String) = enqueueLocal(fileId, expectedDrive)

    private suspend fun enqueueLocal(fileId: String, expectedDrive: BoundDrive?): AppResult<String> = withContext(Dispatchers.IO) {
        val session = current ?: return@withContext AppResult.Failure(AppError.AuthenticationRequired)
        if (expectedDrive != null && session.drive !== expectedDrive) {
            return@withContext AppResult.Failure(AppError.AuthenticationRequired)
        }
        val file = files.getFile(fileId) ?: return@withContext AppResult.Failure(AppError.NotFound)
        val source = file.localPath?.let(::File) ?: return@withContext AppResult.Failure(AppError.NoLocalCopy)
        enqueue(session, Row(UUID.randomUUID().toString(), false, fileId, file.name, source.length(), expected=fullHash(source)))
    }

    override suspend fun enqueueDownload(fileId: String, priority: Int): AppResult<String> = withContext(Dispatchers.IO) {
        val session = current ?: return@withContext AppResult.Failure(AppError.AuthenticationRequired)
        val file = session.drive.files().singleOrNull { it.label == fileId }
            ?: return@withContext AppResult.Failure(AppError.NoRemoteCopy)
        enqueue(session, Row(UUID.randomUUID().toString(), true, file.label, file.name, file.bytes, expected=file.sha256))
    }

    private fun run(s: Session) {
        s.scope.launch {
            s.drain.withLock {
                while (isActive && current === s) {
                    val row = rows.value.firstOrNull { it.state == "QUEUED" } ?: break
                    val worker = launch(start=CoroutineStart.LAZY) { transfer(s, row) }
                    lock.withLock {
                        if (current === s && rows.value.contains(row)) {
                            s.active = row.id to worker
                            worker.start()
                        } else worker.cancel()
                    }
                    worker.join()
                    lock.withLock { s.active = null }
                }
            }
        }
    }

    private suspend fun transfer(s: Session, row: Row) {
        suspend fun mark(state: String) = mutate(s) { list -> list.map {
            if (it.id != row.id || it.state !in setOf("QUEUED","RUNNING")) it
            else it.copy(state=state, updated=System.currentTimeMillis(), bytes=if(state=="COMPLETED") it.size else 0)
        } }
        val progress: (Long,Long) -> Unit = { done,total ->
            if (current === s) rows.update { list -> list.map {
                if (it.id != row.id || it.state != "RUNNING") it else
                    it.copy(bytes=(row.size * (done.toDouble() / total.coerceAtLeast(1))).toLong().coerceIn(0, row.size))
            } }
        }
        try {
            mark("RUNNING")
            if (row.incoming) {
                val tmp = Files.createTempDirectory(s.dir.toPath(), "restore-").toFile()
                try {
                    val target = File(tmp, "payload")
                    val verified = s.drive.downloadFile(row.source, target, progress)
                    check(verified.sha256 == row.expected)
                    currentCoroutineContext().ensureActive()
                    val local = files.importLocalFile(target.path, null, row.name).getOrNull() ?: error("Import failed")
                    check(fullHash(File(requireNotNull(local.localPath))) == row.expected)
                } finally { tmp.deleteRecursively() }
            } else {
                val source = File(requireNotNull(files.getFile(row.source)?.localPath))
                check(fullHash(source) == row.expected)
                s.drive.uploadFile(row.name, source, progress)
            }
            mark("COMPLETED")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            mark(if (e is WritePaused || e is UncertainWrite) "PAUSED" else "FAILED")
        }
    }

    private suspend fun change(id: String?, state: String, from: Set<String>) {
        val s = current ?: return
        mutate(s) { list -> list.map {
            if ((id == null || it.id == id) && it.state in from) {
                if (s.active?.first == it.id) s.active?.second?.cancel()
                it.copy(state=state, updated=System.currentTimeMillis())
            } else it
        } }
        if (state == "QUEUED") run(s)
    }

    override suspend fun pause(id: String) = change(id,"PAUSED",setOf("QUEUED","RUNNING"))
    override suspend fun resume(id: String) = change(id,"QUEUED",setOf("PAUSED"))
    override suspend fun retry(id: String) = change(id,"QUEUED",setOf("FAILED"))
    override suspend fun cancel(id: String) = change(id,"CANCELLED",setOf("QUEUED","RUNNING","PAUSED","FAILED"))
    override suspend fun cancelForFiles(fileIds: List<String>) {
        rows.value.filter { it.source in fileIds }.forEach { cancel(it.id) }
    }
    override suspend fun pauseAll(chatId: Long?) = change(null,"PAUSED",setOf("QUEUED","RUNNING"))
    override suspend fun resumeAll(chatId: Long?) = change(null,"QUEUED",setOf("PAUSED"))
    override suspend fun cancelAll(chatId: Long?) = change(null,"CANCELLED",setOf("QUEUED","RUNNING","PAUSED","FAILED"))
    override suspend fun clearFinished(chatId: Long?) {
        current?.let { s -> mutate(s) { list -> list.filterNot { it.state in setOf("COMPLETED","CANCELLED") } } }
    }
    override fun observeSection(section: TransferSection, limit: Int, chatId: Long?) = tasks.map { all ->
        all.filter { when(section) {
            TransferSection.ACTIVE -> it.state.isActive
            TransferSection.PAUSED -> it.state == TransferState.PAUSED
            TransferSection.FAILED -> it.state == TransferState.FAILED
            TransferSection.COMPLETED -> it.state == TransferState.COMPLETED || it.state == TransferState.CANCELLED
        } }.takeLast(limit)
    }
    override fun observeSectionCount(section: TransferSection, chatId: Long?) =
        observeSection(section,Int.MAX_VALUE,chatId).map { it.size }
    override fun observeActiveCount(chatId: Long?) = observeSectionCount(TransferSection.ACTIVE,chatId)
    override fun observeActiveForFile(fileId: String) = tasks.map { all -> all.firstOrNull { it.fileId == fileId && it.state.isActive } }
    override fun observeActiveDownloads() = tasks.map { list -> list.filter { it.type.isIncoming && it.state.isActive } }
    override suspend fun recoverOrphanedTransfers() = Unit
    override suspend fun enqueuePendingUploads() = AppResult.Failure(AppError.UnsupportedOperation())
    override suspend fun enqueueBackupBatch(fileIds: List<String>, sessionId: String) = AppResult.Failure(AppError.UnsupportedOperation())
}
