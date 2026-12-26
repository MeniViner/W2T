package w2t.cloud

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import w2t.account.AccountSession
import w2t.account.Phase
import w2t.local.OfflineApplication

internal const val UNMETERED = "unmetered-backup"
private const val JOB_ID = 20261226

/** Keep a wake scheduled for a future deadline, but do not connect early at job execution. */
internal fun pendingBackup(state: Map<String, *>, now: Long? = null): Boolean {
    if (state["resume"] != true || state["locked"] == true) return false
    val account = state["activating"] as? Long
    val scope = if (account != null) state["account-binding/$account"] as? String else state["binding"] as? String
    fun due(key: String): Boolean {
        val at = state[key] as? Long ?: return true
        return at != Long.MAX_VALUE && (now == null || now >= at)
    }
    if (scope != null && !due("server-until/$scope")) return false
    if (account != null) return account > 0 && due("discover-until/$account")
    if (scope == null) return false
    return state.keys.any { it.startsWith("pending/$scope/") && (due("retry-at/$it") || needsReadbackRetry(state, it)) }
}

/** A single owner prevents the Activity and a scheduled wake opening two TDLib databases. */
internal class ArchiveSessions(private val app: Application) {
    val account = AccountSession(app)
    val cloud = CloudSession(app)
    private val prefs = account.mediaPrefs
    private val main = Handler(Looper.getMainLooper())
    private val wake = ArchiveWake(app)
    private val update = Runnable { schedule() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == UNMETERED) cloud.networkChanged()
        if (key == null || key in setOf("binding", "resume", "locked", "activating", UNMETERED) ||
            key.startsWith("pending/") || key.startsWith("retry-at/") ||
            key.startsWith("server-until/") || key.startsWith("discover-until/")) {
            main.removeCallbacks(update)
            main.post(update)
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            main.post { cloud.networkChanged() }
        }
        override fun onLost(network: Network) {
            main.post { cloud.networkChanged() }
        }
    }

    init {
        cloud.observe(account)
        if (account.enabled) {
            prefs.registerOnSharedPreferenceChangeListener(listener)
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(callback)
            schedule()
        }
    }

    private fun schedule() = wake.reconcile(prefs.all)
}

/** One persisted safety net for the whole application. Keep a future job scheduled even
 * while the earliest retry is in the future. The service enforces the actual deadlines. */
internal class ArchiveWake(private val app: Context, private val id: Int = JOB_ID) {
    private val scheduler = app.getSystemService(JobScheduler::class.java)

    fun reconcile(state: Map<String, *>) {
        val jobs = scheduler ?: return
        val existing = jobs.getPendingJob(id)
        if (!pendingBackup(state)) {
            if (existing != null) jobs.cancel(id)
            return
        }
        val type = if (state[UNMETERED] == true) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
        if (existing?.networkType == type && existing.isPersisted) return
        jobs.schedule(JobInfo.Builder(id, ComponentName(app, ArchiveJob::class.java))
            .setPersisted(true).setRequiredNetworkType(type)
            .setPeriodic(JobInfo.getMinPeriodMillis()).build())
    }
}

class ArchiveJob : JobService() {
    private var task: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        if (!pendingBackup(getSharedPreferences("media-sync", 0).all, System.currentTimeMillis())) return false
        val sessions = (application as OfflineApplication).archive
        val cloud = sessions.cloud
        task = CoroutineScope(Dispatchers.Main).launch {
            withTimeoutOrNull(8 * 60_000L) {
                val phase = sessions.account.controller.phase.first { it != Phase.CONNECTING }
                if (phase == Phase.AUTHENTICATED) {
                    snapshotFlow { cloud.bound != null || cloud.status != 0 || cloud.found != null }
                        .first { it }
                    snapshotFlow { cloud.busy }.first { !it }
                    cloud.resumeQueue()
                    snapshotFlow { cloud.busy }.first { !it }
                    snapshotFlow { cloud.syncingMedia }.first { !it }
                }
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        // Don't close another reader's session. Network loss cancels the drain separately.
        return false
    }
}
