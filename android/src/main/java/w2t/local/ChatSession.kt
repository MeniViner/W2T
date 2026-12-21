package w2t.local

import android.app.Application
import com.drdisagree.teledrive.R
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.*
import kotlinx.coroutines.*
import java.time.ZoneId
import java.io.File

internal data class ReviewState(val staged: Snapshot, val candidates: List<IdentityCandidate>)

internal class ChatSession(app: Application) : AndroidViewModel(app) {
    val library = Library(app)
    var current by mutableStateOf<Snapshot?>(null)
    var review by mutableStateOf<ReviewState?>(null)
    var records by mutableStateOf(emptyList<Record>())
    var sources by mutableStateOf(emptyList<Uri>())
    lateinit var cloud: w2t.cloud.CloudSession
    val app get() = getApplication<Application>()
    private val prefs get() = app.getSharedPreferences("chat.import",0)
    var busy by mutableStateOf(false)
    var problem by mutableIntStateOf(R.string.w_problem)
    var importing by mutableStateOf(false)
    var error by mutableStateOf(false)
    var progress by mutableLongStateOf(0L)
    private var expected: String? = null
    var choices by mutableStateOf(emptyList<String>())
    var job: Job? = null
    private var pending: File? = null
    init {
        // A pending identity decision survives process death: its staging directory is protected
        // from cleanup and its comparison is rebuilt from the current library.
        viewModelScope.launch {
            val restored = withContext(Dispatchers.IO) {
                library.cleanInterruptedImports()
                library.restorePendingReview()
            }
            if (restored != null && review == null) review = ReviewState(restored.first, restored.second)
        }
        refresh()
    }
    private var refreshing: Job? = null
    /** Every committed conversation is listed immediately, regardless of cloud state. */
    fun refresh() {
        refreshing?.cancel()
        refreshing = viewModelScope.launch {
            records = withContext(Dispatchers.IO) { library.records() }
        }
    }

    fun retry(record: Record) {
        load { cloud.enqueue(withContext(Dispatchers.IO) { library.open(record) }); null }
    }
    fun cancelChoice() {
        sources = emptyList()
        choices = emptyList()
        expected = null
    }

    fun receive(uris: List<Uri>) {
        if (uris.isEmpty() || uris.size > 10000 || uris.any { it.scheme != "content" } ||
            current?.saved == false || busy || review != null ||
            Exports.active.value?.automatic == false) { error = true; return }
        current = null
        sources = uris.distinct()
        error = false
        choices = emptyList()
        expected = null
        importChat()
    }

    fun load(isImport: Boolean = false, fn: suspend () -> Snapshot?) {
        if (busy || Exports.active.value?.automatic == false) return
        busy = true; importing = isImport; problem = R.string.w_problem; error = false; progress = 0
        job = viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    fn().also { if (it != null && !it.saved) pending = it.dir }
                }
                current = if (isImport) null else loaded
                pending = null
                sources = emptyList()
                choices = emptyList()
                refresh()
                if (isImport) loaded?.let { chat ->
                    if (chat.saved && ::cloud.isInitialized) cloud.autoSync(chat)
                    if (chat.saved && chat.media.isNotEmpty() && prefs.getBoolean("downloads", false)) {
                        val items = withContext(Dispatchers.IO) {
                            val preparer = w2t.save.ArchiveMediaPreparer(app)
                            chat.downloadItems { att ->
                                preparer.inspectCaptureMillis(chat.media[att], chat.exportName(att),
                                    chat.zone, chat.messageFor(att)?.epochMillis)
                            }
                        }
                        if (items.isNotEmpty()) runCatching {
                            Exports.start(app, ExportBatch(items, null, w2t.save.SaveOptions(
                                folder = chat.title, zoneId = chat.zone), chat.title, automatic = true,
                                conversationId = chat.conversationId))
                        }.onFailure { Exports.failed.value = true }
                    }
                }
            } catch (e: CancellationException) {
                pending?.deleteRecursively()
                pending = null
                throw e
            } catch (e: w2t.ingest.TranscriptChoice) { expected = e.hash; choices = e.paths }
            catch (e: w2t.ingest.OperationFailure) {
                problem = when (e.code) {
                    "NO_SPACE" -> R.string.w_no_space
                    "ARCHIVE_LIMIT" -> R.string.w_limit
                    "NO_TRANSCRIPT" -> R.string.w_no_chat
                    "PERMISSION_LOST" -> R.string.w_lost
                    "ZIP_INVALID" -> R.string.w_broken
                    "SOURCE_CHANGED" -> R.string.w_changed
                    else -> R.string.w_problem
                }
                error = true
            } catch (_: Exception) { error = true }
            finally {
                if (error || choices.isEmpty()) cancelChoice()
                busy = false
            }
        }
    }
    fun importChat(index: Int? = null) = load(true) {
        val zone = prefs.getString("zone",null) ?: ZoneId.systemDefault().id
        val day = prefs.getBoolean("day", true)
        val staged = library.stage(sources, "", zone, day, index, expected) { progress = it }
        try {
            currentCoroutineContext().ensureActive()
            when (val plan = library.plan(staged)) {
                is ImportPlan.Identical -> library.commitIdentical(plan.record, staged)
                is ImportPlan.Merge -> library.commitMerge(plan.record, staged, plan.alignment)
                is ImportPlan.Review -> {
                    // Pause only this import. Nothing is committed until the user decides, and
                    // the decision point is recorded so a restart can present it again.
                    library.rememberReview(staged, plan.candidates)
                    review = ReviewState(staged, plan.candidates)
                    staged
                }
                ImportPlan.New -> library.commitNew(staged, waitForCloud = true)
            }
        } catch (e: Throwable) {
            if (review?.staged !== staged && staged.dir.isDirectory) staged.dir.deleteRecursively()
            throw e
        }
    }

    fun resolveReviewMerge(candidate: IdentityCandidate) {
        val pendingReview = review ?: return
        val alignment = candidate.alignment ?: return
        review = null
        load(true) {
            library.commitMerge(candidate.record, pendingReview.staged, alignment)
        }
    }

    fun resolveReviewNew() {
        val pendingReview = review ?: return
        review = null
        load(true) {
            val fingerprint = library.fingerprintOf(pendingReview.staged)
            for (candidate in pendingReview.candidates) {
                library.rememberSeparation(candidate.record.conversationId, pendingReview.staged.hash, fingerprint)
            }
            library.commitNew(pendingReview.staged, waitForCloud = true)
        }
    }

    /** Cancel mutates nothing in the library; only this import's staging is removed. */
    fun cancelReview() {
        val pendingReview = review ?: return
        review = null
        cancelChoice()
        // Cancellation is a decision: the comparison must not reappear after a restart.
        library.forgetReview(pendingReview.staged)
        viewModelScope.launch(Dispatchers.IO) { pendingReview.staged.dir.deleteRecursively() }
    }
    fun close(delete: Boolean) {
        val s = current ?: return
        if (delete && (Exports.active.value != null || (::cloud.isInitialized && cloud.syncingMedia))) return
        load {
            if (delete || !s.saved) {
                check(s.dir.deleteRecursively())
                library.clearCache(s.dir)
            }
            null
        }
    }
    override fun onCleared() {
        val s = current
        if (s != null && !s.saved && Exports.active.value == null) {
            Thread { s.dir.deleteRecursively() }.start()
        }
    }
}
