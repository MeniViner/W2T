package com.drdisagree.teledrive.core.telegram

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Base64
import com.drdisagree.teledrive.BuildConfig
import com.drdisagree.teledrive.core.common.SafeLog
import com.drdisagree.teledrive.domain.model.Country
import com.drdisagree.teledrive.domain.model.LinkMetadata
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi

class TdLibTelegramClient(
    private val context: Context,
    private val databaseKeyProvider: TdlibDatabaseKeyProvider,
    @Suppress("UNUSED_PARAMETER") pacer: TelegramPacer,
    private val optedIn: () -> Boolean = { false }
) : TelegramClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clientMutex = Mutex()
    private val networkWatcher = TdlibNetworkWatcher(context, scope) { scope.launch { reconnect() } }

    @Volatile
    private var client: Client? = null

    @Volatile
    private var credentials: TelegramCredentials? = null

    @Volatile
    private var parametersReady = false

    @Volatile
    private var clientGeneration = 0

    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Uninitialized)
    override val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

    private val _sessionRevoked = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val sessionRevoked: Flow<Unit> = _sessionRevoked.asSharedFlow()

    @Volatile
    private var signingOut = false

    private val _connectionState = MutableStateFlow(TelegramConnectionState.CONNECTING)
    override val connectionState: StateFlow<TelegramConnectionState> =
        _connectionState.asStateFlow()

    private val updates = MutableSharedFlow<TdApi.Object>(
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val ownWrites = OwnWrites()

    override suspend fun start(credentials: TelegramCredentials) {
        clientMutex.withLock {
            check(optedIn()) { "Connection not requested" }
            this.credentials = credentials
            signingOut = false
            val failed = _authState.value is TelegramAuthState.Failed
            if (client == null || failed || _authState.value == TelegramAuthState.Closed) {
                if (failed) {
                    client?.let { stale -> runCatching { stale.send(TdApi.Close()) { } } }
                    client = null
                }
                _authState.value = TelegramAuthState.Initializing
                parametersReady = false
                client = createClient()
            }
        }
    }

    private fun createClient(): Client {
        runCatching { Client.execute(TdApi.SetLogVerbosityLevel(1)) }
        val generation = ++clientGeneration
        return Client.create(
            { update -> handleUpdate(generation, update) },
            { throwable -> SafeLog.e(TAG, "Update handler error", throwable) },
            { throwable -> SafeLog.e(TAG, "TDLib exception", throwable) }
        )
    }

    private fun handleUpdate(generation: Int, update: TdApi.Object) {
        if (generation != clientGeneration) return
        if ((!optedIn() || signingOut) && (update !is TdApi.UpdateAuthorizationState ||
                update.authorizationState !is TdApi.AuthorizationStateClosed)) return
        if (update is TdApi.UpdateMessageSendSucceeded) {
            ownWrites.wroteCaption(update.message.id, update.message.content.captionText().orEmpty())
        }
        updates.tryEmit(update)
        when (update) {
            is TdApi.UpdateAuthorizationState ->
                handleAuthorizationState(generation, update.authorizationState)

            is TdApi.UpdateConnectionState -> if (generation == clientGeneration) {
                _connectionState.value = when (update.state) {
                    is TdApi.ConnectionStateWaitingForNetwork ->
                        TelegramConnectionState.WAITING_FOR_NETWORK

                    is TdApi.ConnectionStateConnecting,
                    is TdApi.ConnectionStateConnectingToProxy -> TelegramConnectionState.CONNECTING

                    is TdApi.ConnectionStateUpdating -> TelegramConnectionState.UPDATING
                    else -> TelegramConnectionState.READY
                }
            }
        }
    }

    private fun handleAuthorizationState(generation: Int, state: TdApi.AuthorizationState) {
        SafeLog.d(TAG, "Auth state ${state::class.simpleName} gen=$generation/$clientGeneration")
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters ->
                scope.launch { sendTdlibParameters(generation) }

            is TdApi.AuthorizationStateWaitPhoneNumber ->
                _authState.value = TelegramAuthState.WaitingForPhoneNumber

            is TdApi.AuthorizationStateWaitCode -> {
                val info = state.codeInfo
                _authState.value = TelegramAuthState.WaitingForCode(
                    phoneNumber = info.phoneNumber,
                    channel = info.type.toChannel(),
                    codeLength = info.type.codeLength(),
                    resendTimeoutSeconds = info.timeout
                )
            }

            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> {
                SafeLog.d(TAG, "QR login token refreshed")
                _authState.value = TelegramAuthState.WaitingForQrScan(state.link)
            }

            is TdApi.AuthorizationStateWaitEmailAddress ->
                _authState.value = TelegramAuthState.WaitingForEmailAddress

            is TdApi.AuthorizationStateWaitEmailCode -> {
                val info = state.codeInfo
                _authState.value = TelegramAuthState.WaitingForEmailCode(
                    emailPattern = info.emailAddressPattern,
                    codeLength = info.length.takeIf { it > 0 }
                )
            }

            is TdApi.AuthorizationStateWaitPassword ->
                _authState.value = TelegramAuthState.WaitingForPassword(
                    state.passwordHint?.takeIf { it.isNotEmpty() }
                )

            is TdApi.AuthorizationStateWaitRegistration ->
                _authState.value = TelegramAuthState.RegistrationRequired

            is TdApi.AuthorizationStateReady -> {
                signingOut = false
                _authState.value = TelegramAuthState.Ready
            }

            is TdApi.AuthorizationStateLoggingOut -> {
                if (!signingOut) _sessionRevoked.tryEmit(Unit)
                _authState.value = TelegramAuthState.LoggingOut
            }

            is TdApi.AuthorizationStateClosing ->
                _authState.value = TelegramAuthState.Initializing

            is TdApi.AuthorizationStateClosed -> {
                if (generation == clientGeneration) {
                    networkWatcher.stop()
                    client = null
                    parametersReady = false
                    _authState.value = TelegramAuthState.Closed
                }
            }

            else -> SafeLog.w(TAG, "Unhandled authorization state: ${state::class.simpleName}")
        }
    }

    private suspend fun sendTdlibParameters(generation: Int) {
        val creds = credentials ?: return
        var activeClient = client
        var waitedMs = 0
        while (activeClient == null && waitedMs < CLIENT_WAIT_LIMIT_MS) {
            delay(CLIENT_WAIT_STEP_MS.milliseconds)
            waitedMs += CLIENT_WAIT_STEP_MS.toInt()
            activeClient = client
        }
        if (!optedIn() || signingOut || generation != clientGeneration) return
        if (activeClient == null) {
            _authState.value = TelegramAuthState.Failed("Telegram client did not start")
            return
        }
        val base = File(context.filesDir, "tdlib")
        val parameters = TdApi.SetTdlibParameters().apply {
            useTestDc = false
            databaseDirectory = File(base, "db").absolutePath
            filesDirectory = File(base, "files").absolutePath
            databaseEncryptionKey = databaseKeyProvider.databaseKey()
            useFileDatabase = true
            useChatInfoDatabase = true
            useMessageDatabase = true
            useSecretChats = false
            apiId = creds.apiId
            apiHash = creds.apiHash
            systemLanguageCode = Locale.getDefault().toLanguageTag()
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"
            systemVersion = "Android ${Build.VERSION.RELEASE}"
            applicationVersion = BuildConfig.VERSION_NAME
        }
        if (!optedIn() || signingOut || generation != clientGeneration || activeClient !== client) return
        activeClient.send(parameters) { result ->
            if (!optedIn() || signingOut || generation != clientGeneration || activeClient !== client) return@send
            if (result is TdApi.Error) {
                // Preserve the encrypted database on a wrong key or initialization failure.
                _authState.value = TelegramAuthState.Failed("TDLib initialization failed (${result.code})")
            } else {
                parametersReady = true
                networkWatcher.start()
            }
        }
    }

    internal val driveUpdates = updates.asSharedFlow()

    // Keep contact access separate from driveRequest. Only small photos of a bounded set of
    // regular, already known contacts can be requested after an explicit user gesture.
    private val photoRequests = Mutex()
    private var photosAfter = 0L

    internal suspend fun contactPhotos(owner: Long, queries: List<String>, current: () -> Boolean): PhotoResult =
        photoRequests.withLock {
            val generation = driveGeneration()
            val session = checkNotNull(client)
            fun active() = current() && session === client && generation == driveGeneration()
            suspend fun <T : TdApi.Object> read(call: TdApi.Function<T>): T {
                check(active())
                val result = sendVia(session, call)
                check(active())
                return result
            }
            if (System.currentTimeMillis() < photosAfter) return@withLock PhotoResult.Wait
            val directory = object : ContactDirectory {
                private var resolved: Pair<Long, String>? = null
                override suspend fun search(query: String): List<Long> {
                    val ids = linkedSetOf<Long>()
                    resolved = null
                    internationalPhone(query)?.let { phone ->
                        try {
                            val user = read(TdApi.SearchUserByPhoneNumber("+$phone", false))
                            resolved = user.id to query
                            ids.add(user.id)
                        } catch (error: TelegramException) {
                            if (error.isRateLimit) throw error
                        }
                    }
                    ids.addAll(read(TdApi.SearchContacts(query, CONTACT_LIMIT)).userIds.toList())
                    if (ids.size < CONTACT_LIMIT) {
                        for (chat in read(TdApi.SearchChats(query, CONTACT_LIMIT)).chatIds) {
                            val peer = read(TdApi.GetChat(chat)).type as? TdApi.ChatTypePrivate ?: continue
                            ids.add(peer.userId)
                            if (ids.size >= CONTACT_LIMIT) break
                        }
                    }
                    return ids.toList()
                }

                override suspend fun contact(id: Long): Contact? {
                    val user = read(TdApi.GetUser(id))
                    if (user.id != id || !user.haveAccess ||
                        user.type !is TdApi.UserTypeRegular || user.isSupport) return null
                    val name = listOf(user.firstName, user.lastName).joinToString(" ").trim()
                    return Contact(name, user.usernames?.activeUsernames?.firstOrNull(), user.phoneNumber, resolved?.takeIf { it.first == id }?.second) {
                        val photo = user.profilePhoto
                        val small = photo?.small
                        val limit = PHOTO_BYTES.toLong()
                        if (small == null || small.id <= 0 || small.size !in 0..limit ||
                            small.expectedSize !in 0..limit) {
                            photo?.minithumbnail?.data
                        } else {
                            val before = read(TdApi.GetFile(small.id))
                            check(before.id == small.id)
                            val claims = fileClaimCount(small.id)
                            val temporary = !before.local.isDownloadingCompleted && !before.local.isDownloadingActive &&
                                before.local.downloadedSize == 0L && !isFileClaimed(small.id)
                            fun exclusive() = runCatching { active() }.getOrDefault(false) &&
                                !isFileClaimed(small.id) && fileClaimCount(small.id) == claims
                            if (!temporary && !before.local.isDownloadingCompleted) photo.minithumbnail?.data
                            else withPhotoPreview(temporary, ::exclusive, discardLocal = {
                                // DeleteFile only drops TDLib's local file, never a Telegram message.
                                if (exclusive()) read(TdApi.DeleteFile(small.id))
                            }) {
                                val file = if (!temporary) before else try {
                                    read(TdApi.DownloadFile(small.id, THUMBNAIL_PRIORITY, 0, limit, true))
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    if (exclusive()) session.send(TdApi.CancelDownloadFile(small.id, false)) {}
                                    throw cancelled
                                }
                                if (file.id != small.id || !file.local.isDownloadingCompleted ||
                                    file.size !in 1..limit) photo.minithumbnail?.data
                                else read(TdApi.ReadFilePart(file.id, 0, file.size)).data
                                    .takeIf { it.size.toLong() == file.size }
                            }
                        }
                    }
                }
            }
            try {
                val lookup = PhotoLookup(owner, ::active, directory)
                var result: PhotoResult = PhotoResult.NoMatch
                for (query in queries) {
                    when (val found = lookup.find(query)) {
                        PhotoResult.NoMatch -> Unit
                        PhotoResult.NoPhoto -> result = found
                        else -> return@withLock found
                    }
                }
                result
            } catch (failure: TelegramException) {
                if (!failure.isRateLimit) throw failure
                photosAfter = System.currentTimeMillis() + ((failure.retryAfterSeconds ?: 60).toLong() + 1) * 1000
                PhotoResult.Wait
            }
        }

    internal fun driveGeneration(): Int {
        check(optedIn() && !signingOut && client != null && _authState.value == TelegramAuthState.Ready)
        return clientGeneration
    }

    internal suspend fun <T : TdApi.Object> driveRequest(generation: Int, request: TdApi.Function<T>): T {
        val call: TdApi.Object = request
        when (call) {
            is TdApi.GetMe, is TdApi.SearchChatsOnServer, is TdApi.SearchChats, is TdApi.GetChat,
            is TdApi.LoadChats, is TdApi.GetChats,
            is TdApi.GetSupergroup, is TdApi.GetSupergroupFullInfo, is TdApi.GetSupergroupMembers,
            is TdApi.GetChatHistory, is TdApi.GetMessage, is TdApi.GetFile, is TdApi.DownloadFile,
            is TdApi.ReadFilePart, is TdApi.GetFileDownloadedPrefixSize,
            is TdApi.CreateNewSupergroupChat, is TdApi.SendMessage, is TdApi.DeleteMessages -> Unit
            else -> unbound()
        }
        val active = checkNotNull(client)
        check(generation == driveGeneration())
        val response = sendVia(active, request)
        check(generation == driveGeneration())
        return response
    }

    /**
     * TDLib answers a queued request only when it reconnects, which can be never, so every request
     * has a deadline.
     */
    private suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        // Only authentication and network configuration may use the unbound client.
        val call: TdApi.Object = function
        when (call) {
            is TdApi.GetCountries, is TdApi.GetCountryCode, is TdApi.SetAuthenticationPhoneNumber,
            is TdApi.RequestQrCodeAuthentication, is TdApi.SetAuthenticationEmailAddress,
            is TdApi.CheckAuthenticationEmailCode, is TdApi.CheckAuthenticationCode,
            is TdApi.CheckAuthenticationPassword, is TdApi.ResendAuthenticationCode,
            is TdApi.LogOut, is TdApi.GetMe, is TdApi.GetProxies, is TdApi.RemoveProxy,
            is TdApi.DisableProxy, is TdApi.AddProxy, is TdApi.SetNetworkType -> Unit
            else -> unbound()
        }
        val activeClient = client ?: throw TelegramException(500, "Telegram client not started")
        return sendVia(activeClient, function)
    }

    private suspend fun <T : TdApi.Object> sendVia(
        target: Client,
        function: TdApi.Function<T>
    ): T {
        return withTimeoutOrNull(REQUEST_TIMEOUT_MS.milliseconds) {
            suspendCancellableCoroutine { continuation ->
                check(optedIn() && target === client) { "Session closed" }
                target.send(function) { result ->
                    if (result is TdApi.Error) {
                        continuation.resumeWithException(
                            TelegramException.from(result.code, result.message)
                        )
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        continuation.resume(result as T)
                    }
                }
            }
        } ?: throw TelegramException(
            REQUEST_TIMEOUT_CODE,
            "Telegram did not answer ${function::class.java.simpleName}"
        ).also { SafeLog.w(TAG, "Request timed out: ${function::class.java.simpleName}") }
    }

    override suspend fun countries(): List<Country> =
        send(TdApi.GetCountries()).countries
            .filterNot { it.isHidden }
            .flatMap { info ->
                info.callingCodes.map { code ->
                    Country(
                        isoCode = info.countryCode,
                        name = info.name,
                        callingCode = code
                    )
                }
            }
            .sortedBy { it.name }

    override suspend fun detectedCountryCode(): String? =
        send(TdApi.GetCountryCode()).text.takeIf { it.isNotBlank() }

    override suspend fun submitPhoneNumber(phoneNumber: String) {
        send(
            TdApi.SetAuthenticationPhoneNumber(
                phoneNumber,
                TdApi.PhoneNumberAuthenticationSettings()
            )
        )
    }

    override suspend fun requestQrCodeAuthentication() {
        send(TdApi.RequestQrCodeAuthentication(LongArray(0)))
    }

    override suspend fun restartAuthentication() {
        val current = credentials ?: return
        check(_authState.value != TelegramAuthState.Ready)
        closeSession()
        start(current)
    }

    override suspend fun submitEmailAddress(email: String) {
        send(TdApi.SetAuthenticationEmailAddress(email))
    }

    override suspend fun submitEmailCode(code: String) {
        send(TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(code)))
    }

    override suspend fun submitCode(code: String) {
        send(TdApi.CheckAuthenticationCode(code))
    }

    override suspend fun submitPassword(password: String) {
        send(TdApi.CheckAuthenticationPassword(password))
    }

    override suspend fun resendCode() {
        send(TdApi.ResendAuthenticationCode(null))
    }

    /** Local cancellation never signs out another session or removes its files. */
    suspend fun closeSession() {
        clientMutex.withLock {
            signingOut = true
            networkWatcher.stop()
            val active = client
            credentials = null
            parametersReady = false
            if (active != null) {
                active.send(TdApi.Close()) {}
                checkNotNull(withTimeoutOrNull(CLOSE_WAIT_LIMIT_MS.milliseconds) {
                    _authState.first { it == TelegramAuthState.Closed }
                }) { "TDLib close unconfirmed" }
            }
            clientGeneration++
            client = null
            _authState.value = TelegramAuthState.Closed
            networkWatcher.stop()
        }
    }

    override suspend fun logout() {
        signingOut = true
        networkWatcher.stop()
        try {
            if (client != null) send(TdApi.LogOut())
        } finally {
            closeSession()
        }
    }

    override suspend fun getCurrentUser(): TelegramUser {
        val user = send(TdApi.GetMe())
        return TelegramUser(
            id = user.id,
            firstName = user.firstName,
            lastName = user.lastName,
            username = user.usernames?.editableUsername?.takeIf { it.isNotEmpty() }
                ?: user.usernames?.activeUsernames?.firstOrNull(),
            phoneNumber = user.phoneNumber,
            isPremium = user.isPremium,
            photoPath = null
        )
    }

    private val activeClaims = ConcurrentHashMap<Int, Int>()
    private val claimCounts = ConcurrentHashMap<Int, Long>()


    /** Replaces every TDLib proxy, so one removed here cannot keep being used. */
    override suspend fun applyProxy(proxy: TelegramProxy?) {
        if (client == null) return
        awaitAuthorizedOrParameters()
        runCatching {
            val existing = send<TdApi.Proxies>(TdApi.GetProxies())
            existing.proxies.forEach { send<TdApi.Ok>(TdApi.RemoveProxy(it.id)) }
        }
        if (proxy == null) {
            runCatching { send<TdApi.Ok>(TdApi.DisableProxy()) }
            return
        }
        send<TdApi.Proxy>(
            TdApi.AddProxy(proxy.host, proxy.port, true, proxy.toTdType())
        )
    }

    override suspend fun testProxy(proxy: TelegramProxy) {
        val request = TdApi.TestProxy(
            proxy.host,
            proxy.port,
            proxy.toTdType(),
            PROXY_TEST_DC,
            PROXY_TEST_TIMEOUT_SECONDS
        )
        val active = client?.takeIf { parametersReady } ?: throw TelegramException(
            PROXY_NEEDS_CLIENT_CODE,
            "Telegram is not initialized yet"
        )
        awaitAuthorizedOrParameters()
        sendVia(active, request)
    }

    /**
     * TDLib keeps its existing sockets; re-declaring the network type forces them through the new
     * route.
     */
    override suspend fun reconnect() {
        if (client == null || !parametersReady) return
        runCatching { send<TdApi.Ok>(TdApi.SetNetworkType(currentNetworkType())) }
            .onFailure { SafeLog.w(TAG, "Could not force a reconnect", it) }
    }

    private fun currentNetworkType(): TdApi.NetworkType {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return TdApi.NetworkTypeOther()
        val capabilities = manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }
            ?: return TdApi.NetworkTypeNone()
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TdApi.NetworkTypeWiFi()
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                TdApi.NetworkTypeMobile()

            else -> TdApi.NetworkTypeOther()
        }
    }

    private fun TelegramProxy.toTdType(): TdApi.ProxyType = when (type) {
        TelegramProxyType.SOCKS5 -> TdApi.ProxyTypeSocks5(username.orEmpty(), password.orEmpty())
        TelegramProxyType.MTPROTO -> TdApi.ProxyTypeMtproto(mtprotoSecret(secret.orEmpty()))
        TelegramProxyType.HTTP ->
            TdApi.ProxyTypeHttp(username.orEmpty(), password.orEmpty(), false)
    }

    /**
     * Shared links carry base64url secrets while TDLib expects hex, so anything not hex is
     * re-encoded.
     */
    private fun mtprotoSecret(raw: String): String {
        val secret = raw.trim()
        val isHex = secret.isNotEmpty() &&
                secret.length % 2 == 0 &&
                secret.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        if (isHex) return secret.lowercase()
        return runCatching {
            Base64.decode(secret, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault(secret)
    }

    /**
     * Proxy calls are accepted before sign in, since without a route there is nothing to sign in
     * through.
     */
    private suspend fun awaitAuthorizedOrParameters() {
        if (_authState.value == TelegramAuthState.Ready) return
        withTimeoutOrNull(PROXY_READY_WAIT_MS.milliseconds) {
            authState.first { it != TelegramAuthState.Initializing }
        }
    }

    override suspend fun getLimits(): TelegramLimits =
        TelegramLimits.forPremium(send<TdApi.User>(TdApi.GetMe()).isPremium)

    // Account authentication never authorizes a drive. Only a scheduler-bound CloudWire
    // operation can create a channel or send a document. The old implicit path stays closed.
    private fun unbound(): Nothing = throw TelegramException(403, "A verified drive binding is required")

    override suspend fun ensureStorageChat(knownChatId: Long?): Long = unbound()
    override suspend fun createStorageChannel(label: String): StorageChannel = unbound()
    override suspend fun listStorageChannels(knownChatIds: List<Long>): List<StorageChannel> = unbound()
    override suspend fun renameStorageChannel(chatId: Long, label: String): String = unbound()
    override suspend fun deleteStorageChannel(chatId: Long): Unit = unbound()
    override suspend fun setChannelPhoto(chatId: Long, path: String?): String? = unbound()
    override suspend fun fetchChannelPhoto(chatId: Long): String? = unbound()
    override suspend fun chatExists(chatId: Long): Boolean? = null
    override suspend fun linkPreview(url: String, withImage: Boolean): LinkMetadata? = null
    override suspend fun editDocument(
        chatId: Long, messageId: Long, localPath: String, caption: String
    ): RemoteDocument = unbound()
    override fun uploadDocument(
        chatId: Long, localPath: String, fileName: String, mimeType: String, caption: String,
        thumbnailPath: String?
    ): Flow<TelegramUploadEvent> = unbound()
    override suspend fun copyDocument(
        chatId: Long, remoteFileId: String, fileName: String, mimeType: String, caption: String
    ): RemoteDocument = unbound()

    @OptIn(DelicateCoroutinesApi::class)
    override fun downloadDocument(remoteFileId: String): Flow<TelegramDownloadEvent> =
        callbackFlow<TelegramDownloadEvent> {
            val subscribed = CompletableDeferred<Unit>()
            val downloadedFileId = CompletableDeferred<Int>()

            val job = launch {
                updates.onSubscription { subscribed.complete(Unit) }
                    .filterIsInstance<TdApi.UpdateFile>()
                    .filter { it.file.id == downloadedFileId.await() }
                    .collect { update ->
                        val local = update.file.local
                        val readyPath = update.file.readyPath()
                        if (readyPath != null) {
                            trySend(
                                TelegramDownloadEvent.Completed(readyPath, update.file.size)
                            )
                            close()
                        } else {
                            trySend(
                                TelegramDownloadEvent.Progress(
                                    local?.downloadedSize ?: 0,
                                    update.file.size.takeIf { it > 0 }
                                        ?: update.file.expectedSize
                                )
                            )
                        }
                    }
            }

            subscribed.await()
            val file: TdApi.File = remoteFile(remoteFileId)
            val fileId = file.id
            downloadedFileId.complete(fileId)
            claimFile(fileId)
            try {
                file.readyPath()?.let { path ->
                    trySend(TelegramDownloadEvent.Completed(path, file.size))
                    close()
                }

                if (!isClosedForSend) {
                    if (file.local?.isDownloadingCompleted == true) {
                        send<TdApi.Ok>(TdApi.DeleteFile(fileId))
                    }
                    val started: TdApi.File =
                        send(TdApi.DownloadFile(fileId, DOWNLOAD_PRIORITY, 0, 0, false))
                    started.readyPath()?.let { path ->
                        trySend(TelegramDownloadEvent.Completed(path, started.size))
                        close()
                    }
                }

                val resumer = launch {
                    while (true) {
                        delay(DOWNLOAD_RESUME_INTERVAL_MS)
                        val current = runCatching { send<TdApi.File>(TdApi.GetFile(fileId)) }.getOrNull()
                            ?: continue
                        if (current.local?.isDownloadingCompleted == true) break
                        if (current.local?.isDownloadingActive != true) {
                            SafeLog.w(
                                TAG,
                                "Download of file $fileId stalled at " +
                                        "${current.local?.downloadedSize ?: 0} of ${current.size}, restarting"
                            )
                            runCatching {
                                send<TdApi.File>(
                                    TdApi.DownloadFile(fileId, DOWNLOAD_PRIORITY, 0, 0, false)
                                )
                            }.onFailure { SafeLog.w(TAG, "Download restart of file $fileId failed", it) }
                        }
                    }
                }

                awaitClose {
                    resumer.cancel()
                    job.cancel()
                    client?.send(TdApi.CancelDownloadFile(fileId, true)) { }
                }
            } finally {
                releaseFile(fileId)
            }
        }.buffer(capacity = 64)

    override suspend fun fetchThumbnail(chatId: Long, messageId: Long): ByteArray? {
        val message = runCatching { send(TdApi.GetMessage(chatId, messageId)) }.getOrNull()
            ?: return null
        val document = (message.content as? TdApi.MessageDocument)?.document ?: return null

        document.thumbnail?.file?.let { thumbnailFile ->
            val downloaded = runCatching {
                send(TdApi.DownloadFile(thumbnailFile.id, THUMBNAIL_PRIORITY, 0, 0, true))
            }.getOrNull()
            val path = downloaded?.local?.path?.takeIf { it.isNotEmpty() }
            if (path != null) {
                runCatching { File(path).readBytes() }.getOrNull()?.let { return it }
            }
        }
        return document.minithumbnail?.data
    }

    private suspend fun remoteFile(remoteFileId: String): TdApi.File = try {
        send(TdApi.GetRemoteFile(remoteFileId, TdApi.FileTypeDocument()))
    } catch (documentFailure: TelegramException) {
        try {
            send(TdApi.GetRemoteFile(remoteFileId, TdApi.FileTypePhoto()))
        } catch (_: TelegramException) {
            throw documentFailure
        }
    }

    override suspend fun resolveFile(remoteFileId: String): TelegramFileInfo =
        remoteFile(remoteFileId).toInfo()

    override suspend fun getFileInfo(fileId: Int): TelegramFileInfo =
        send(TdApi.GetFile(fileId)).toInfo()

    override suspend fun requestFileRange(fileId: Int, offset: Long, limit: Long) {
        send(TdApi.DownloadFile(fileId, STREAM_PRIORITY, offset, limit, false))
    }

    override suspend fun readFilePart(fileId: Int, offset: Long, count: Long): ByteArray =
        send(TdApi.ReadFilePart(fileId, offset, count)).data

    override suspend fun cancelFileDownload(fileId: Int) {
        send(TdApi.CancelDownloadFile(fileId, false))
    }

    override fun claimFile(fileId: Int) {
        activeClaims.merge(fileId, 1, Int::plus)
        claimCounts.merge(fileId, 1L, Long::plus)
    }

    override fun releaseFile(fileId: Int) {
        activeClaims.computeIfPresent(fileId) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    override fun isFileClaimed(fileId: Int): Boolean = activeClaims.containsKey(fileId)

    override fun fileClaimCount(fileId: Int): Long = claimCounts[fileId] ?: 0

    override suspend fun clearDownloadedFiles() {
        if (client == null) {
            File(File(context.filesDir, "tdlib"), "files").deleteRecursively()
            return
        }
        send(TdApi.OptimizeStorage(0, 0, 0, 0, null, null, null, false, 0))
    }

    override suspend fun deleteLocalCopy(remoteFileId: String) {
        send(TdApi.DeleteFile(remoteFile(remoteFileId).id))
    }

    override fun fileUpdates(fileId: Int): Flow<TelegramFileInfo> =
        updates.filterIsInstance<TdApi.UpdateFile>()
            .filter { it.file.id == fileId }
            .map { it.file.toInfo() }

    /**
     * Search rather than getChatHistory: history answers from TDLib's cache, which on a fresh
     * session is nearly empty.
     */
    override suspend fun fetchDocuments(
        chatId: Long,
        fromMessageId: Long,
        limit: Int
    ): RemoteDocumentPage {
        if (fromMessageId == 0L) {
            runCatching { send<TdApi.Ok>(TdApi.OpenChat(chatId)) }
        }

        var found = searchMessages(chatId, fromMessageId, limit)
        var attempts = 0
        while (fromMessageId == 0L && found.messages.isEmpty() && attempts++ < HISTORY_RETRIES) {
            delay(HISTORY_RETRY_MS.milliseconds)
            found = searchMessages(chatId, fromMessageId, limit)
        }

        val documents = found.messages.mapNotNull { it.toRemoteDocument() }
        val oldest = found.messages.lastOrNull()?.id ?: 0L
        SafeLog.d(
            TAG,
            "Page from=$fromMessageId messages=${found.messages.size} " +
                    "mapped=${documents.size} next=$oldest"
        )
        return RemoteDocumentPage(
            documents = documents,
            nextFromMessageId = if (found.messages.isEmpty()) 0L else oldest
        )
    }

    private suspend fun searchMessages(
        chatId: Long,
        fromMessageId: Long,
        limit: Int
    ): TdApi.FoundChatMessages = send(
        TdApi.SearchChatMessages(
            chatId,
            null,
            "",
            null,
            fromMessageId,
            0,
            limit,
            null
        )
    )

    override suspend fun getDocument(chatId: Long, messageId: Long): RemoteDocument? =
        runCatching { send(TdApi.GetMessage(chatId, messageId)).toRemoteDocument() }
            .getOrNull()

    override suspend fun editCaption(chatId: Long, messageId: Long, caption: String): Unit = unbound()
    override suspend fun deleteMessages(chatId: Long, messageIds: List<Long>): Unit = unbound()

    override fun messageChanges(chatId: Long): Flow<MessageChange> = updates.mapNotNull { update ->
        when (update) {
            is TdApi.UpdateNewMessage -> update.message
                .takeIf { it.chatId == chatId && it.sendingState == null }
                ?.takeUnless { ownWrites.isOwnContent(it.id, it.content.captionText()) }
                ?.let { MessageChange.Updated(it.id) }

            is TdApi.UpdateMessageContent ->
                if (update.chatId == chatId &&
                    !ownWrites.isOwnContent(update.messageId, update.newContent.captionText())
                ) {
                    MessageChange.Updated(update.messageId)
                } else {
                    null
                }

            is TdApi.UpdateDeleteMessages ->
                if (update.chatId == chatId && update.isPermanent && !update.fromCache) {
                    ownWrites.deletedElsewhere(update.messageIds.toList())
                        .takeIf { it.isNotEmpty() }
                        ?.let { MessageChange.Deleted(it) }
                } else {
                    null
                }

            else -> null
        }
    }

    override suspend fun openChat(chatId: Long) {
        send<TdApi.Ok>(TdApi.OpenChat(chatId))
    }

    override suspend fun closeChat(chatId: Long) {
        send<TdApi.Ok>(TdApi.CloseChat(chatId))
    }

    private fun TdApi.MessageContent.captionText(): String? = when (this) {
        is TdApi.MessageDocument -> caption?.text
        is TdApi.MessageAudio -> caption?.text
        is TdApi.MessageVideo -> caption?.text
        is TdApi.MessagePhoto -> caption?.text
        is TdApi.MessageAnimation -> caption?.text
        else -> null
    }

    private fun TdApi.File.toInfo(): TelegramFileInfo = TelegramFileInfo(
        fileId = id,
        sizeBytes = size.takeIf { it > 0 } ?: expectedSize,
        localPath = local?.path?.takeIf { it.isNotEmpty() },
        isDownloadingCompleted = local?.isDownloadingCompleted == true,
        isDownloadingActive = local?.isDownloadingActive == true,
        downloadOffset = local?.downloadOffset ?: 0,
        downloadedPrefixSize = local?.downloadedPrefixSize ?: 0
    )

    private fun TdApi.Message.toRemoteDocument(): RemoteDocument? = when (val body = content) {
        is TdApi.MessageDocument -> remoteDocument(
            file = body.document.document,
            fileName = body.document.fileName,
            mimeType = body.document.mimeType,
            caption = body.caption?.text.orEmpty(),
            miniThumbnail = body.document.minithumbnail?.data
        )

        is TdApi.MessageAudio -> remoteDocument(
            file = body.audio.audio,
            fileName = body.audio.fileName,
            mimeType = body.audio.mimeType,
            caption = body.caption?.text.orEmpty(),
            miniThumbnail = body.audio.albumCoverMinithumbnail?.data
        )

        is TdApi.MessageVideo -> remoteDocument(
            file = body.video.video,
            fileName = body.video.fileName,
            mimeType = body.video.mimeType,
            caption = body.caption?.text.orEmpty(),
            miniThumbnail = body.video.minithumbnail?.data
        )

        is TdApi.MessagePhoto -> body.photo.sizes.maxByOrNull { it.photo.size }?.let { size ->
            remoteDocument(
                file = size.photo,
                fileName = "photo_$id.jpg",
                mimeType = "image/jpeg",
                caption = body.caption?.text.orEmpty(),
                miniThumbnail = body.photo.minithumbnail?.data
            )
        }

        else -> null
    }

    private fun TdApi.Message.remoteDocument(
        file: TdApi.File,
        fileName: String,
        mimeType: String,
        caption: String,
        miniThumbnail: ByteArray?
    ): RemoteDocument? {
        val remote = file.remote ?: return null
        if (remote.id.isNullOrEmpty()) return null
        return RemoteDocument(
            chatId = chatId,
            messageId = id,
            remoteFileId = remote.id,
            uniqueFileId = remote.uniqueId,
            fileName = fileName,
            mimeType = mimeType,
            sizeBytes = file.size,
            caption = caption,
            dateSeconds = date,
            miniThumbnail = miniThumbnail
        )
    }

    private fun TdApi.AuthenticationCodeType.toChannel(): CodeDeliveryChannel = when (this) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> CodeDeliveryChannel.TELEGRAM_APP
        is TdApi.AuthenticationCodeTypeSms -> CodeDeliveryChannel.SMS
        is TdApi.AuthenticationCodeTypeSmsWord -> CodeDeliveryChannel.SMS_WORD
        is TdApi.AuthenticationCodeTypeSmsPhrase -> CodeDeliveryChannel.SMS_PHRASE
        is TdApi.AuthenticationCodeTypeCall -> CodeDeliveryChannel.CALL
        is TdApi.AuthenticationCodeTypeFlashCall -> CodeDeliveryChannel.FLASH_CALL
        is TdApi.AuthenticationCodeTypeMissedCall -> CodeDeliveryChannel.MISSED_CALL
        is TdApi.AuthenticationCodeTypeFragment -> CodeDeliveryChannel.FRAGMENT
        is TdApi.AuthenticationCodeTypeFirebaseAndroid -> CodeDeliveryChannel.FIREBASE
        else -> CodeDeliveryChannel.OTHER
    }

    private fun TdApi.AuthenticationCodeType.codeLength(): Int? = when (this) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> length
        is TdApi.AuthenticationCodeTypeSms -> length
        is TdApi.AuthenticationCodeTypeCall -> length
        is TdApi.AuthenticationCodeTypeMissedCall -> length
        is TdApi.AuthenticationCodeTypeFragment -> length
        is TdApi.AuthenticationCodeTypeFirebaseAndroid -> length
        else -> null
    }

    companion object {
        private const val TAG = "TdLibTelegramClient"
        private const val CLIENT_WAIT_LIMIT_MS = 5_000
        private const val REQUEST_TIMEOUT_MS = 45_000L
        private const val PROXY_TEST_DC = 2
        private const val PROXY_NEEDS_CLIENT_CODE = 401
        private const val PROXY_TEST_TIMEOUT_SECONDS = 20.0
        private const val PROXY_READY_WAIT_MS = 10_000L
        private const val REQUEST_TIMEOUT_CODE = 408
        private const val CLIENT_WAIT_STEP_MS = 10L
        private const val DOWNLOAD_PRIORITY = 16
        const val DOWNLOAD_RESUME_INTERVAL_MS = 15_000L
        private const val THUMBNAIL_PRIORITY = 24
        private const val STREAM_PRIORITY = 32
        private const val HISTORY_RETRIES = 3
        private const val HISTORY_RETRY_MS = 400L
        private const val CLOSE_WAIT_LIMIT_MS = 5_000L
    }
}

/**
 * TDLib keeps reporting a completed copy after its cache file is removed, so the bytes must still
 * be on disk.
 */
private fun TdApi.File.readyPath(): String? {
    val local = this.local ?: return null
    if (!local.isDownloadingCompleted) return null
    val path = local.path
    if (path.isNullOrEmpty()) return null
    return path.takeIf { File(it).exists() }
}
