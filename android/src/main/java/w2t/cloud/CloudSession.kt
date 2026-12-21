package w2t.cloud

import android.app.Application
import android.util.AtomicFile
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.crypto.KeystoreManager
import com.drdisagree.teledrive.domain.repository.FileRepository
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import w2t.account.AccountSession
import w2t.account.Authenticated
import w2t.archive.TranscriptArchive
import w2t.archive.ConversationIndex
import w2t.drive.*
import w2t.recovery.CloudChats
import w2t.local.Snapshot
import w2t.local.Library
import w2t.local.messageFor
import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/** One message-to-media occurrence that must be shared, uploaded or saved. */
internal data class ShareItem(val attachment: Int, val message: Int? = null)

internal class CloudSession(private val app: Application) : AndroidViewModel(app), KoinComponent {
    val queue by inject<DriveQueue>()
    val files by inject<FileRepository>()
    val folders = FolderMonitor(this)
    var bound by mutableStateOf<BoundDrive?>(null)
        private set
    var driveName by mutableStateOf("")
        private set
    var found by mutableStateOf<Discovery?>(null)
        private set
    val index by inject<CloudIndex>()
    var busy by mutableStateOf(false)
        private set
    var status by mutableIntStateOf(0)
        private set
    private var source: AccountSession? = null
    @Volatile private var active: Authenticated? = null
    private var job: Job? = null
    private var writes: AccountWrites? = null
    private val prefs = app.getSharedPreferences("media-sync",0)
    private val mediaLock = Mutex()
    private var mediaJob: Job? = null
    private var retryOnReconnect = false
    var encryptMedia by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var passwordRequired by mutableStateOf(false)
        private set
    val trash by inject<com.drdisagree.teledrive.domain.repository.TrashRepository>()
    var currentUpload by mutableStateOf<String?>(null)
        private set
    var verifiedCount by mutableIntStateOf(0)
        private set
    var totalCount by mutableIntStateOf(0)
        private set
    var failedMedia by mutableStateOf(false)
        private set
    var syncingMedia by mutableStateOf(false)
        private set
    var errorCode by mutableIntStateOf(0)
        private set

    // Transcript archive for automatic conversation metadata backup (standard archive mode: no password)
    private var transcriptArchive: TranscriptArchive? = null
    private var conversationIndex: ConversationIndex? = null
    private val transcriptLock = Mutex()
    private fun scopeId(drive: BoundDrive) = scopeId(drive.drive)
    private fun scopeId(drive: CloudDrive) =
        MessageDigest.getInstance("SHA-256").digest("${drive.account}:${drive.chatId}:${drive.marker}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun setEncryption(enabled: Boolean) {
        val drive = bound ?: return
        check(!enabled || drive.canEncrypt)
        prefs.edit().putBoolean("protect/" + scopeId(drive),enabled).apply()
        encryptMedia = enabled
    }

    fun enableEncryption(pass: CharArray) = work(pass, R.string.chat_unlock_failed) {
        val drive = checkNotNull(bound)
        mediaLock.withLock {
            withContext(Dispatchers.IO) { drive.protect(pass) }
            rememberKey(drive)
            setEncryption(true)
        }
    }

    suspend fun inventory(drive: BoundDrive): List<BackupObject> = withContext(Dispatchers.IO) {
        mediaLock.withLock {
            check(bound === drive && alive())
            drive.inventory().also { check(bound === drive && alive()) }
        }
    }

    suspend fun readBackup(drive: BoundDrive, item: BackupObject, file: File) = withContext(Dispatchers.IO) {
        mediaLock.withLock {
            check(bound === drive && alive())
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            if (!file.isFile) {
                if (item.kind == "file") drive.downloadFile(item.file.label,file)
                else drive.restoreMedia(item.file.sha256,file)
            }
            check(bound === drive && alive() && fullHash(file) == item.file.sha256)
        }
    }

    suspend fun removeBackups(drive: BoundDrive, items: List<BackupObject>) = viewModelScope.async {
        check(!busy && !syncingMedia && bound === drive)
        busy = true
        try {
            withContext(Dispatchers.IO) {
                mediaLock.withLock {
                    val scope = scopeId(drive)
                    for (item in items.distinctBy { it.messageId }) {
                        check(bound === drive && alive())
                        // A deleted backup can be shared by several chats. Revoke cache eligibility first.
                        val changes = prefs.edit()
                        if (item.kind != "file") {
                            val library = Library(app)
                            for (record in library.records()) {
                                val owned = (record.digests() + record.archival()).any { it == item.file.sha256 }
                                if (owned) {
                                    library.preserveLocal(record,item.file.sha256)
                                    changes.remove("verified/${record.conversationId}")
                                }
                            }
                            changes.putBoolean("removed/$scope/${item.file.sha256}",true)
                        }
                        check(changes.commit())
                        drive.remove(item)
                    }
                }
            }
        } finally {
            busy = false
            revision++
        }
    }.await()

    fun backupStatus(id: String): Int {
        val drive = bound
        val binding = drive?.let { scopeId(it) } ?: prefs.getString("binding",null)
        return when {
            binding != null && prefs.getString("verified/$id",null) == binding -> R.string.backup_ready
            currentUpload == id -> R.string.backup_syncing
            drive == null && busy -> R.string.w_connecting
            drive == null && found == Discovery.Ambiguous -> R.string.cloud_drive_ambiguous
            drive == null && found == Discovery.Inaccessible -> R.string.cloud_drive_denied
            drive == null && status != 0 -> status
            drive == null && (passwordRequired || found is Discovery.Found) -> R.string.cloud_drive_unlock
            drive == null -> {
                // "Local only" only when this conversation has no queued or pre-setup work.
                val queued = prefs.contains("before-setup/$id") ||
                    prefs.all.keys.any { it.startsWith("pending/") && it.endsWith("/$id") }
                if (binding == null && !prefs.getBoolean("configured", false) && !queued) {
                    R.string.w_local
                } else R.string.backup_waiting
            }
            failedMedia && prefs.contains("pending/$binding/$id") -> R.string.chat_upload_failed
            prefs.contains("pending/$binding/$id") -> R.string.w_queued
            else -> R.string.w_unverified
        }
    }

    fun autoSync(chat: Snapshot) {
        val drive = bound
        if (drive != null) {
            enqueue(chat, drive)
        } else if (!prefs.getBoolean("configured",false)) {
            prefs.edit().putBoolean("before-setup/${chat.conversationId}",true).apply()
        } else {
            val scope = prefs.getString("binding",null) ?: return
            val id = "pending/$scope/${chat.conversationId}"
            prefs.edit().putBoolean(id,true).putBoolean("secure/$id",
                prefs.getBoolean("secure/$id",false) || prefs.getBoolean("protect/$scope",true)).apply()
        }
    }

    fun enqueue(chat: Snapshot, target: BoundDrive? = bound) {
        val drive = target ?: return
        if (!chat.saved || !alive() || bound !== drive) return
        val id = "pending/" + scopeId(drive) + "/" + chat.conversationId
        prefs.edit().putBoolean(id,true).putBoolean("secure/$id",encryptMedia || prefs.getBoolean("secure/$id",false)).apply()
        drain(drive)
    }

    private fun transport(drive: BoundDrive): ArchivalTransport = object : ArchivalTransport {
        override suspend fun inventory(): List<BackupObject> = mediaLock.withLock {
            check(bound === drive && alive())
            drive.inventory().also { check(bound === drive && alive()) }
        }
        override suspend fun syncMedia(source: File, digest: String, encrypted: Boolean, originalMillis: Long?) =
            mediaLock.withLock {
                check(bound === drive && alive())
                drive.syncMedia(source, digest, encrypted, originalMillis)
            }
        override suspend fun checkMedia(digest: String) = mediaLock.withLock {
            check(bound === drive && alive())
            drive.checkMedia(digest)
        }
        override suspend fun restoreMedia(digest: String, target: File) = mediaLock.withLock {
            check(bound === drive && alive())
            drive.restoreMedia(digest, target)
        }
    }

    private fun occurrenceStageFile(chat: Snapshot, digest: String, name: String): File {
        val cacheRoot = File(app.cacheDir, "chat-media/${chat.dir.name}").canonicalFile
        val clean = name.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().trim('.', ' ')
            .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "attachment"
        val dir = File(cacheRoot, ".occurrences/$digest").canonicalFile
        require(dir.toPath().startsWith(cacheRoot.toPath()))
        return File(dir, clean).canonicalFile.also { require(it.parentFile == dir) }
    }

    suspend fun backupFile(drive: BoundDrive, file: File) = viewModelScope.async {
        check(!busy && !syncingMedia && bound === drive)
        val protect = encryptMedia
        busy = true
        try {
            withContext(Dispatchers.IO) {
                check(bound === drive && alive() && file.isFile)
                val library = Library(app)
                val preparer = ArchivalTransfer.boundPreparer(app)
                val wire = transport(drive)
                val sourceDigest = fullHash(file)
                val located = runCatching {
                    library.records().firstNotNullOfOrNull { record ->
                        val index = library.attachments(record).firstOrNull { it.second == file }?.first
                            ?: return@firstNotNullOfOrNull null
                        index to library.open(record)
                    }
                }.getOrNull()
                val digests = located?.let { (index, chat) ->
                    if (index !in chat.media.indices) null else {
                        ArchivalTransfer.backupAttachment(
                            chat, index, protect, wire, preparer, library::recordArchival
                        )
                    }
                } ?: run {
                    wire.syncMedia(file, sourceDigest, protect, null)
                    wire.checkMedia(sourceDigest)
                    listOf(sourceDigest)
                }
                val edits = prefs.edit()
                val scope = scopeId(drive)
                for (digest in digests) edits.remove("removed/$scope/$digest")
                edits.remove("removed/$scope/$sourceDigest").apply()
            }
        } finally {
            busy = false
            revision++
        }
    }.await()

    fun retryMedia() { bound?.let { drain(it) } }

    private fun drain(drive: BoundDrive) {
        if (mediaJob?.isActive == true) return
        mediaJob = viewModelScope.launch {
            syncingMedia = true
            failedMedia = false
            try {
                withContext(Dispatchers.IO) { runCatching { w2t.save.ArchiveMediaPreparer(app).trim() } }
                val scope = scopeId(drive)
                val prefix = "pending/$scope/"
                val wire = transport(drive)
                val preparer = ArchivalTransfer.boundPreparer(app)
                while (bound === drive && alive()) {
                    val entry = prefs.all.keys.firstOrNull { it.startsWith(prefix) } ?: break
                    var keepPending = false
                    withContext(Dispatchers.IO) {
                        val library = Library(app)
                        val record = library.records().singleOrNull { it.conversationId == entry.removePrefix(prefix) }
                        if (record != null) {
                            val snapshot = library.open(record)
                            currentUpload = record.conversationId
                            verifiedCount = 0
                            totalCount = snapshot.media.size
                            val encrypted = prefs.getBoolean("secure/$entry", encryptMedia) || encryptMedia
                            val result = ArchivalTransfer.syncConversation(
                                snapshot = snapshot,
                                encrypted = encrypted,
                                transport = wire,
                                preparer = preparer,
                                acceptsTarget = library::acceptsTarget,
                                occurrenceStageFile = ::occurrenceStageFile,
                                isLocalRemoved = { convId, slot ->
                                    prefs.getBoolean("local-removed/$convId/$slot", false)
                                },
                                isRemoteRemoved = { digest ->
                                    prefs.getBoolean("removed/$scope/$digest", false)
                                },
                                recordArchival = library::recordArchival,
                                publishVerified = { convId, rev ->
                                    library.publishVerified(convId, rev, scope)
                                },
                                onProgress = { verified, total ->
                                    verifiedCount = verified
                                    totalCount = total
                                }
                            )

                            // Also backup transcript archive and register with conversation index
                            // Safe ordering: upload archive -> verify -> publish index -> verify -> mark backed up
                            val transcriptBackedUp = backupTranscriptAndIndex(snapshot)
                            if (!transcriptBackedUp) {
                                keepPending = true // Preserve pending on transcript archive failure
                            }

                            keepPending = result.keepPending || !transcriptBackedUp
                            if (result.recoverableFailure) failedMedia = true
                            if (result.newlyReady) withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(app, R.string.backup_ready, android.widget.Toast.LENGTH_SHORT).show()
                                revision++
                            }
                        }
                    }
                    if (!keepPending) prefs.edit().remove(entry).remove("secure/$entry").apply()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                retryOnReconnect = e is TelegramException && e.code == 408 && !e.isRateLimit
                failedMedia = true
            }
            finally { syncingMedia = false; currentUpload = null; revision++ }
        }
    }

    /**
     * Backs up the transcript archive and registers it with the conversation index.
     * Returns true if both operations succeed, false otherwise.
     * Safe ordering: upload archive -> verify -> publish index -> verify -> mark backed up
     */
    private suspend fun backupTranscriptAndIndex(snapshot: Snapshot): Boolean = transcriptLock.withLock {
        val archive = transcriptArchive ?: return false
        val index = conversationIndex ?: return false
        val label = archive.backup(snapshot)
        if (label == null) return false // No transcript to back up (should not happen for saved chats)

        // Verify the uploaded archive content matches (archive.backup already does this)
        // Register with conversation index (creates new index document, uploads, verifies)
        val registered = index.register(snapshot.conversationId, label)
        return registered
    }

    suspend fun filesForShare(chat: Snapshot, items: List<ShareItem>): List<File> =
        withContext(Dispatchers.IO) { items.map { resolveShare(chat, it) }.distinctBy { it.path } }

    suspend fun archivalFile(chat: Snapshot, attachment: Int, message: Int? = null): File =
        withContext(Dispatchers.IO) { resolveShare(chat, ShareItem(attachment, message)) }

    /**
     * The single resolver for every conversation-media sharing route: single attachment, multiple
     * selection, photo viewer and video viewer. Resolves locally whenever valid local or prepared
     * bytes exist (even when Telegram is disconnected), and restores from inventory otherwise.
     */
    private suspend fun resolveShare(chat: Snapshot, item: ShareItem): File {
        val library = Library(app)
        return ArchivalTransfer.resolveShare(
            chat = chat,
            item = item,
            transport = bound?.let(::transport),
            preparer = ArchivalTransfer.boundPreparer(app),
            acceptsTarget = library::acceptsTarget,
            occurrenceStageFile = ::occurrenceStageFile
        )
    }

    fun restoreMedia(chat: Snapshot, index: Int, message: Int? = null, done: (File) -> Unit) {
        val drive = bound ?: return
        val file = chat.media[index]
        work(failure = R.string.chat_restore_failed) {
            withContext(Dispatchers.IO) {
                ArchivalTransfer.restoreForViewing(
                    chat, index, message, transport(drive), Library(app)::acceptsTarget
                )
            }
            if (drive === bound && alive()) done(file)
        }
    }

    fun alive() = active?.let { source?.authenticated?.value === it } == true

    fun observe(account: AccountSession) {
        if (source === account) return
        check(source == null)
        source = account
        viewModelScope.launch {
            account.authenticated.collectLatest { current ->
                if (current != null) current.client.connectionState.collect {
                    index.connection.value = it
                    if (it == com.drdisagree.teledrive.core.telegram.TelegramConnectionState.READY &&
                        current === active && alive() && !busy) {
                        if (bound == null && status == R.string.chat_lookup_failed) discover()
                        else if (failedMedia && retryOnReconnect) retryMedia()
                    }
                }
            }
        }
        viewModelScope.launch {
            queue.tasks.map { list -> list.lastOrNull {
                it.state == com.drdisagree.teledrive.domain.model.TransferState.COMPLETED
            }?.id }.distinctUntilChanged().filterNotNull().collect {
                if (alive() && bound != null) index.fullResync()
            }
        }
        viewModelScope.launch {
            account.authenticated.collect { next ->
                active = null
                job?.cancelAndJoin()
                reset()
                driveName = ""
                active = next
                if (next != null) {
                    if (!prefs.getBoolean("locked", false)) prefs.edit().putBoolean("resume",true).apply()
                    discover()
                }
            }
        }
    }

    private suspend fun reset() {
        mediaJob?.cancelAndJoin()
        mediaJob = null
        currentUpload = null
        encryptMedia = false
        passwordRequired = false
        failedMedia = false
        folders.stop()
        queue.detach()
        bound?.close()
        bound = null
        writes = null
        index.detach()
        found = null
        status = 0
        transcriptLock.withLock {
            transcriptArchive = null
            conversationIndex = null
        }
    }

    override fun onCleared() {
        active = null
        folders.stop()
        index.detach()
        bound?.close()
        runBlocking { queue.detach() }
    }

    private fun work(pass: CharArray? = null, failure: Int = R.string.cloud_drive_error, action: suspend (Authenticated) -> Unit) {
        val current = active
        if (current == null || !alive() || busy) {
            pass?.fill('0')
            return
        }
        busy = true
        errorCode = 0
        status = 0
        job = viewModelScope.launch {
            try {
                action(current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = when (e) {
                    is WritePaused -> R.string.chat_wait
                    is UncertainWrite -> R.string.chat_pending
                    is MediaPasswordRequired -> { passwordRequired = true; R.string.chat_unlock_failed }
                    is TelegramException -> {
                        errorCode = e.code
                        if (e.isRateLimit) R.string.chat_wait else failure
                    }
                    else -> failure
                }
            } finally {
                pass?.fill('0')
                busy = false
            }
        }
    }

    private fun key(dir: File): ByteArray {
        check(dir.isDirectory || dir.mkdirs())
        val file = AtomicFile(File(dir, "device-key"))
        val store = KeystoreManager()
        if (file.baseFile.exists()) return store.decrypt(file.readFully()).also { check(it.size == 32) }
        check(dir.list()?.isEmpty() == true)
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val stream = file.startWrite()
        try {
            stream.write(store.encrypt(key))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        return key
    }

    fun select(name: String) {
        if (busy || bound != null) return
        driveName = TdCloudWire.scopeName(name)
        writes = null
        discover()
    }

    fun discover() = work(failure = R.string.chat_lookup_failed) { current ->
        found = null
        val id = current.user.id
        val dir = File(app.noBackupFilesDir, "cloud-v2/$id")
        val session = writes ?: withContext(Dispatchers.IO) {
            val secret = key(dir)
            try {
                AccountWrites(id, TdCloudWire(current.client, driveName), dir, secret,
                    alive = { active === current && alive() }, scope = driveName)
            } finally { secret.fill(0) }
        }
        writes = session
        val result = withContext(Dispatchers.IO) { session.discover() }
        found = result
        val account = checkNotNull(source)
        if (result is Discovery.Found && prefs.getString("binding",null) == scopeId(result.drive)
            && account.remembered.baseFile.exists()) {
            val drive = withContext(Dispatchers.IO) {
                val key = KeystoreManager().decrypt(account.remembered.readFully())
                try { session.resume(result.drive,key) } finally { key.fill(0) }
            }
            attach(drive)
        } else if (allowAutomaticBinding(result, prefs.getBoolean("configured",false),
                prefs.getBoolean("locked",false),passwordRequired)) {
            // Only initialize a new channel on first setup. Never replace a missing known drive.
            bind(session, charArrayOf(), result == Discovery.Missing)
        }
    }

    private suspend fun attach(drive: BoundDrive) {
        if (!alive()) { drive.close(); return }
        val scope = scopeId(drive)
        val protectUploads = prefs.getBoolean("protect/$scope", drive.canEncrypt)
        val changes = prefs.edit().remove("locked").putBoolean("resume",true).putString("binding",scope)
            .putBoolean("protect/$scope",protectUploads)
        if (!prefs.getBoolean("configured",false)) {
            for (entry in prefs.all.keys.filter { it.startsWith("before-setup/") }) {
                changes.remove(entry).putBoolean("pending/$scope/" + entry.substringAfter('/'),true)
            }
            changes.putBoolean("configured",true)
        }
        // Recover interrupted imports only for the same binding, never after an account switch.
        if (prefs.getString("binding",null) == scope) {
            val waiting = withContext(Dispatchers.IO) {
                val library = Library(app)
                library.records().filter(library::waiting)
            }
            for (record in waiting) {
                val id = record.conversationId
                val owner = record.meta.optString("backupScope")
                if (owner == scope && !prefs.contains("pending/$scope/$id")) {
                    changes.putBoolean("pending/$scope/$id",true)
                }
            }
        }
        if (!alive()) { drive.close(); return }
        changes.apply()
        bound = drive
        found = Discovery.Found(drive.drive)
        passwordRequired = false
        encryptMedia = protectUploads

        // Initialize transcript archive and conversation index for automatic conversation metadata backup
        transcriptLock.withLock {
            val scratch = File(app.noBackupFilesDir, "transcript-archive")
            transcriptArchive = TranscriptArchive(drive.chats, scratch)
            conversationIndex = ConversationIndex(drive.chats, scratch)
        }

        drain(drive)
    }

    fun open(pass: CharArray, create: Boolean) = work(pass, if (create) R.string.chat_create_failed else R.string.chat_unlock_failed) {
        bind(checkNotNull(writes),pass,create)
    }

    private suspend fun bind(session: AccountWrites, pass: CharArray, create: Boolean) {
        val drive = withContext(Dispatchers.IO) { session.open(pass, create) }
        try {
            rememberKey(drive)
            attach(drive)
        } catch (e: Exception) {
            drive.close()
            throw e
        }
    }

    private suspend fun rememberKey(drive: BoundDrive) {
            val account = checkNotNull(source)
            val sealed = withContext(Dispatchers.IO) { drive.wrapKey(KeystoreManager()::encrypt) }
            check(alive())
            val store = account.remembered
            val stream = store.startWrite()
            try {
                stream.write(sealed)
                store.finishWrite(stream)
            } catch (e: Exception) {
                store.failWrite(stream)
                throw e
            }
    }

    fun lock() = work {
        val drive = bound?.drive
        val session = writes
        prefs.edit().putBoolean("locked",true).remove("resume").remove("binding").apply()
        source?.remembered?.delete()
        reset()
        writes = session
        if (drive != null) found = Discovery.Found(drive)
    }

    fun refresh() = work {
        check(index.fullResync().isSuccess)
    }

    fun transfer(id: String, download: Boolean) = work {
        check(bound != null)
        val result = if (download) queue.enqueueDownload(id) else queue.enqueueUpload(id)
        checkNotNull(result.getOrNull())
        status = R.string.cloud_drive_queued
    }

    fun sync(pass: CharArray, restore: Boolean, refresh: () -> Unit) = work(pass) {
        val drive = checkNotNull(bound)
        val chats = CloudChats(app, drive.chats, drive.identity)
        val changed = if (restore) chats.restore(pass) else chats.backup(pass)
        if (restore) refresh()
        status = when {
            changed == 0 -> R.string.cloud_drive_unchanged
            restore -> R.string.cloud_drive_restored
            else -> R.string.cloud_drive_backed_up
        }
    }
}

internal fun allowAutomaticBinding(result: Discovery, configured: Boolean, locked: Boolean, passwordRequired: Boolean): Boolean {
    if (locked || passwordRequired) return false
    return when (result) {
        Discovery.Missing -> !configured
        is Discovery.Found -> result.drive.marker.startsWith("#w2t-v3:")
        else -> false
    }
}
