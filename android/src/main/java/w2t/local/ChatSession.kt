package w2t.local

import android.app.Application
import com.drdisagree.teledrive.R
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.*
import kotlinx.coroutines.*
import java.time.ZoneId
import java.io.File

internal data class ReviewState(val staged: Snapshot, val candidates: List<IdentityCandidate>, val scope: String?)

internal class ChatSession(app: Application) : AndroidViewModel(app) {
    val library = Library(app)
    var current by mutableStateOf<Snapshot?>(null)
    // Kept only in the activity ViewModel across recreation. Never save senders or text in a Bundle.
    var readerPosition: ReaderPosition? = null
    val search = ConversationSearch()
    var searchOpen by mutableStateOf(false)
    var query by mutableStateOf("")
    var searchAnchor by mutableStateOf<Int?>(null)
        private set
    var statusRevision by mutableIntStateOf(0)
        private set
    private var readerJob: Job? = null
    private var indexing: Job? = null

    val folders = ChatFolders(app)

    fun leaveLocked() {
        if (folders.folder != ChatFolder.LOCKED) return
        readerJob?.cancel()
        if (current?.conversationId in folders.locked) close(false)
        folders.enter(ChatFolder.HOME)
        groupTab = null
        clearSearch()
    }

    fun clearSearch() {
        folders.kind = null
        query = ""
        searchOpen = false
    }

    private fun warmSearch(chat: Snapshot) {
        if (!chat.saved) return
        indexing?.cancel()
        indexing = viewModelScope.launch(Dispatchers.IO) {
            try { search.remember(chat) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Rebuild from the committed transcript at the next search. */ }
        }
    }

    // Reading an unrelated chat must never cancel an import or replace its progress job.
    fun readConversation(record: Record, hit: SearchHit?) {
        val token = generation
        readerJob?.cancel()
        readerJob = viewModelScope.launch {
            try {
                val chat = withContext(Dispatchers.IO) { library.openForReading(record) }
                if (token != generation || !library.isVisible(record) || !folders.accessible(record.conversationId)) return@launch
                if (hit != null) check(chat.hash == hit.revision && (hit.row == null || hit.row in chat.messages.indices))
                readerPosition = null
                searchAnchor = hit?.row
                if (searchOpen) folders.rememberHit(record.conversationId)
                current = chat
                warmSearch(chat)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (token == generation) { problem = R.string.w_problem; error = true; refresh() }
            }
        }
    }
    var review by mutableStateOf<ReviewState?>(null)
    var libraryLoaded by mutableStateOf(false)
        private set
    var imported by mutableStateOf<String?>(null)
    var records by mutableStateOf(emptyList<Record>())
    var trashed by mutableStateOf(emptyList<Record>())
    var sources by mutableStateOf(emptyList<Uri>())
    lateinit var cloud: w2t.cloud.CloudSession
    val app get() = getApplication<Application>()
    private val prefs get() = app.getSharedPreferences("chat.import",0)
    var splitChats by mutableStateOf(prefs.getBoolean("split-chats", true))
        private set
    var groupTab by mutableStateOf<Boolean?>(null)
    private val typeOverrides = mutableStateMapOf<String, Boolean?>()

    fun changeSplitChats(enabled: Boolean) {
        splitChats = enabled
        groupTab = null
        prefs.edit().putBoolean("split-chats", enabled).apply()
    }

    fun groupOverride(id: String): Boolean? {
        if (id in typeOverrides) return typeOverrides[id]
        val key = "group/$id"
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    }

    fun changeGroup(id: String, choice: Boolean?, automatic: Boolean) {
        val key = "group/$id"
        prefs.edit().apply {
            if (choice == null) remove(key) else putBoolean(key, choice)
        }.apply()
        typeOverrides[id] = choice
        folders.favorites = false
        groupTab = choice ?: automatic
    }

    var busy by mutableStateOf(false)
    var problem by mutableIntStateOf(R.string.w_problem)
    var importing by mutableStateOf(false)
    var error by mutableStateOf(false)
    var progress by mutableLongStateOf(0L)
    private var expected: String? = null
    var choices by mutableStateOf(emptyList<String>())
    var job: Job? = null
    private var pending: File? = null
    private val mediaState = app.getSharedPreferences("media-sync", 0)
    private val binding get() = mediaState.getString("binding", null)
    private val google get() = mediaState.getString(w2t.firebase.GOOGLE_OWNER, null)
    private var previousGoogle = google
    private var reviewRestore: Job? = null
    private var generation = 0
    private val accountListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.substringBefore('/') in setOf("pending", "retry-count", "retry-at",
                "limited", "unavailable", "archive-ready", "verified", "binding", "missing", "before-setup",
                "revision", "tombstone", "trash", "google-receipt"))
            statusRevision++
        if (key == "binding" || key == w2t.firebase.GOOGLE_OWNER || key == null) {
            if (observedBinding != binding || previousGoogle != google) {
                previousGoogle = google
                observedBinding = binding
                leaveLocked()
                generation++
                readerJob?.cancel()
                indexing?.cancel()
                search.clear()
                clearSearch()
                searchAnchor = null
                job?.cancel()
                review = null
                current = null
                records = emptyList()
                trashed = emptyList()
                readerPosition = null
                imported = null
                cancelChoice()
                restoreReview(false)
                refresh()
            }
        }
    }
    private var observedBinding = binding

    init {
        mediaState.registerOnSharedPreferenceChangeListener(accountListener)
        restoreReview(true)
        refresh()
    }

    private fun restoreReview(clean: Boolean) {
        reviewRestore?.cancel()
        val scope = binding
        val token = generation
        reviewRestore = viewModelScope.launch {
            val restored = withContext(Dispatchers.IO) {
                if (clean) library.cleanInterruptedImports()
                library.restorePendingReview()
            }
            if (restored != null && scope == binding && token == generation && review == null) {
                review = ReviewState(restored.first, restored.second, scope)
            }
        }
    }

    fun ownsReview(value: ReviewState) = value.scope == binding && value.candidates.all { library.isVisible(it.record) }
    private var refreshing: Job? = null
    /** Every committed conversation is listed immediately, regardless of cloud state. */
    fun refresh() {
        refreshing?.cancel()
        val token = generation
        refreshing = viewModelScope.launch {
            val (active, trash) = withContext(Dispatchers.IO) {
                val all = library.allRecords()
                all.filter(library::isVisible) to all.filter(library::isInVisibleTrash)
            }
            if (token != generation) return@launch
            search.retain(active.mapTo(hashSetOf()) { it.conversationId })
            records = active
            trashed = trash
            libraryLoaded = true
        }
    }

    fun retry(record: Record) {
        if (!library.isVisible(record)) return
        val token = generation
        viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) { library.open(record) }
                if (token == generation && library.isVisible(record)) cloud.enqueue(snapshot)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = R.string.w_problem; error = true }
        }
    }
    fun cancelChoice() {
        sources = emptyList()
        choices = emptyList()
        expected = null
    }

    fun receive(uris: List<Uri>) {
        // On a cold share or picker return, the previous process may have left a
        // comparison. Do not replace it with a new staging job while it is loading.
        val restoring = reviewRestore
        if (restoring?.isActive == true) {
            val token = generation
            viewModelScope.launch {
                restoring.join()
                if (token == generation) receive(uris)
            }
            return
        }
        if (review != null || busy || sources.isNotEmpty()) {
            problem = R.string.share_chat_busy
            error = true
            return
        }
        if (uris.isEmpty() || uris.size > 10000 || uris.any { it.scheme != "content" } ||
            current?.saved == false ||
            Exports.active.value?.automatic == false) { error = true; return }
        readerJob?.cancel()
        current = null
        readerPosition = null
        searchAnchor = null
        clearSearch()
        sources = uris.distinct()
        error = false
        choices = emptyList()
        expected = null
        importChat()
    }

    fun load(isImport: Boolean = false, fn: suspend () -> Snapshot?) {
        if (busy || Exports.active.value?.automatic == false) return
        busy = true; importing = isImport; problem = R.string.w_problem; error = false; progress = 0
        val token = generation
        job = viewModelScope.launch {
            var complete = false
            try {
                val loaded = withContext(Dispatchers.IO) {
                    fn().also { if (it != null && !it.saved) pending = it.dir }
                }
                complete = true
                if (!isImport) {
                    readerPosition = null
                    searchAnchor = null
                    current = loaded
                }
                pending = null
                sources = emptyList()
                choices = emptyList()
                refresh()
                if (isImport) loaded?.let { chat ->
                    if (chat.saved) {
                        imported = chat.conversationId
                        warmSearch(chat)
                    }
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
                                folder = chat.title, zoneId = chat.zone, groupByType = prefs.getBoolean("type", true),
                                conversationId = chat.conversationId, combineVisuals = prefs.getBoolean("combineVisuals", true)),
                                chat.title, source = chat, automatic = true,
                                conversationId = chat.conversationId))
                        }.onFailure { Exports.failed.value = true }
                    }
                }
            } catch (e: CancellationException) {
                if (isImport) refresh()
                pending?.takeUnless { File(it, ".review.json").exists() }?.deleteRecursively()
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
                // A cancelled or failed decision must not leave the surviving comparison
                // hidden until a process restart. Rebuild from the protected staging file.
                if (isImport && !complete && review == null && token == generation && choices.isEmpty())
                    restoreReview(false)
            }
        }
    }
    fun importChat(index: Int? = null) = load(true) {
        val scope = binding
        val zone = prefs.getString("zone",null) ?: ZoneId.systemDefault().id
        val day = prefs.getBoolean("day", true)
        val staged = library.stage(sources, "", zone, day, index, expected) { progress = it }
        try {
            currentCoroutineContext().ensureActive()
            val plan = library.plan(staged)
            check(binding == scope)
            when (plan) {
                ImportPlan.Trashed -> {
                    staged.dir.deleteRecursively()
                    problem = R.string.w_chat_removed
                    error = true
                    null
                }
                is ImportPlan.Identical -> library.commitIdentical(plan.record, staged)
                is ImportPlan.Merge -> library.commitMerge(plan.record, staged, plan.alignment)
                is ImportPlan.Review -> {
                    // Pause only this import. Nothing is committed until the user decides, and
                    // the decision point is recorded so a restart can present it again.
                    library.rememberReview(staged, plan.candidates)
                    if (binding == scope) review = ReviewState(staged, plan.candidates, scope)
                    staged
                }
                ImportPlan.New -> library.commitNew(staged, waitForCloud = true)
            }
        } catch (e: Throwable) {
            if (!File(staged.dir, ".review.json").exists() && review?.staged !== staged && staged.dir.isDirectory) staged.dir.deleteRecursively()
            throw e
        }
    }

    fun resolveReviewMerge(candidate: IdentityCandidate) {
        val pendingReview = review?.takeIf(::ownsReview) ?: return
        if (candidate !in pendingReview.candidates || busy || Exports.active.value?.automatic == false) return
        val alignment = candidate.alignment ?: return
        review = null
        load(true) {
            check(ownsReview(pendingReview))
            library.commitMerge(candidate.record, pendingReview.staged, alignment)
        }
    }

    fun resolveReviewNew() {
        if (busy || Exports.active.value?.automatic == false) return
        val pendingReview = review?.takeIf(::ownsReview) ?: return
        review = null
        load(true) {
            check(ownsReview(pendingReview))
            val fingerprint = library.fingerprintOf(pendingReview.staged)
            for (candidate in pendingReview.candidates) {
                library.rememberSeparation(candidate.record.conversationId, pendingReview.staged.hash, fingerprint)
            }
            check(ownsReview(pendingReview))
            library.commitNew(pendingReview.staged, waitForCloud = true)
        }
    }

    /** Cancel mutates nothing in the library; only this import's staging is removed. */
    fun cancelReview() {
        val pendingReview = review?.takeIf(::ownsReview) ?: return
        review = null
        cancelChoice()
        // Cancellation is a decision: the comparison must not reappear after a restart.
        library.forgetReview(pendingReview.staged)
        viewModelScope.launch(Dispatchers.IO) { pendingReview.staged.dir.deleteRecursively() }
    }
    fun close(delete: Boolean, keepMedia: Boolean = false) {
        val s = current ?: return
        if (!delete && s.saved) {
            current = null
            searchAnchor = null
            readerPosition = null
            return
        }
        if (delete && (Exports.active.value != null || (::cloud.isInitialized && cloud.syncingMedia))) return
        load {
            if (delete && s.saved) {
                check(library.trashConversation(s.conversationId, keepMedia))
                if (::cloud.isInitialized) withContext(Dispatchers.Main) { cloud.resumeQueue() }
            }
            else if (!s.saved) {
                check(s.dir.deleteRecursively())
                library.clearCache(s.dir)
            }
            null
        }
    }
    fun restoreFromTrash(record: Record) = load {
        check(library.restoreTrash(record.conversationId))
        if (::cloud.isInitialized) {
            val restored = library.records().single { it.conversationId == record.conversationId }
            val chat = library.open(restored)
            withContext(Dispatchers.Main) {
                cloud.autoSync(chat)
                cloud.resumeQueue()
            }
        }
        null
    }
    override fun onCleared() {
        mediaState.unregisterOnSharedPreferenceChangeListener(accountListener)
        search.clear()
        val s = current
        if (s != null && !s.saved && Exports.active.value == null) {
            Thread { s.dir.deleteRecursively() }.start()
        }
    }
}
