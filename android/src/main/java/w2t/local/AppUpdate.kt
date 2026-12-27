package w2t.local

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal data class Update(val version: String, val size: Long, val digest: String) {
    val url get() = "https://github.com/MeniViner/W2T/releases/download/v$version/W2T-android.apk"
}

private fun number(value: String): Long {
    val parts = value.split('.')
    require(parts.size == 3 && parts.all { it.length in 1..5 && it.all { c -> c in '0'..'9' } })
    return parts.fold(0L) { acc, part -> acc * 100000 + part.toLong() }
}

internal fun validatedUpdate(version: String, installed: String, size: Long, digest: String): Update? {
    if (number(version) <= number(installed)) return null
    require(size in 1L..250_000_000 && digest.matches(Regex("[a-f0-9]{64}")))
    return Update(version, size, digest)
}

internal fun latestRelease(installed: String): Update? =
    fetch("https://api.github.com/repos/MeniViner/W2T/releases/latest") {
        availableUpdate(JSONObject(it.bufferedReader().readText()), installed)
    }

internal fun availableUpdate(json: JSONObject, installed: String): Update? {
    require(!json.optBoolean("draft") && !json.optBoolean("prerelease"))
    val version = json.getString("tag_name").removePrefix("v")
    if (number(version) <= number(installed)) return null
    val assets = json.getJSONArray("assets")
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .single { it.getString("name") == "W2T-android.apk" }
    val size = apk.getLong("size")
    val digest = apk.getString("digest")
    require(digest.startsWith("sha256:"))
    return validatedUpdate(version, installed, size, digest.substringAfter(':'))
}

private fun <T> fetch(url: String, read: (java.io.InputStream) -> T): T {
    val connection = URL(url).openConnection() as HttpsURLConnection
    return try {
        connection.connectTimeout = 12000
        connection.readTimeout = 30000
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", "W2T-Android")
        check(connection.responseCode == 200)
        connection.inputStream.use(read)
    } finally { connection.disconnect() }
}

private val installerName = Regex("""update--?[0-9]+[.]apk""")

// Retain a recent installer across activity restarts while Android may still be reading it.
internal fun pruneInstallers(directory: File, before: Long) {
    directory.listFiles()?.forEach { file ->
        if (installerName.matches(file.name) && file.isFile && file.lastModified() < before) file.delete()
    }
}

internal fun Context.pruneOldUpdates() {
    val installedAt = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
    val yesterday = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(1)
    pruneInstallers(File(cacheDir, "updates"), maxOf(installedAt, yesterday))
}

private suspend fun download(context: Context, update: Update): File {
    val job = currentCoroutineContext()
    val directory = File(context.cacheDir, "updates").apply { mkdirs() }
    pruneInstallers(directory, Long.MAX_VALUE)
    val file = File.createTempFile("update-", ".apk", directory)
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        fetch(update.url) { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(65536)
                var count = 0L
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    check(count <= update.size)
                    hash.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
                check(count == update.size)
            }
        }
        check(hash.digest().joinToString("") { "%02x".format(it) } == update.digest)
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val apk = checkNotNull(pm.getPackageArchiveInfo(file.path, flags))
        check(apk.packageName == installed.packageName && apk.versionName == update.version &&
            apk.longVersionCode > installed.longVersionCode)
        val signer = checkNotNull(installed.signingInfo).apkContentsSigners.single()
        check(checkNotNull(apk.signingInfo).apkContentsSigners.single() == signer)
        return file
    } catch (failure: Throwable) {
        file.delete()
        throw failure
    }
}

@Composable
internal fun UpdateRow() {
    val context = LocalContext.current
    val updates = (context.applicationContext as OfflineApplication).updates
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    SettingsClickRow(tr(R.string.up_check), {
        busy = true
        message = 0
        scope.launch {
            try {
                if (updates.check(manual = true) == null) message = R.string.up_current
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = R.string.up_failed }
            finally { busy = false }
        }
    }, if (message != 0) tr(message) else null, icon = Icons.Rounded.Update, enabled = !busy)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
internal fun UpdatePermissionRow(suggestion: Boolean = false) {
    val context = LocalContext.current
    val updates = (context.applicationContext as OfflineApplication).updates
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("w2t-updates", 0) }
    var hidden by remember { mutableStateOf(prefs.getBoolean("asked", false)) }
    var enabled by remember { mutableStateOf(context.updateNotificationsEnabled()) }
    LifecycleResumeEffect(context) {
        enabled = context.updateNotificationsEnabled()
        onPauseOrDispose {}
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        enabled = context.updateNotificationsEnabled()
        if (granted) scope.launch { updates.check() }
    }
    if (suggestion && (enabled || hidden || android.os.Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) return
    SettingsClickRow(tr(R.string.up_channel), {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            hidden = true
            request.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            val channel = manager.areNotificationsEnabled() && manager.getNotificationChannel(UPDATE_CHANNEL) != null
            context.startActivity(Intent(if (channel) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                else Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, UPDATE_CHANNEL)
            })
        }
    }, tr(if (enabled) R.string.up_on else R.string.up_off), icon = Icons.Rounded.Update,
        trailing = if (!suggestion) null else {
            {
                IconButton(onClick = {
                    prefs.edit().putBoolean("asked", true).apply()
                    hidden = true
                }) { Icon(Icons.Rounded.Close, tr(R.string.up_later)) }
            }
        })
}

@Composable
internal fun UpdatePrompt(updates: UpdateAlerts) {
    val pending by updates.offer.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    pending?.let { update ->
        var busy by remember(update) { mutableStateOf(false) }
        var failed by remember(update) { mutableStateOf(false) }
        fun close() { if (!busy) updates.dismiss(update) }
        AlertDialog(onDismissRequest = ::close, title = { Text(tr(R.string.up_available, update.version)) },
            text = {
                Column {
                    Text(tr(R.string.up_hint, android.text.format.Formatter.formatFileSize(context, update.size)))
                    if (failed) Text(tr(R.string.up_failed), color = MaterialTheme.colorScheme.error)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(::close, enabled = !busy) { Text(tr(R.string.up_later)) } },
            confirmButton = { Button({
                busy = true
                failed = false
                scope.launch {
                    try {
                        if (!context.packageManager.canRequestPackageInstalls()) {
                            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + context.packageName)))
                        } else {
                            var pending: File? = null
                            try {
                                val file = withContext(Dispatchers.IO) {
                                    download(context, update).also { pending = it }
                                }
                                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                                context.startActivity(Intent(Intent.ACTION_VIEW)
                                    .setDataAndType(uri, "application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                pending = null
                            } finally {
                                pending?.delete()
                            }
                            updates.dismiss(update)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { busy = false }
                }
            }, enabled = !busy) { Text(tr(R.string.up_install)) } })
    }
}
