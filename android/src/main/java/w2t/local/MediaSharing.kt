package w2t.local

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassAlertDialog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.*
import w2t.cloud.ShareItem

internal val LocalMediaSharing = staticCompositionLocalOf<MediaSharing> { error("Missing share host") }

@Composable
internal fun rememberMediaSharing(vm: ChatSession): MediaSharing {
    val context = LocalContext.current
    val prefs = remember(vm) { vm.app.getSharedPreferences("media-sync", Context.MODE_PRIVATE) }
    var binding by remember(prefs) { mutableStateOf(prefs.getString("binding", null)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "binding") binding = prefs.getString("binding", null)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val scope = rememberCoroutineScope()
    val controller = remember(vm, context, binding) { MediaSharing(context, vm, scope, binding) }
    DisposableEffect(controller) {
        controller.recover()
        onDispose { controller.stop() }
    }
    return controller
}

private fun Snapshot.ref(index: Int, row: Int?, estimate: Long): ShareRef {
    val slot = positions.getOrElse(index) { index }
    if (row != null) check(links.linked[row] == index)
    else check(occurrences[index].orEmpty().size <= 1)
    val archivalBytes = occurrence(index, row)?.bytes?.takeIf { it > 0L } ?: 0L
    return ShareRef(conversationId, hash, slot, row, maxOf(estimate, archivalBytes))
}

private val journalLock = Any()

internal class MediaSharing(
    private val context: Context, private val vm: ChatSession, private val scope: CoroutineScope,
    private val binding: String?
) {
    private val prefs = vm.app.getSharedPreferences("media-sync", Context.MODE_PRIVATE)
    private val journal = AtomicFile(File(vm.app.noBackupFilesDir, "share-${binding?.takeIf {
        it.matches(Regex("[a-f0-9]{64}"))
    } ?: "local"}.pending"))
    private var running: Job? = null
    var plan by mutableStateOf<SharePlan?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var progress by mutableIntStateOf(0)
        private set
    var problem by mutableIntStateOf(0)
        private set

    private fun checkScope() = check(prefs.getString("binding", null) == binding)

    private suspend fun store(value: SharePlan?) = withContext(Dispatchers.IO) {
        synchronized(journalLock) {
            checkScope()
            if (value == null) {
                journal.delete()
            } else {
                val stream = journal.startWrite()
                try {
                    val out = DataOutputStream(stream.buffered())
                    value.write(out)
                    out.flush()
                    journal.finishWrite(stream)
                } catch (e: Throwable) {
                    journal.failWrite(stream)
                    throw e
                }
            }
        }
    }

    fun recover() {
        running = scope.launch {
            val saved = withContext(Dispatchers.IO) {
                synchronized(journalLock) {
                    runCatching {
                        DataInputStream(journal.openRead().buffered()).use { SharePlan.read(it) }
                    }.getOrNull()?.takeIf {
                        val valid = System.currentTimeMillis() - it.created in 0L until SHARE_TTL
                        if (!valid) journal.delete()
                        valid
                    }
                }
            }
            if (!busy) plan = saved
        }
    }

    fun start(snapshot: Snapshot, items: List<ShareItem>, text: String? = null) {
        val chosen = items.toList()
        if (chosen.isEmpty()) return
        prepare {
            SharePlan(chosen.map { item ->
                snapshot.ref(item.attachment, item.message, snapshot.media[item.attachment].length())
            }, text.orEmpty())
        }
    }

    fun start(rows: List<MediaRow>) {
        val chosen = rows.toList()
        if (chosen.isEmpty()) return
        prepare {
            // Parse one transcript at a time. Fill the original positions even in cross-chat views.
            val parts = arrayOfNulls<ShareRef>(chosen.size)
            for ((id, group) in chosen.indices.groupBy { checkNotNull(chosen[it].chat).conversationId }) {
                currentCoroutineContext().ensureActive()
                val record = checkNotNull(chosen[group.first()].chat)
                check(vm.library.readable(record))
                val chat = vm.library.open(record)
                check(chat.conversationId == id)
                for (at in group) {
                    parts[at] = chosen[at].referenceIn(chat)
                }
            }
            SharePlan(parts.map { checkNotNull(it) })
        }
    }

    fun retry() = prepare { checkNotNull(plan).copy(offered = false) }
    fun next() = prepare { checkNotNull(plan).next() }
    fun stop() { running?.cancel() }
    fun discard() {
        if (busy) return
        problem = 0
        plan = null
        running = scope.launch {
            try { store(null) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = R.string.share_batch_failure }
        }
    }

    private fun prepare(snapshot: suspend () -> SharePlan) {
        if (busy) return
        running?.cancel()
        busy = true
        progress = 0
        problem = 0
        running = scope.launch {
            val leases = ShareLeases(vm.app)
            val readers = mutableListOf<java.io.Closeable>()
            try {
                val batch = withContext(Dispatchers.IO) { checkScope(); snapshot() }
                // Preserve the requested cursor in memory even if low space stops the journal write.
                // Retry must not repeat the previous (already offered) hundred items.
                plan = batch
                progress = batch.start
                batch.batch.map { it.chat }.distinct().forEach { readers += vm.library.acquireReader(it) }
                store(batch)
                withContext(Dispatchers.IO) {
                    val records = vm.library.mediaRecords().associateBy { it.conversationId }
                    var previous: Snapshot? = null
                    val reused = mutableMapOf<String, File>()
                    batch.prepare(vm.app.cacheDir.usableSpace, { progress = it }) { ref ->
                        checkScope()
                        val chat = previous?.takeIf { it.conversationId == ref.chat }
                            ?: vm.library.open(records.getValue(ref.chat)).also { previous = it }
                        val index = ref.itemIn(chat).attachment
                        val expected = chat.archivalTarget(index, ref.row)?.digest
                            ?: chat.occurrence(index, ref.row)?.takeIf { it.verified && it.archival.length == 64 }?.archival
                        val file = expected?.let(reused::get) ?: vm.cloud.archivalFile(chat, index, ref.row)
                        if (expected != null) reused[expected] = file
                        leases.add(file, chat.exportName(index), expected)
                    }
                }
                val visible = withContext(Dispatchers.IO) {
                    vm.library.mediaRecords().associateBy { it.conversationId }
                }
                check(batch.batch.all { visible[it.chat]?.meta?.optString("hash") == it.revision })
                checkScope()
                // Journal the uncertain handoff before invoking Android. A crash must never
                // silently skip these items or open another chooser on restart.
                val offered = batch.copy(offered = true)
                store(offered)
                plan = offered
                leases.launch(context, leases.intent(text = batch.text.takeIf { batch.start == 0 }), ::checkScope)
                if (!batch.hasNext) {
                    store(null)
                    plan = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = if (e is ShareSpaceException || e.message == "NO_SPACE") R.string.share_need_space
                    else R.string.share_batch_failure
            } finally {
                readers.forEach { it.close() }
                leases.discardUnsent()
                busy = false
            }
        }
    }
}

@Composable
internal fun MediaSharingDialog(sharing: MediaSharing) {
    val batch = sharing.plan
    val busy = sharing.busy
    val problem = sharing.problem
    if (batch == null && !busy && problem == 0) return
    val offered = batch?.offered == true && problem == 0
    GlassAlertDialog(
        onDismissRequest = { if (busy) sharing.stop() else sharing.discard() },
        title = { Text(stringResource(R.string.w_share_files)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    problem != 0 -> Text(stringResource(problem))
                    batch == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    busy -> {
                        Text(stringResource(R.string.share_progress, sharing.progress, batch.selection.size))
                        LinearProgressIndicator(
                            progress = { sharing.progress.toFloat() / batch.selection.size },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    offered -> Text(stringResource(R.string.share_offered, batch.start + 1, batch.end, batch.selection.size))
                    else -> Text(stringResource(R.string.share_paused, batch.start + 1, batch.end, batch.selection.size))
                }
                if (!busy && offered) {
                    TextButton(onClick = sharing::retry) { Text(stringResource(R.string.share_repeat)) }
                }
            }
        },
        dismissButton = {
            if (!busy && batch != null && (!offered || batch.hasNext)) {
                TextButton(onClick = sharing::discard) { Text(stringResource(R.string.w_cancel)) }
            }
        },
        confirmButton = {
            when {
                busy -> TextButton(onClick = sharing::stop) { Text(stringResource(R.string.share_pause)) }
                batch == null || offered && !batch.hasNext ->
                    TextButton(onClick = sharing::discard) { Text(stringResource(R.string.w_done)) }
                offered -> TextButton(onClick = sharing::next) { Text(stringResource(R.string.share_next)) }
                else -> TextButton(onClick = sharing::retry) { Text(stringResource(R.string.share_resume)) }
            }
        }
    )
}
