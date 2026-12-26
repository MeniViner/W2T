package w2t.firebase

import android.app.Activity
import android.app.Application
import android.content.SharedPreferences
import androidx.compose.runtime.*
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import w2t.archive.archiveScope
import w2t.cloud.BoundDrive
import w2t.cloud.CloudDocuments
import w2t.cloud.UNMETERED
import w2t.local.ArchiveStorage

internal class GoogleSession(
    app: Application, private val jobs: CoroutineScope, private val settings: () -> SettingsRepository,
    private val attached: () -> Boolean, private val changed: () -> Unit, private val refresh: () -> Unit
) {
    private val provider: GoogleProvider? = googleProvider()
    val available get() = provider != null
    private val storage = ArchiveStorage(app)
    private val prefs = storage.preferences("media-sync")
    private val portable by lazy { PortableSettings(storage, settings(), localeAccess(app)) }
    private val mutex = Mutex()
    private var pending: Job? = null
    private var running: Job? = null
    var store by mutableStateOf(provider?.signedIn())
        private set
    var hint by mutableStateOf<TelegramHint?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var missingAccount by mutableStateOf(false)
        private set
    var syncing by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var mismatch by mutableStateOf(false)
        private set
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { state, key ->
        if (state === storage.preferences("w2t.self") || key in setOf("zone", "type", "combineVisuals", "downloads", UNMETERED) ||
            key?.startsWith("google-trash/") == true) request()
    }

    init {
        if (provider != null) {
            check(prefs.edit().putString(GOOGLE_OWNER, store?.owner).commit())
            storage.preferences("chat.import").registerOnSharedPreferenceChangeListener(listener)
            prefs.registerOnSharedPreferenceChangeListener(listener)
            storage.preferences("w2t.self").registerOnSharedPreferenceChangeListener(listener)
            jobs.launch {
                settings().preferences.map(portable::encode).distinctUntilChanged().collect { request() }
            }
        }
    }

    private fun current(user: GoogleStore) = store === user && user.active()

    fun login(activity: Activity) {
        if (busy || provider == null || store != null) return
        busy = true
        missingAccount = false
        failed = false
        jobs.launch {
            try {
                val user = provider.login(activity)
                check(user.active() && prefs.edit().putString(GOOGLE_OWNER, user.owner).commit())
                store = user
                failed = false
                mismatch = false
                changed()
                request()
            } catch (e: CancellationException) { throw e }
            catch (_: GoogleAccountUnavailable) { missingAccount = true }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }

    fun logout() {
        if (busy || provider == null) return
        busy = true
        store = null
        hint = null
        failed = false
        mismatch = false
        syncing = false
        pending?.cancel()
        running?.cancel()
        check(prefs.edit().remove(GOOGLE_OWNER).commit())
        changed()
        jobs.launch {
            try { provider.logout() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }

    fun request() {
        val user = store ?: return
        pending?.cancel()
        pending = jobs.launch {
            delay(650)
            running?.join()
            if (!current(user)) return@launch
            running = jobs.launch {
                syncing = true
                try {
                    mutex.withLock {
                        check(current(user))
                        val previous = withContext(Dispatchers.IO) { user.previousTelegram() }
                        check(current(user))
                        hint = previous
                        val standalone = !attached()
                        withContext(Dispatchers.IO) {
                            var settingsFailure: Exception? = null
                            try { portable.sync(user) { current(user) } }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { settingsFailure = e }
                            if (standalone) {
                                GoogleArchive(storage, user) { current(user) && !attached() }.sync(previous?.scope.orEmpty())
                            }
                            portable.syncReaderNames(user) { current(user) }
                            settingsFailure?.let { throw it }
                        }
                        if (current(user)) {
                            failed = false
                            if (standalone) refresh()
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (current(user)) { failed = true; refresh() } }
                finally { if (store === user) syncing = false }
            }
        }
    }

    // A Google account that already has a media destination must never auto-create
    // another Telegram channel on an empty or different account.
    suspend fun mayInitializeDrive(): Boolean {
        val user = store ?: return true
        val previous = withContext(Dispatchers.IO) { user.previousTelegram() }
        check(current(user))
        hint = previous
        if (previous != null) mismatch = true
        return previous == null
    }

    suspend fun link(drive: BoundDrive, telegram: TelegramUser, stillHere: () -> Boolean): CloudDocuments? {
        val scope = archiveScope(drive.drive)
        val owner = prefs.getString("google-pair/$scope", null)
        val user = store
        if (user == null) {
            check(owner == null)
            return null
        }
        val proposed = TelegramHint.from(scope, telegram)
        return mutex.withLock {
            check(current(user) && stillHere())
            val previous = withContext(Dispatchers.IO) { user.previousTelegram() }
            check(current(user) && stillHere())
            hint = previous
            mismatch = owner != null && owner != user.owner || previous != null && previous.scope != scope ||
                !drive.standard || drive.canEncrypt || drive.needsPassword || prefs.getBoolean("protect/$scope", false)
            check(!mismatch)
            val archive = GoogleArchive(storage, user) { current(user) && stillHere() }
            withContext(Dispatchers.IO) {
                archive.link(proposed, drive.chats)
                archive.sync(scope)
            }
            check(current(user) && stillHere())
            hint = proposed
            archive.documents
        }
    }
}
