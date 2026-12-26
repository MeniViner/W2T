package w2t.account

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.util.AtomicFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import com.drdisagree.teledrive.BuildConfig
import com.drdisagree.teledrive.core.crypto.KeystoreManager
import com.drdisagree.teledrive.core.telegram.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom

typealias Authenticated = ActiveAccount<TdLibTelegramClient>

class AccountSession(app: Application) : AndroidViewModel(app) {
    internal val enabled = BuildConfig.CLOUD_ENABLED &&
        app.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED

    internal val routes = LoginRouteStore(app)
    internal val controller = AccountController(
        viewModelScope, enabled, DeviceSessionVault(app),
        create = { record, permit ->
            TdLibTelegramClient(app, object : TdlibDatabaseKeyProvider {
                override fun databaseKey() = record.databaseKey.copyOf()
            }, TelegramPacer(), permit)
        },
        close = { it.closeSession() },
        routes = routes::read
    )
    val authenticated = controller.authenticated
    internal val remembered = AtomicFile(File(app.noBackupFilesDir,"media-resume"))
    internal val mediaPrefs = app.getSharedPreferences("media-sync",0)
    init {
        // Discovery or first channel creation can outlive the foreground Activity. A persisted
        // marker allows JobScheduler to retry even before the first binding has been committed.
        if (enabled) viewModelScope.launch {
            authenticated.collect { current ->
                if (current != null && !mediaPrefs.getBoolean("locked", false)) {
                    check(mediaPrefs.edit().putBoolean("resume", true).putLong("activating", current.user.id).commit())
                }
            }
        }
        if (enabled && controller.phase.value == Phase.PAUSED &&
            mediaPrefs.getBoolean("resume",false)) controller.connect()
    }
    fun pause() {
        controller.pause()
        synchronized(mediaPrefs) {
            check(mediaPrefs.edit().remove("resume").remove("activating").commit())
        }
    }
    fun signOut() {
        // Scope is a hint for imports made while signed out. It never authorizes access.
        controller.signOut()
        synchronized(mediaPrefs) {
            val scope = mediaPrefs.getString("binding", null)
            val changes = mediaPrefs.edit().remove("resume").remove("binding").remove("activating")
            if (scope != null) changes.putString("signed-out-scope", scope)
            check(changes.commit())
        }
        remembered.delete()
    }
    override fun onCleared() { controller.pause() }
}

/** This file is separate from local preferences. Never recover an unknown database by overwriting it. */
private class DeviceSessionVault(app: Application) : SessionVault {
    private val file = AtomicFile(File(app.noBackupFilesDir, "w2t-session-v1"))
    private val database = File(app.filesDir, "tdlib")
    private val cipher by lazy { KeystoreManager() }
    private val limits by lazy { app.getSharedPreferences("w2t-auth-limits", 0) }

    override var blockedUntil: Long
        get() = limits.getLong("until", 0L)
        set(value) { limits.edit().putLong("until", value).commit() }

    override fun exists() = file.baseFile.isFile || database.exists()

    override fun open(credentials: TelegramCredentials?): SessionRecord {
        if (credentials != null) {
            check(!exists())
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return SessionRecord(credentials, key).also { write(it) }
        }
        val bytes = cipher.decrypt(file.readFully())
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                check(input.readInt() == 1)
                val keys = TelegramCredentials(input.readInt(), input.readUTF())
                val accountId = input.readLong().takeIf { it != 0L }
                val databaseKey = ByteArray(32).also { input.readFully(it) }
                check(input.read() == -1)
                return SessionRecord(keys, databaseKey, accountId)
            }
        } finally {
            bytes.fill(0)
        }
    }

    override fun remember(record: SessionRecord, accountId: Long) {
        check(record.accountId == null || record.accountId == accountId)
        write(SessionRecord(record.credentials, record.databaseKey, accountId))
    }

    private fun write(record: SessionRecord) {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use {
            it.writeInt(1)
            it.writeInt(record.credentials.apiId)
            it.writeUTF(record.credentials.apiHash)
            it.writeLong(record.accountId ?: 0L)
            it.write(record.databaseKey)
        }
        val bytes = buffer.toByteArray()
        val sealed = try { cipher.encrypt(bytes) } finally { bytes.fill(0) }
        val out = file.startWrite()
        try {
            out.write(sealed)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    override fun clear() {
        // Only reached after explicit confirmation, once the corresponding client is closed.
        check(!database.exists() || database.deleteRecursively())
        file.delete()
        check(!exists())
    }
}
