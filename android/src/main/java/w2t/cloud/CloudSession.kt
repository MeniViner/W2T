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
import w2t.archive.ArchiveCoordinator
import w2t.archive.archiveScope
import w2t.archive.occurrenceStageFile
import w2t.drive.*
import w2t.recovery.CloudChats
import w2t.local.Snapshot
import w2t.local.Library
import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private var drainRequested = false
    private var retryJob: Job? = null
    private var discoveryRetry: Job? = null
    private var discoveryAttempts = 0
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

    private var coordinator: ArchiveCoordinator? = null
    private val settings by inject<com.drdisagree.teledrive.domain.repository.SettingsRepository>()
    val google: w2t.firebase.GoogleSession = w2t.firebase.GoogleSession(app, viewModelScope, { settings },
        attached = { bound != null && alive() },
        changed = {
            if (alive()) viewModelScope.launch {
                job?.cancelAndJoin()
                reset()
                if (alive() && googleConnected()) discover()
            }
            revision++
        }, refresh = { revision++ })
    private fun googleConnected() = google.store != null

    private fun scopeId(drive: BoundDrive) = archiveScope(drive.drive)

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

    suspend fun verifyBackup(drive: BoundDrive, item: BackupObject) = withContext(Dispatchers.IO) {
        check(item.kind != "file")
        val current = transport(drive)
        val digest = item.file.sha256
        mediaLock.withLock {
            check(bound === drive && alive())
            drive.inventory(fresh = true)
            check(bound === drive && alive() && drive.mediaObject(digest) == item)
        }
        if (!current.verifiedMedia(digest)) current.checkMedia(digest)
        check(bound === drive && alive() && drive.mediaObject(digest) == item)
    }

    var transferStage by mutableIntStateOf(R.string.rc2_preparing)
        private set

    suspend fun preview(drive: BoundDrive, digest: String): ByteArray? = withContext(Dispatchers.IO) {
        mediaLock.withLock {
            check(bound === drive && alive())
            drive.thumbnail(digest).also { check(bound === drive && alive()) }
        }
    }

    // Never show a title, participant or preview from a different account. Confirmation
    // is tied to the exact selection and drive that were on screen when it was opened.
    suspend fun unassigned(drive: BoundDrive): List<String> = withContext(Dispatchers.IO) {
        if (bound !== drive || !alive()) return@withContext emptyList()
        Library(app).unassignedImports(scopeId(drive)).map { it.conversationId }
            .takeIf { bound === drive && alive() }.orEmpty()
    }

    fun adopt(drive: BoundDrive, ids: List<String>) = work {
        check(bound === drive && alive())
        val scope = scopeId(drive)
        try {
            withContext(Dispatchers.IO) {
                val library = Library(app)
                for (id in ids.distinct()) {
                    ensureActive()
                    check(bound === drive && alive() && prefs.getString("binding", null) == scope)
                    check(library.adoptImport(id, scope))
                }
            }
        } finally {
            if (bound === drive && alive()) {
                revision++
                drain(drive)
            }
        }
    }

    fun backupStatus(id: String): Int {
        val drive = bound
        val binding = coordinator?.scope ?: prefs.getString("binding", null)
        val text = Library.googleReceipt(prefs, id)
        return when {
            text == "text" -> R.string.backup_ready
            text == "media" && drive == null && !busy -> R.string.google_media_saved
            drive == null && google.syncing && prefs.contains("google-owner/$id") -> R.string.backup_syncing
            binding != null && Library.archiveBlocked(prefs, binding, id) -> R.string.cloud_drive_recovery_partial
            binding != null && (drive != null && alive() || drive == null && !alive()) &&
                Library.hasCurrentReceipt(prefs, binding, id) -> R.string.backup_ready
            waitingForNetwork && prefs.contains("pending/$binding/$id") -> R.string.backup_waiting
            currentUpload == id -> transferStage
            drive == null && busy -> R.string.w_connecting
            drive == null && found == Discovery.Ambiguous -> R.string.cloud_drive_ambiguous
            drive == null && found == Discovery.Inaccessible -> R.string.cloud_drive_denied
            drive == null && status != 0 -> status
            drive == null && (passwordRequired || found is Discovery.Found) -> R.string.cloud_drive_unlock
            drive == null -> {
                // "Local only" only when this conversation has no queued or pre-setup work.
                val queued = prefs.contains("before-setup/$id") || prefs.contains("pending/$binding/$id")
                if (binding == null && !prefs.getBoolean("configured", false) && !queued) {
                    R.string.w_local
                } else R.string.backup_waiting
            }
            prefs.contains("pending/$binding/$id") && prefs.getBoolean("limited/pending/$binding/$id", false) ->
                R.string.rc2_readback_limited
            prefs.contains("pending/$binding/$id") && failedAttempt(
                prefs.getInt("retry-count/pending/$binding/$id", 0),
                prefs.getLong("retry-at/pending/$binding/$id", 0L)
            ) -> R.string.chat_upload_failed
            prefs.contains("pending/$binding/$id") -> R.string.w_queued
            else -> R.string.w_unverified
        }
    }

    fun autoSync(chat: Snapshot) {
        // Library journals the target at local commit. An account change between commit
        // and this callback must never assign a new destination or shorten a backoff.
        if (!chat.saved) return
        google.request()
        val drive = bound ?: return
        viewModelScope.launch {
            val needed = withContext(Dispatchers.IO) { Library(app).pendingRevision(chat, scopeId(drive)) }
            if (needed && bound === drive && alive()) drain(drive)
        }
    }

    fun enqueue(chat: Snapshot, target: BoundDrive? = bound) {
        val drive = target ?: return
        if (!chat.saved || !alive() || bound !== drive) return
        val scope = scopeId(drive)
        val id = "pending/$scope/" + chat.conversationId
        viewModelScope.launch {
            if (!withContext(Dispatchers.IO) { Library(app).pendingRevision(chat, scope) }) return@launch
            if (bound !== drive || !alive() || prefs.getString("binding", null) != scope ||
                Library.archiveBlocked(prefs, scope, chat.conversationId)) return@launch
            if ((coordinator?.waitUntil ?: 0L) > System.currentTimeMillis()) {
                status = R.string.chat_wait
                return@launch
            }
            check(prefs.edit().putBoolean(id, true)
                .putBoolean("secure/$id", encryptMedia || prefs.getBoolean("secure/$id", false))
                .putString("attempt-version/$id", java.util.UUID.randomUUID().toString())
                .remove("retry-at/$id").remove("retry-count/$id").remove("limited/$id").commit())
            revision++
            drain(drive)
        }
    }

    private fun transport(drive: BoundDrive): ArchivalTransport {
        check(drive === bound && alive())
        return checkNotNull(coordinator).transport
    }

    fun retryMedia() {
        val drive = bound ?: return
        val session = coordinator ?: return
        if (session.waitUntil > System.currentTimeMillis()) {
            status = R.string.chat_wait
            return
        }
        if (session.partial) {
            if (!syncingMedia) work {
                session.attach {
                    status = if (session.partial) R.string.cloud_drive_recovery_partial else 0
                    revision++
                    drain(drive)
                }
            }
            return
        }
        val prefix = "retry-at/pending/${scopeId(drive)}/"
        val changes = prefs.edit()
        for (key in prefs.all.keys.filter { it.startsWith(prefix) }) {
            val entry = key.removePrefix("retry-at/")
            changes.remove(key).remove("retry-count/$entry").remove("limited/$entry")
        }
        changes.apply()
        drain(drive)
    }

    private fun scheduleNextDrain(drive: BoundDrive, prefix: String) {
        retryJob?.cancel()
        val session = coordinator ?: return
        val next = prefs.all.keys.asSequence().filter {
            it.startsWith(prefix) && !Library.archiveBlocked(prefs, session.scope, it.removePrefix(prefix))
        }.map { maxOf(session.waitUntil, prefs.getLong("retry-at/$it", 0L)) }.minOrNull() ?: return
        if (next == Long.MAX_VALUE) return
        retryJob = viewModelScope.launch {
            delay((next - System.currentTimeMillis()).coerceAtLeast(100))
            if (bound === drive && alive()) drain(drive)
        }
    }

    var waitingForNetwork by mutableStateOf(false)
        private set

    private fun networkAllowed(): Boolean {
        val manager = app.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (!prefs.getBoolean(UNMETERED, false) ||
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    fun resumeQueue() {
        if (!alive() || busy) return
        val drive = bound
        if (drive != null) drain(drive)
        else if (active?.user?.id == prefs.getLong("activating", 0L)) discover()
    }

    fun networkChanged() {
        if (google.failed) google.request()
        if (bound == null || !alive()) return
        if (!networkAllowed()) {
            waitingForNetwork = true
            retryJob?.cancel()
            mediaJob?.cancel()
        } else if (waitingForNetwork) {
            waitingForNetwork = false
            bound?.let(::drain)
        }
    }

    private fun drain(drive: BoundDrive) {
        waitingForNetwork = !networkAllowed()
        if (waitingForNetwork) return
        if (mediaJob?.isActive == true) {
            drainRequested = true
            return
        }
        val authenticated = active ?: return
        val session = coordinator ?: return
        val scope = scopeId(drive)
        fun sameAccount() = bound === drive && active === authenticated && alive()
        val prefix = "pending/$scope/"
        mediaJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            syncingMedia = true
            fun unresolved() = session.partial || prefs.all.keys.any {
                it.startsWith(prefix) && failedAttempt(prefs.getInt("retry-count/$it", 0), prefs.getLong("retry-at/$it", 0))
            }
            failedMedia = unresolved()
            retryOnReconnect = false
            try {
                withContext(Dispatchers.IO) { runCatching { w2t.save.ArchiveMediaPreparer(app).trim() } }
                do {
                    drainRequested = false
                    session.drain({ verified, total -> verifiedCount = verified; totalCount = total }) { entry, version, transfer ->
                        val id = entry.removePrefix(prefix)
                        val attempt = ArchiveAttempt(prefs, scope, entry, version, ::sameAccount)
                        run process@{
                            if (!attempt.valid()) return@process
                            transferStage = R.string.rc2_preparing
                            currentUpload = id
                            totalCount = 0
                            verifiedCount = 0
                            try {
                                val result = transfer()
                                if (!sameAccount()) return@process
                                if (result?.complete == true) {
                                    if (result.newlyReady && !prefs.contains(entry)) {
                                        android.widget.Toast.makeText(app, R.string.backup_ready, android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                    return@process
                                }
                                withContext(Dispatchers.IO) { attempt.incomplete(result, System.currentTimeMillis()) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                withContext(Dispatchers.IO) { attempt.failed(e, System.currentTimeMillis()) }
                                if (attempt.valid() && e is TelegramException && e.code == 408 && !e.isRateLimit)
                                    retryOnReconnect = true
                            }
                        }
                        if (sameAccount() && prefs.contains(entry)) failedMedia = true
                    }
                } while (drainRequested && sameAccount())
                if (sameAccount()) failedMedia = unresolved()
            } finally {
                if (mediaJob === coroutineContext[Job]) {
                    syncingMedia = false
                    currentUpload = null
                    revision++
                    if (sameAccount() && !waitingForNetwork) scheduleNextDrain(drive, prefix)
                }
            }
        }.also { it.start() }
    }

    suspend fun filesForShare(chat: Snapshot, items: List<ShareItem>): List<File> =
        withContext(Dispatchers.IO) { items.map { resolveShare(chat, it) } }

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
            occurrenceStageFile = { snapshot, digest, name -> occurrenceStageFile(app, snapshot, digest, name) }
        )
    }

    suspend fun videoStream(chat: Snapshot, index: Int, row: Int?): Pair<BoundDrive, BackupObject>? {
        val drive = bound ?: return null
        val expected = chat.mediaDigest(index, row) ?: return null
        if (!alive() || !withContext(Dispatchers.IO) {
                Library(app).acceptsTarget(chat, chat.media[index])
            }) return null
        val objectRef = withContext(Dispatchers.IO) {
            mediaLock.withLock {
                check(bound === drive && alive())
                drive.mediaObject(expected)
            }
        }
        return objectRef?.takeIf { alive() && drive === bound }?.let { drive to it }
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
                        else if (failedMedia && retryOnReconnect) bound?.let(::drain)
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
                if (next != null && prefs.getString("binding", null) != prefs.getString("account-binding/${next.user.id}", null) &&
                    prefs.all.keys.any { it.startsWith("account-binding/") }) {
                    prefs.edit().remove("binding").apply()
                }
                revision++
                job?.cancelAndJoin()
                reset()
                driveName = ""
                if (account.authenticated.value !== next) return@collect
                active = next
                if (next != null) {
                    val id = next.user.id
                    val previous = prefs.getLong("lock-owner", 0L)
                    val locked = prefs.getBoolean("archive-locked/$id", false) ||
                        (prefs.getBoolean("locked", false) && (previous == 0L || previous == id))
                    val changes = prefs.edit()
                    if (locked) changes.putBoolean("locked", true).putLong("lock-owner", id)
                        .putBoolean("archive-locked/$id", true).remove("resume").remove("activating")
                    else changes.remove("locked").remove("lock-owner").putBoolean("resume",true)
                        .putLong("activating", id)
                    check(changes.commit())
                    discover()
                }
            }
        }
    }

    private suspend fun reset() {
        retryJob?.cancel()
        retryJob = null
        discoveryRetry?.cancel()
        discoveryRetry = null
        discoveryAttempts = 0
        mediaJob?.cancelAndJoin()
        mediaJob = null
        drainRequested = false
        currentUpload = null
        encryptMedia = false
        passwordRequired = false
        failedMedia = false
        waitingForNetwork = false
        retryOnReconnect = false
        folders.stop()
        queue.detach()
        bound?.close()
        bound = null
        writes = null
        index.detach()
        found = null
        status = 0
        coordinator = null
        recoveryChoice = null
    }

    override fun onCleared() {
        active = null
        folders.stop()
        index.detach()
        bound?.close()
        runBlocking { queue.detach() }
    }

    private fun awaitingOwner(account: Authenticated) {
        synchronized(prefs) {
            if (account === active && prefs.getLong("activating", 0L) == account.user.id) {
                check(prefs.edit().remove("activating").commit())
            }
        }
    }

    private fun retryDiscovery(account: Authenticated, error: Exception) {
        if (error is MediaPasswordRequired || error is WritePaused && error.until == null ||
            error is TelegramException && error.code in listOf(401, 403, 404)) {
            awaitingOwner(account)
            return
        }
        if (discoveryAttempts >= 6) return
        val now = System.currentTimeMillis()
        val requested = when (error) {
            is WritePaused -> (error.until ?: now) - now
            is TelegramException -> (error.retryAfterSeconds ?: 0) * 1000L
            else -> 0L
        }
        val timeout = maxOf(2_000L shl discoveryAttempts++, requested)
        discoveryRetry?.cancel()
        discoveryRetry = viewModelScope.launch {
            delay(timeout)
            if (active === account && alive() && bound == null) { discoveryRetry = null; discover() }
        }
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
                currentCoroutineContext().ensureActive()
                if (active !== current || !alive()) return@launch
                if (e is TelegramException && e.isRateLimit) {
                    val until = System.currentTimeMillis() + (e.retryAfterSeconds ?: 60) * 1000L
                    val accountWait = "discover-until/${current.user.id}"
                    val changes = prefs.edit().putLong(accountWait, maxOf(prefs.getLong(accountWait, 0L), until))
                    coordinator?.let { changes.putLong("server-until/${it.scope}", maxOf(it.waitUntil, until)) }
                    check(changes.commit())
                }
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
                if (failure == R.string.chat_lookup_failed) retryDiscovery(current, e)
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

    fun reconnect() {
        if (!alive() || busy) return
        val current = active ?: return
        check(prefs.edit().remove("locked").remove("lock-owner")
            .remove("archive-locked/${current.user.id}").putBoolean("resume", true)
            .putLong("activating", current.user.id).commit())
        discover()
    }

    fun discover(): Unit = work(failure = R.string.chat_lookup_failed) { current ->
        discoveryRetry?.cancel()
        discoveryRetry = null
        found = null
        val id = current.user.id
        val wait = prefs.getLong("discover-until/$id", 0L)
        val binding = prefs.getString("account-binding/$id", null)
        if (binding != null) {
            // Until a new discovery and reconciliation completes, the old receipt
            // cannot certify the current remote archive or authorize local eviction.
            check(prefs.edit().putStringSet("unavailable/$binding", setOf("*")).commit())
            revision++
        }
        val earliest = maxOf(wait, binding?.let { prefs.getLong("server-until/$it", 0L) } ?: 0L)
        if (earliest > System.currentTimeMillis()) {
            status = R.string.chat_wait
            discoveryRetry?.cancel()
            discoveryRetry = viewModelScope.launch {
                delay((earliest - System.currentTimeMillis()).coerceAtLeast(100))
                if (active === current && alive() && bound == null) { discoveryRetry = null; discover() }
            }
            return@work
        }
        val dir = File(app.noBackupFilesDir, "cloud-v2/$id")
        val session = writes ?: withContext(Dispatchers.IO) {
            val secret = key(dir)
            try {
                AccountWrites(id, TdCloudWire(current.client, driveName), dir, secret,
                    alive = { active === current && alive() }, scope = driveName,
                    destinationSlot = prefs.getString("recovery-slot/$id", null).orEmpty())
            } finally { secret.fill(0) }
        }
        writes = session
        val result = withContext(Dispatchers.IO) { session.discover() }
        if (result == Discovery.Missing && !google.mayInitializeDrive()) {
            found = Discovery.Inaccessible
            awaitingOwner(current)
            status = R.string.cloud_drive_missing
            return@work
        }
        if (result is Discovery.Found && prefs.contains("google-pair/" + archiveScope(result.drive)) &&
            google.store == null) {
            found = result
            awaitingOwner(current)
            return@work
        }
        val known = prefs.getString("account-binding/$id", null)
        if (known != null && (result == Discovery.Missing ||
                result is Discovery.Found && archiveScope(result.drive) != known)) {
            awaitingOwner(current)
            found = Discovery.Inaccessible
            status = R.string.cloud_drive_missing
            return@work
        }
        found = result
        val account = checkNotNull(source)
        if (result is Discovery.Found && prefs.getString("binding",null) == archiveScope(result.drive)
            && account.remembered.baseFile.exists()) {
            val drive = withContext(Dispatchers.IO) {
                val key = KeystoreManager().decrypt(account.remembered.readFully())
                try { session.resume(result.drive,key) } finally { key.fill(0) }
            }
            try { attach(drive) } catch (e: Exception) { drive.close(); throw e }
        } else if (allowAutomaticBinding(result, prefs.contains("account-binding/$id") ||
                (prefs.getBoolean("configured", false) && !prefs.all.keys.any { it.startsWith("account-binding/") }),
                prefs.getBoolean("locked",false),passwordRequired)) {
            // Only initialize a new channel on first setup. Never replace a missing known drive.
            bind(session, charArrayOf(), result == Discovery.Missing)
        } else {
            awaitingOwner(current)
        }
    }

    var recoveryChoice by mutableStateOf<RecoveryChoice?>(null)
        private set
    data class RecoveryChoice(val prior: String?, val replacement: String, val count: Int)
    fun dismissRecovery() { recoveryChoice = null }

    suspend fun mayFindArchive(drive: BoundDrive?): Boolean = withContext(Dispatchers.IO) {
        alive() && bound === drive && !prefs.getBoolean("locked", false) &&
            (drive?.standard == true || found == Discovery.Ambiguous) &&
            Library(app).emptyForRecovery()
    }

    /** A false negative from an older title search may leave two sealed channels.
     * Only an empty client and exactly one readable alternative can move, with consent.
     * Repeat the complete check on confirmation. Never create, delete or combine channels. */
    fun findArchive(confirmed: RecoveryChoice? = null) = work(failure = R.string.recovery_unavailable) { user ->
        val old = bound
        val prior = old?.let(::scopeId)
        val account = user.user.id
        val current = { active === user && alive() && bound === old }
        check(confirmed == null || confirmed == recoveryChoice)
        recoveryChoice = null
        check(!syncingMedia && mayFindArchive(old))
        check(System.currentTimeMillis() >= maxOf(prefs.getLong("discover-until/$account", 0L),
            prefs.getLong("server-until/$prior", 0L)))
        val result = withContext(Dispatchers.IO) {
            val library = Library(app)
            val wire = TdCloudWire(user.client)
            val targets = wire.verifiedAlternatives(account)
            check(targets.size == 2 && targets.distinctBy { it.chatId }.size == 2)
            check(old == null || old.drive in targets)
            val session = checkNotNull(writes)
            val choices = targets.mapNotNull { candidate ->
                session.inspectStandard(candidate).use { inspected ->
                    if (inspected.onlySeal()) return@use null
                    check(candidate != old?.drive)
                    val scope = scopeId(inspected)
                    val scratch = File(app.cacheDir, "recovery-index/$scope")
                    val catalog = w2t.archive.ConversationIndex(inspected.chats, scratch).catalog()
                    check(!catalog.unknownDamage && catalog.conflicts.isEmpty())
                    val entries = catalog.entries.values.filterNot { it.deleted }
                    check(entries.isNotEmpty())
                    val archive = w2t.archive.TranscriptArchive(inspected.chats, scratch)
                    for (entry in entries) {
                        check(current())
                        val document = catalog.objects.getValue(entry.history.first())
                        checkNotNull(archive.readForInstall(entry.conversationId, document)).use { restored ->
                            check(library.validateArchiveRecord(entry.conversationId, restored.name, restored.record))
                        }
                    }
                    candidate to RecoveryChoice(prior, scope, entries.size)
                }
            }
            val (candidate, choice) = choices.single()
            check(current() && library.emptyForRecovery())
            if (confirmed != null) {
                check(choice == confirmed)
                val dir = File(app.noBackupFilesDir, "cloud-v2/$account")
                val deviceKey = key(dir)
                try {
                    val selected = AccountWrites(account, wire, dir, deviceKey, current,
                        destinationSlot = choice.replacement)
                    selected.rememberRecovery(candidate)
                } finally { deviceKey.fill(0) }
                check(old == null || old.onlySeal())
                library.selectRecovery(account, prior, choice.replacement, current)
            }
            choice
        }
        check(current())
        if (confirmed == null) recoveryChoice = result
        else {
            reset()
            if (active === user && alive()) {
                // work() serializes actions. Begin discovery only once this one has returned.
                viewModelScope.launch { yield(); if (active === user && alive() && !busy) discover() }
            }
        }
    }

    private suspend fun attach(drive: BoundDrive, saveKey: Boolean = false) {
        val authenticated = active
        val user = google.store
        fun sameAccount() = active === authenticated && alive() && authenticated?.user?.id == drive.drive.account &&
            google.store === user && user?.active() != false
        if (!sameAccount()) { drive.close(); return }
        val text = google.link(drive, checkNotNull(authenticated).user, ::sameAccount)
        check(sameAccount())
        if (saveKey) rememberKey(drive)
        ArchiveCoordinator(app, drive, mediaLock, text, ::sameAccount).attach { session ->
            check(sameAccount())
            coordinator = session
            session.onStage = { stage ->
                if (sameAccount() && coordinator === session) transferStage = when (stage) {
                    "upload" -> R.string.rc2_uploading
                    "verify" -> R.string.rc2_verifying
                    else -> R.string.rc2_preparing
                }
            }
            if (session.partial) status = R.string.cloud_drive_recovery_partial
            bound = drive
            google.request()
            found = Discovery.Found(drive.drive)
            discoveryAttempts = 0
            discoveryRetry?.cancel()
            passwordRequired = false
            encryptMedia = session.protectUploads
            revision++
            drain(drive)
        }
    }

    fun open(pass: CharArray, create: Boolean) = work(pass, if (create) R.string.chat_create_failed else R.string.chat_unlock_failed) {
        bind(checkNotNull(writes),pass,create)
    }

    private suspend fun bind(session: AccountWrites, pass: CharArray, create: Boolean) {
        if (create) check(google.mayInitializeDrive())
        val drive = withContext(Dispatchers.IO) { session.open(pass, create) }
        try {
            attach(drive, saveKey = true)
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
        val id = it.user.id
        val changes = prefs.edit().putBoolean("locked", true).putLong("lock-owner", id)
            .putBoolean("archive-locked/$id", true).remove("resume").remove("binding")
        prefs.getString("binding", null)?.let { changes.putString("signed-out-scope", it) }
        check(changes.commit())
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
        check(google.store == null && !prefs.contains("google-pair/" + scopeId(drive)))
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


// A server-directed wait alone is not a failed attempt. Terminal failures have no timer.
internal fun failedAttempt(retryCount: Int, retryAt: Long) = retryCount > 0 || retryAt == Long.MAX_VALUE
