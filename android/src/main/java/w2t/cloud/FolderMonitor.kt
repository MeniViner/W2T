package w2t.cloud

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.AtomicFile
import androidx.lifecycle.viewModelScope
import com.drdisagree.teledrive.core.crypto.KeystoreManager
import com.drdisagree.teledrive.domain.model.TransferState
import com.drdisagree.teledrive.domain.repository.FileRepository
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

internal data class FolderEntry(val uri: Uri, val path: String, val size: Long, val modified: Long)
internal data class FolderPreview(val rules: FolderRules, val entries: List<FolderEntry>, val skipped: Int)
internal enum class ScanState { IDLE, BUSY, WAITING, COMPLETE, REVIEW }

/** One opt-in SAF tree per verified drive. Ticks exist only for the lifetime of an unlocked session. */
internal class FolderMonitor(private val session: CloudSession) : KoinComponent {
    private val app = session.getApplication<Application>()
    private val resolver = app.contentResolver
    private val files by inject<FileRepository>()
    private val cipher by lazy { KeystoreManager() }
    private val scope get() = session.viewModelScope
    val preview = MutableStateFlow<FolderPreview?>(null)
    val current = MutableStateFlow<FolderRules?>(null)
    val status = MutableStateFlow(ScanState.IDLE)
    val done = MutableStateFlow(0)
    private var timer: Job? = null
    private var task: Job? = null
    private var drive: BoundDrive? = null
    private var plan = JSONObject()

    private fun storage(bound: BoundDrive): AtomicFile {
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(bound.identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(app.noBackupFilesDir, "folders-$id"))
    }

    private fun save(bound: BoundDrive, data: JSONObject) {
        val file = storage(bound)
        val bytes = cipher.encrypt(data.toString().toByteArray())
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }

    private fun active(bound: BoundDrive) = session.alive() && session.bound === bound && drive === bound

    fun start(bound: BoundDrive) {
        stop()
        drive = bound
        launchTask(bound) {
            plan = withContext(Dispatchers.IO) {
                val file = storage(bound)
                if (file.baseFile.exists()) JSONObject(cipher.decrypt(file.readFully()).decodeToString()) else JSONObject()
            }
            if (plan.has("uri")) {
                check(plan.getString("identity") == bound.identity)
                val list = plan.getJSONArray("exclude")
                current.value = FolderRules(plan.getString("uri"), bound.drive.account, bound.drive.chatId,
                    enabled = true, intervalMinutes = plan.getInt("interval"), wifiOnly = plan.getBoolean("wifi"),
                    chargingOnly = plan.getBoolean("charging"), allowMetered = plan.getBoolean("metered"),
                    includeHidden = plan.getBoolean("hidden"), maxBytes = plan.getLong("max"),
                    exclusions = (0 until list.length()).map { list.getString(it) }.toSet())
            }
            status.value = if (plan.optBoolean("pending")) ScanState.REVIEW else ScanState.IDLE
        }
        timer = scope.launch {
            while (isActive && active(bound)) {
                delay(60_000)
                val rules = current.value ?: continue
                if (task?.isActive == true || preview.value != null || status.value == ScanState.REVIEW ||
                    plan.optBoolean("pending") || rules.intervalMinutes == 0) continue
                launchTask(bound) {
                    if (rules.ready(conditions(bound, rules), false)) run(bound, scan(rules))
                    else status.value = ScanState.WAITING
                }
            }
        }
    }

    fun stop() {
        drive = null
        timer?.cancel()
        task?.cancel()
        task = null
        plan = JSONObject()
        current.value = null
        preview.value = null
        done.value = 0
        status.value = ScanState.IDLE
    }

    private fun launchTask(bound: BoundDrive, block: suspend () -> Unit) {
        if (task?.isActive == true || !active(bound)) return
        task = scope.launch {
            status.value = ScanState.BUSY
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (active(bound)) status.value = ScanState.REVIEW }
        }
    }

    fun cancel() {
        task?.cancel()
        preview.value = null
        status.value = ScanState.REVIEW
    }

    fun forget() {
        val bound = drive ?: return
        launchTask(bound) {
            val uri = current.value?.treeUri
            withContext(Dispatchers.IO) {
                storage(bound).delete()
                if (uri != null && plan.optBoolean("owned")) runCatching {
                    resolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            current.value = null
            plan = JSONObject()
            preview.value = null
            status.value = ScanState.IDLE
        }
    }

    fun inspect(rules: FolderRules) {
        val bound = drive ?: return
        launchTask(bound) {
            check(rules.account == bound.drive.account && rules.driveId == bound.drive.chatId)
            preview.value = null
            preview.value = scan(rules)
            status.value = ScanState.IDLE
        }
    }

    fun confirm() {
        val bound = drive ?: return
        val selection = preview.value ?: return
        launchTask(bound) {
            val rules = selection.rules
            val uri = Uri.parse(rules.treeUri)
            check(current.value == null || current.value?.treeUri == rules.treeUri)
            val owned = plan.optBoolean("owned") || resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }
            if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            check(rules.ready(conditions(bound, rules), manual = true))
            plan.put("identity", bound.identity).put("uri", rules.treeUri).put("owned", owned)
                .put("interval", rules.intervalMinutes).put("wifi", rules.wifiOnly)
                .put("metered", rules.allowMetered).put("charging", rules.chargingOnly)
                .put("max", rules.maxBytes).put("hidden", rules.includeHidden).put("exclude", JSONArray(rules.exclusions))
            current.value = rules
            preview.value = null
            run(bound, selection)
        }
    }

    private fun conditions(bound: BoundDrive, rules: FolderRules): FolderConditions {
        check(active(bound))
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val cap = network.getNetworkCapabilities(network.activeNetwork)
        val online = cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val permitted = resolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == rules.treeUri }
        return FolderConditions(bound.drive.account.takeIf { online }, bound.drive.chatId, rules.treeUri.takeIf { permitted },
            cap?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            app.getSystemService(BatteryManager::class.java)?.isCharging == true, network.isActiveNetworkMetered,
            System.currentTimeMillis(), plan.optLong("last", 0L))
    }

    /** A concrete local documents provider gives a verifiable parent/child relation for every node. */
    private suspend fun scan(rules: FolderRules) = withContext(Dispatchers.IO) {
        val tree = Uri.parse(rules.treeUri)
        check(tree.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(tree))
        check(rules.copy(exclusions = emptySet()).includes("probe", 0))
        val root = DocumentsContract.getTreeDocumentId(tree)
        check(root.substringBefore(':').isNotBlank() && ':' in root && !root.endsWith(':'))
        val pending = ArrayDeque<String>().apply { add(root) }
        val entries = mutableListOf<FolderEntry>()
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        var skipped = 0
        var visited = 0
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            checkNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
                while (cursor.moveToNext()) {
                    ensureActive()
                    check(++visited <= 5000)
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    check(id == "$parent/$name" && '/' !in name)
                    val path = id.removePrefix("$root/")
                    val folder = cursor.getString(2) == Document.MIME_TYPE_DIR
                    val bytes = if (folder) 0L else if (cursor.isNull(3)) -1L else cursor.getLong(3)
                    val protected = !folder && name.substringAfterLast('.', "").lowercase() in setOf("txt","zip","w2t")
                    if (!rules.includes(path, bytes, protected)) { skipped++; continue }
                    if (folder) pending.add(id)
                    else entries += FolderEntry(DocumentsContract.buildDocumentUriUsingTree(tree, id),
                        path, bytes, cursor.getLong(4))
                }
                check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
            }
        }
        FolderPreview(rules, entries.sortedBy { it.path }, skipped)
    }

    private suspend fun run(bound: BoundDrive, selection: FolderPreview) {
        val rules = selection.rules
        done.value = 0
        val state = plan
        val index = state.optJSONObject("index") ?: JSONObject().also { state.put("index", it) }
        state.put("pending", true)
        withContext(Dispatchers.IO) { save(bound, state) }
        check(scan(rules).entries == selection.entries)
        for (entry in selection.entries) {
            check(rules.ready(conditions(bound, rules), true))
            val id = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("folder-", ".part", app.cacheDir)
                try {
                    check(entry.size <= app.cacheDir.usableSpace / 2)
                    checkNotNull(resolver.openInputStream(entry.uri)).use { source ->
                        tmp.outputStream().use { out ->
                            val buffer = ByteArray(131072)
                            var count = 0L
                            while (true) {
                                ensureActive()
                                val n = source.read(buffer)
                                if (n < 0) break
                                count += n
                                check(count <= entry.size)
                                out.write(buffer, 0, n)
                            }
                            check(count == entry.size)
                        }
                    }
                    val digest = fullHash(tmp)
                    val prior = index.optJSONObject(entry.path)
                    if (prior?.optString("hash") == digest && prior.optBoolean("done")) return@withContext null
                    val existing = prior?.optString("id")?.let { files.getFile(it) }
                        ?.takeIf { it.localPath?.let { path -> fullHash(File(path)) == digest } == true }
                    val file = existing ?: run {
                        val folder = entry.path.substringBeforeLast('/', "")
                        val parent = files.resolveImportFolder(folder, null)
                        files.importLocalFile(tmp.path, parent, entry.path.substringAfterLast('/')).getOrNull()
                            ?: error("Local import failed")
                    }
                    check(fullHash(File(checkNotNull(file.localPath))) == digest)
                    index.put(entry.path, JSONObject().put("hash", digest).put("id", file.id))
                    save(bound, state)
                    file.id
                } finally { tmp.delete() }
            } ?: continue
            check(rules.ready(conditions(bound, rules), true))
            val taskId = session.queue.enqueueFolderUpload(bound, id).getOrNull() ?: error("Queue unavailable")
            try {
                val item = session.queue.tasks.map { all -> all.firstOrNull { it.id == taskId } }
                    .first { it?.state?.isActive != true }
                check(item?.state == TransferState.COMPLETED)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { if (active(bound)) session.queue.pause(taskId) }
                throw e
            }
            index.getJSONObject(entry.path).put("done", true)
            done.value++
            withContext(Dispatchers.IO) { save(bound, state) }
        }
        state.put("pending", false).put("last", System.currentTimeMillis())
        withContext(Dispatchers.IO) { save(bound, state) }
        status.value = ScanState.COMPLETE
    }
}
