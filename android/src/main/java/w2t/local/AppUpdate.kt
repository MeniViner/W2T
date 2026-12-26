package w2t.local

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.core.content.FileProvider
import com.drdisagree.teledrive.BuildConfig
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

internal fun availableUpdate(json: JSONObject, installed: String): Update? {
    fun number(value: String): Long {
        val parts = value.split('.')
        require(parts.size == 3 && parts.all { it.length in 1..5 && it.all(Char::isDigit) })
        return parts.fold(0L) { acc, s -> acc * 100000 + s.toLong() }
    }
    require(!json.optBoolean("draft") && !json.optBoolean("prerelease"))
    val version = json.getString("tag_name").removePrefix("v")
    if (number(version) <= number(installed)) return null
    val assets = json.getJSONArray("assets")
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .single { it.getString("name") == "W2T-android.apk" }
    val size = apk.getLong("size")
    val digest = apk.getString("digest")
    require(size in 1L..250_000_000 && digest.matches(Regex("sha256:[a-f0-9]{64}")))
    return Update(version, size, digest.substringAfter(':'))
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

private suspend fun download(context: Context, update: Update): File {
    val job = currentCoroutineContext()
    val file = File.createTempFile("update-", ".apk", File(context.cacheDir, "updates").apply { mkdirs() })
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
    if (BuildConfig.APPLICATION_ID != "com.menis10tec.w2t") return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<Update?>(null) }
    fun runAction(block: suspend () -> Unit) {
        busy = true
        message = 0
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = R.string.up_failed }
            finally { busy = false }
        }
    }
    SettingsClickRow(tr(R.string.up_check), {
        runAction {
            pending = withContext(Dispatchers.IO) {
                fetch("https://api.github.com/repos/MeniViner/W2T/releases/latest") {
                    availableUpdate(JSONObject(it.bufferedReader().readText()), BuildConfig.VERSION_NAME)
                }
            }
            if (pending == null) message = R.string.up_current
        }
    }, if (message != 0) tr(message) else null, icon = Icons.Rounded.Update, enabled = !busy)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    pending?.let { update ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("W2T " + update.version) },
            text = { Text(tr(R.string.up_hint, android.text.format.Formatter.formatFileSize(context, update.size))) },
            dismissButton = { TextButton({ pending = null }) { Text(tr(R.string.w_cancel)) } },
            confirmButton = { Button({
                runAction {
                    if (!context.packageManager.canRequestPackageInstalls()) {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + context.packageName)))
                    } else {
                        pending = null
                        val file = withContext(Dispatchers.IO) { download(context, update) }
                        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                        context.startActivity(Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }
                }
            }, enabled = !busy) { Text(tr(R.string.up_install)) } })
    }
}
