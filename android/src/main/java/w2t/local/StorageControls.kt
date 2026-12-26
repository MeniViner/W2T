package w2t.local

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import w2t.cloud.cachedPreviews
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.settings.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

private val limits = listOf(64, 128, 256, 512, 1000, 2000, 4000)
internal fun imageCacheLimit(context: Context): Long =
    context.getSharedPreferences("chat.import", 0).getInt("imageLimit", 1000).coerceIn(64, 4096) * 1_000_000L

internal fun overBudget(eligible: List<MediaRow>, budget: Long): List<MediaRow> {
    var bytes = eligible.sumOf { it.reclaimableBytes }
    if (bytes <= budget) return emptyList()
    return eligible.sortedBy { it.target.lastModified() }.takeWhile { row ->
        (bytes > budget).also { bytes -= row.reclaimableBytes }
    }
}

@Composable
internal fun StorageControls(vm: ChatSession) {
    val app = vm.app
    val prefs = app.getSharedPreferences("chat.import", 0)
    var keep by remember { mutableStateOf(prefs.getBoolean("keepFolders", true)) }
    var hide by remember { mutableStateOf(prefs.getBoolean("hideExpired", true)) }
    var limit by remember { mutableIntStateOf(limits.indexOf(prefs.getInt("imageLimit", 1000)).coerceAtLeast(0)) }
    val loader = remember { SingletonImageLoader.get(app) }
    var disk by remember { mutableLongStateOf(0L) }
    var memory by remember { mutableLongStateOf(0L) }
    val drive = vm.cloud.bound
    var revision by remember { mutableIntStateOf(0) }
    var copies by remember(drive) { mutableStateOf<List<MediaRow>?>(null) }
    var confirm by remember(drive) { mutableStateOf(false) }
    var cacheOnly by remember(drive) { mutableStateOf(false) }
    var failed by remember(drive) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun size(bytes: Long) = Formatter.formatShortFileSize(app, bytes)
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false; revision++ }
        }
    }
    LaunchedEffect(revision, drive) {
        withContext(Dispatchers.IO) {
            disk = loader.diskCache?.size ?: 0L
            memory = (loader.memoryCache?.size ?: 0L) + (cachedPreviews(drive)?.size ?: 0)
        }
        copies = null
        if (drive != null) try {
            val inventory = withTimeoutOrNull(30000L) { vm.cloud.inventory(drive) } ?: error("timeout")
            copies = withContext(Dispatchers.IO) {
                catalog(app, vm.library, emptyList(), inventory, chatsOnly = true).rows.eligibleCopies()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val cached = remember(copies) {
        val root = java.io.File(app.cacheDir, "chat-media")
        copies.orEmpty().filter { it.target.startsWith(root) }
    }
    val cacheSize = cached.sumOf { it.reclaimableBytes }
    val amount = size(copies.orEmpty().sumOf { it.reclaimableBytes })
    SettingsGroup(tr(R.string.st_files)) {
        add { SettingsSwitchRow(tr(R.string.st_folders), keep, {
            keep = it
            prefs.edit().putBoolean("keepFolders", it).apply()
        }, subtitle = tr(R.string.st_hint), icon = Icons.Rounded.AccountTree) }
    }
    SettingsGroup(tr(R.string.st_space)) {
        add { SettingsClickRow(tr(R.string.rc_files_free), { cacheOnly = false; confirm = true }, when {
            drive == null -> tr(R.string.st_check)
            failed -> tr(R.string.w_problem)
            copies == null -> tr(R.string.v5_check)
            else -> tr(R.string.f_reclaimable, amount)
        }, icon = Icons.Rounded.CleaningServices, enabled = !busy && !copies.isNullOrEmpty()) }
        add { SettingsClickRow(tr(R.string.st_clear), {
            if (cached.isEmpty()) action { loader.diskCache?.clear() }
            else { cacheOnly = true; confirm = true }
        }, size(disk + cacheSize), icon = Icons.Rounded.ClearAll, enabled = !busy && disk + cacheSize > 0) }
        add { SettingsClickRow(tr(R.string.st_thumbs), { action { loader.memoryCache?.clear(); cachedPreviews(drive)?.clear() } },
            size(memory), icon = Icons.Rounded.HideImage, enabled = !busy && memory > 0) }
        add {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Rounded.SdStorage, null)
                    Text(tr(R.string.st_limit), Modifier.weight(1f))
                    Text(size(limits[limit] * 1_000_000L))
                }
                Slider(limit.toFloat(), { limit = it.roundToInt() }, valueRange = 0f..limits.lastIndex.toFloat(),
                    steps = limits.size - 2, onValueChangeFinished = {
                        prefs.edit().putInt("imageLimit", limits[limit]).apply()
                    })
                Text(tr(R.string.st_restart), style = MaterialTheme.typography.bodySmall)
            }
        }
        add { SettingsSwitchRow(tr(R.string.st_auto), hide, {
            hide = it
            prefs.edit().putBoolean("hideExpired", it).apply()
            vm.refresh()
        }, subtitle = tr(R.string.st_hide) + " · " + tr(R.string.st_month), icon = Icons.Rounded.AutoDelete) }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) TextButton({ failed = false; revision++ }) { Text(tr(R.string.chat_retry)) }
    if (confirm && drive != null) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(tr(if (cacheOnly) R.string.st_clear else R.string.rc_files_free)) },
        text = { Text(tr(R.string.st_free, if (cacheOnly) size(disk + cacheSize) else amount)) },
        dismissButton = { TextButton({ confirm = false }) { Text(tr(R.string.w_cancel)) } },
        confirmButton = { Button({
            confirm = false
            val rows = if (cacheOnly) cached else copies.orEmpty()
            action {
                if (cacheOnly) loader.diskCache?.clear()
                for (row in rows) {
                    currentCoroutineContext().ensureActive()
                    vm.cloud.verifyBackup(drive, checkNotNull(row.backup))
                    check(drive === vm.cloud.bound && vm.library.evictVerified(row))
                }
                withContext(Dispatchers.Main) { vm.refresh() }
            }
        }) { Text(tr(R.string.rc_files_free)) } })
}
