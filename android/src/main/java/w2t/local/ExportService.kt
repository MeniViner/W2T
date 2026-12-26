package w2t.local

import android.app.*
import android.content.*
import android.net.Uri
import android.os.IBinder
import com.drdisagree.teledrive.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import w2t.save.*
import java.io.File
import java.util.UUID

internal data class ExportItem(val file: File, val date: Long?, val sender: String?, val name: String = file.name)
internal data class ExportBatch(val items: List<ExportItem>, val tree: Uri?, val options: SaveOptions,
    val title: String, val source: Snapshot, val id: String = UUID.randomUUID().toString(), val automatic: Boolean = false,
    val conversationId: String = source.conversationId, val owner: String? = null)

internal object Exports {
    val active = MutableStateFlow<ExportBatch?>(null)
    val failed = MutableStateFlow(false)
    val completed = MutableStateFlow(0)
    var job: Job? = null
    private val queued = ArrayDeque<ExportBatch>()
    fun advance(running: Boolean): ExportBatch? {
        if (!running) queued.clear()
        completed.value = 0
        return queued.removeFirstOrNull().also { active.value = it }
    }
    fun start(context: Context, request: ExportBatch) {
        val batch = request.copy(owner = context.getSharedPreferences("media-sync", 0).getString("binding", null))
        if (batch.items.isEmpty()) return
        if (!active.compareAndSet(null,batch)) {
            check(batch.automatic && active.value?.automatic == true)
            queued.addLast(batch)
            return
        }
        failed.value = false
        completed.value = 0
        try {
            context.startForegroundService(Intent(context, ExportService::class.java).putExtra("batch", batch.id))
        } catch (e: Exception) {
            active.value = null
            throw e
        }
    }
    fun history(c: Context) = File(c.noBackupFilesDir,"receipts").apply { mkdirs() }
}

class ExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onBind(intent: Intent?): IBinder? = null
    private fun notification(done: Int, batch: ExportBatch): Notification {
        val cancel = PendingIntent.getService(this, 1, Intent(this, ExportService::class.java)
            .setAction("w2t.cancel").putExtra("batch", batch.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,"w2t.export")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.w_saving))
            .setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(batch.items.size,done,false)
            .addAction(Notification.Action.Builder(null,getString(R.string.w_cancel),cancel).build()).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val batch = Exports.active.value ?: run { stopSelf(); return START_NOT_STICKY }
        if (intent?.getStringExtra("batch") != batch.id) return START_NOT_STICKY
        if (intent.action == "w2t.cancel") { Exports.job?.cancel(); return START_NOT_STICKY }
        if (Exports.job != null) return START_NOT_STICKY
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("w2t.export",getString(R.string.w_saving),NotificationManager.IMPORTANCE_LOW))
        startForeground(402,notification(0,batch))
        runBatch(batch,nm)
        return START_NOT_STICKY
    }

    private fun runBatch(batch: ExportBatch, nm: NotificationManager) {
        Exports.job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val log = File(Exports.history(this@ExportService), "${System.currentTimeMillis()}-${batch.id}.jsonl")
                    fun record(row: JSONObject) = log.appendText(row.toString() + "\n")
                    record(JSONObject().put("title",batch.title).put("tree",batch.tree?.toString()).put("total",batch.items.size))
                    val library = Library(this@ExportService)
                    val prefs = getSharedPreferences("media-sync", 0)
                    library.acquireReader(batch.conversationId).use {
                        for ((i,item) in batch.items.withIndex()) {
                            ensureActive()
                            check(prefs.getString("binding", null) == batch.owner)
                            if (batch.source.saved) check(library.acceptsExport(batch.source, item.file))
                            val result = MediaSaver.save(this@ExportService,item.file,item.date,batch.tree,
                                batch.options.copy(sender = item.sender, displayName = item.name))
                            if (result.status == "FAILED") Exports.failed.value = true
                            record(JSONObject().put("name",result.name).put("status",result.status)
                                .put("error",result.error).put("receipt",result.receipt).put("uri",result.uri?.toString()).put("embedded",result.embedded)
                                .put("indexed",result.indexed).put("bytes",result.bytesVerified)
                                .put("gallery",result.gallery).put("date",item.date))
                            if (result.status in setOf("SAVED","REPLACED") && item.date != null) {
                                val prefs = getSharedPreferences("w2t.filters", MODE_PRIVATE)
                                val key = "export:" + batch.conversationId.ifBlank { batch.title }
                                prefs.edit().putLong(key,maxOf(prefs.getLong(key,0),item.date)).apply()
                            }
                            Exports.completed.value = i+1
                            if (i % 8 == 0) nm.notify(402,notification(i+1,batch))
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Exports.failed.value = true }
            finally {
                Exports.job = null
                val next = Exports.advance(scope.isActive && isActive)
                if (next == null || !scope.isActive) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    nm.notify(402,notification(0,next))
                    runBatch(next,nm)
                }
            }
        }
    }
    override fun onTimeout(startId: Int, fgsType: Int) { Exports.job?.cancel(); stopSelf() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
