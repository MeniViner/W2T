package w2t.local

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.drdisagree.teledrive.BuildConfig
import com.drdisagree.teledrive.R
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val OPEN_UPDATE = "com.menis10tec.w2t.OPEN_UPDATE"
internal const val UPDATE_CHANNEL = "w2t_releases"
internal const val UPDATE_ID = 1004
private const val JOB_ID = 20261227
internal val releaseUpdates = BuildConfig.APPLICATION_ID == "com.menis10tec.w2t"

internal fun checkDue(last: Long, now: Long) =
    last <= 0L || now < last || now - last >= TimeUnit.HOURS.toMillis(12)

internal fun Context.updateNotificationsEnabled(): Boolean {
    val manager = getSystemService(NotificationManager::class.java)
    return (Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(UPDATE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

/** The only persisted release data is the validated APK descriptor. Never trust an intent URL. */
internal class UpdateAlerts(
    private val app: Context,
    private val installed: String = BuildConfig.VERSION_NAME,
    private val latest: () -> Update? = { latestRelease(installed) }
) {
    private val prefs = app.getSharedPreferences("w2t-updates", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    val offer = MutableStateFlow<Update?>(null)

    fun schedule() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) == null) {
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, UpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.DAYS.toMillis(1))
                .setPersisted(true).build())
        }
    }

    private fun cached(): Update? = runCatching {
        val version = prefs.getString("version", null) ?: return null
        validatedUpdate(version, installed, prefs.getLong("size", 0), prefs.getString("digest", "").orEmpty())
    }.getOrNull()

    fun dismiss(update: Update) {
        prefs.edit().putString("dismissed", update.version).apply()
        offer.compareAndSet(update, null)
    }

    suspend fun check(manual: Boolean = false, opened: Boolean = false): Update? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val previous = cached()
            if (previous == null) app.getSystemService(NotificationManager::class.java).cancel(UPDATE_ID)
            if (opened && previous != null) offer.value = previous
            val last = prefs.getLong("checked", 0)
            val lastAttempt = prefs.getLong("attempt", 0)
            val retryDue = now < lastAttempt || now - lastAttempt >= TimeUnit.MINUTES.toMillis(15)
            val current = if (manual || (checkDue(last, now) && retryDue)) {
                prefs.edit().putLong("attempt", now).apply()
                try {
                    val fresh = latest()
                    ensureActive()
                    prefs.edit().putLong("checked", now)
                        .putString("version", fresh?.version)
                        .putLong("size", fresh?.size ?: 0L)
                        .putString("digest", fresh?.digest).apply()
                    fresh
                } catch (e: CancellationException) {
                    prefs.edit().remove("attempt").apply()
                    throw e
                } catch (e: Exception) {
                    if (manual) throw e
                    previous
                }
            } else previous
            if (current == null) {
                offer.value = null
                app.getSystemService(NotificationManager::class.java).cancel(UPDATE_ID)
            } else {
                if ((opened && current != previous) || manual || prefs.getString("dismissed", null) != current.version)
                    offer.value = current
                if (prefs.getString("notified", null) != current.version && post(current))
                    prefs.edit().putString("notified", current.version).apply()
            }
            current
        }
    }

    private fun post(update: Update): Boolean {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(UPDATE_CHANNEL,
            app.getString(R.string.up_channel), NotificationManager.IMPORTANCE_DEFAULT))
        if (!app.updateNotificationsEnabled()) return false
        val open = PendingIntent.getActivity(app, UPDATE_ID,
            Intent(app, WorkspaceActivity::class.java).setAction(OPEN_UPDATE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return try {
            manager.notify(UPDATE_ID, NotificationCompat.Builder(app, UPDATE_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(app.getString(R.string.up_available, update.version))
                .setContentText(app.getString(R.string.up_open))
                .setAutoCancel(true).setOnlyAlertOnce(true).setContentIntent(open).build())
            true
        } catch (_: SecurityException) { false }
    }
}

class UpdateJob : JobService() {
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        if (!releaseUpdates) return false
        running = CoroutineScope(Dispatchers.Main).launch {
            try {
                (application as OfflineApplication).updates.check()
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }
}
