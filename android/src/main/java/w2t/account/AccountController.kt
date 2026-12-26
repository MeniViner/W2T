package w2t.account

import com.drdisagree.teledrive.core.common.AppError
import com.drdisagree.teledrive.core.telegram.*
import com.drdisagree.teledrive.domain.model.Country
import com.drdisagree.teledrive.presentation.common.toUiText
import com.drdisagree.teledrive.presentation.onboarding.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicBoolean

internal class SessionRecord(
    val credentials: TelegramCredentials,
    val databaseKey: ByteArray,
    val accountId: Long? = null
)

internal interface SessionVault {
    fun exists(): Boolean
    fun open(credentials: TelegramCredentials?): SessionRecord
    fun remember(record: SessionRecord, accountId: Long)
    fun clear()
    var blockedUntil: Long
}

class ActiveAccount<C : TelegramClient>(val client: C, val user: TelegramUser)

internal enum class Phase { LOCAL, CONNECTING, AUTHENTICATED, STOPPING, PAUSED, LOCKED, FAILED }

/** Serialized on the main dispatcher. A permit belongs to one client instance and is never reused. */
internal class AccountController<C : TelegramClient>(
    private val scope: CoroutineScope,
    private val networkEnabled: Boolean,
    private val vault: SessionVault,
    private val create: (SessionRecord, () -> Boolean) -> C,
    private val close: suspend (C) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val routes: (() -> LoginRoutes)? = null
) : LoginActions {
    private val _authenticated = MutableStateFlow<ActiveAccount<C>?>(null)
    val authenticated = _authenticated.asStateFlow()
    val phase = MutableStateFlow(if (networkEnabled && vault.exists()) Phase.PAUSED else Phase.LOCAL)
    val form = MutableStateFlow(OnboardingUiState(step = OnboardingStep.API_CREDENTIALS))
    private var permit = AtomicBoolean(false)
    private var client: C? = null
    private var session: Job? = null
    private var operation: Job? = null
    private var countries: Job? = null
    private var qrReset = false
    private var waitingUntil = 0L

    fun connect() {
        if (!networkEnabled || phase.value !in setOf(Phase.LOCAL, Phase.PAUSED, Phase.FAILED)) return
        form.value = OnboardingUiState(step = OnboardingStep.API_CREDENTIALS)
        if (delayRequired()) return
        phase.value = Phase.CONNECTING
        if (vault.exists()) start(null)
    }

    override fun submitCredentials(id: String, hash: String) {
        if (phase.value != Phase.CONNECTING || session != null || form.value.working) return
        if (delayRequired()) return
        if (vault.exists()) {
            start(null)
            return
        }
        val apiId = id.trim().toIntOrNull()
        if (apiId == null || apiId <= 0 || !Regex("[a-fA-F0-9]{32}").matches(hash.trim())) {
            form.update { it.copy(error = AppError.InvalidApiCredentials.toUiText()) }
            return
        }
        start(TelegramCredentials(apiId, hash.trim()))
    }

    private fun start(credentials: TelegramCredentials?) {
        form.update { it.copy(working = true, error = null) }
        val access = AtomicBoolean(true)
        permit = access
        session = scope.launch {
            val record = try {
                withContext(io) { vault.open(credentials) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stop(Phase.LOCKED)
                return@launch
            }
            try {
                // Resolve the encrypted route before opening TDLib. A corrupt profile must never
                // silently become a direct authentication attempt.
                val route = withContext(io) { routes?.invoke() }
                val current = create(record, access::get)
                client = current
                current.start(record.credentials)
                if (route != null) current.applyLoginRoute(route)
                current.authState.collectLatest { auth ->
                    if (!access.get()) return@collectLatest
                    if (_authenticated.value != null && auth != TelegramAuthState.Ready) {
                        stop(Phase.PAUSED)
                        return@collectLatest
                    }
                    val previous = form.value.copy(working = false, error = null)
                    when (auth) {
                        TelegramAuthState.Ready -> {
                            form.value = previous.copy(working = true)
                            val user = current.getCurrentUser()
                            if (user.id <= 0 || (record.accountId != null && user.id != record.accountId)) {
                                stop(Phase.LOCKED)
                                return@collectLatest
                            }
                            withContext(io) { vault.remember(record, user.id) }
                            if (current.authState.value == TelegramAuthState.Ready && access.get()) {
                                _authenticated.value = ActiveAccount(current, user)
                                phase.value = Phase.AUTHENTICATED
                                form.value = OnboardingUiState()
                            }
                        }
                        TelegramAuthState.WaitingForPhoneNumber -> {
                            qrReset = false
                            form.value = previous.copy(step = OnboardingStep.PHONE, qrMode = false, qrLink = null)
                        }
                        is TelegramAuthState.WaitingForCode -> form.value = previous.copy(
                            step = OnboardingStep.CODE, codePhoneNumber = auth.phoneNumber,
                            codeChannel = auth.channel, codeLength = auth.codeLength,
                            resendAtMillis = System.currentTimeMillis() + auth.resendTimeoutSeconds.coerceAtLeast(0) * 1000L)
                        is TelegramAuthState.WaitingForPassword -> form.value =
                            previous.copy(step = OnboardingStep.PASSWORD, passwordHint = auth.passwordHint)
                        TelegramAuthState.WaitingForEmailAddress ->
                            form.value = previous.copy(step = OnboardingStep.EMAIL_ADDRESS)
                        is TelegramAuthState.WaitingForEmailCode -> form.value = previous.copy(
                            step = OnboardingStep.EMAIL_CODE, codePhoneNumber = auth.emailPattern,
                            codeLength = auth.codeLength)
                        is TelegramAuthState.WaitingForQrScan -> form.value =
                            previous.copy(step = OnboardingStep.PHONE, qrMode = true, qrLink = auth.link)
                        TelegramAuthState.Closed -> if (!qrReset) stop(Phase.FAILED)
                        TelegramAuthState.LoggingOut -> stop(Phase.PAUSED)
                        is TelegramAuthState.Failed, TelegramAuthState.RegistrationRequired -> stop(Phase.FAILED)
                        TelegramAuthState.Uninitialized, TelegramAuthState.Initializing -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                stop(Phase.FAILED)
            } catch (_: Exception) {
                stop(Phase.FAILED)
            }
        }
    }

    // Honour Telegram's server wait across retries and app restarts. Never retry automatically.
    private fun delayRequired(): Boolean {
        val remaining = maxOf(waitingUntil, vault.blockedUntil) - System.currentTimeMillis()
        if (remaining <= 0L) return false
        val error = AppError.RateLimited(((remaining + 999L) / 1000L).toInt()).toUiText()
        form.update { it.copy(error = error, working = false) }
        return true
    }

    private fun submit(block: suspend C.() -> Unit) {
        val current = client ?: return
        if (phase.value != Phase.CONNECTING || form.value.working || operation?.isActive == true) return
        if (delayRequired()) return
        form.update { it.copy(working = true, error = null) }
        operation = scope.launch {
            try {
                current.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                qrReset = false
                val failure = when {
                    e is TelegramException && e.isRateLimit -> {
                        val seconds = (e.retryAfterSeconds ?: 60).coerceAtLeast(1)
                        waitingUntil = System.currentTimeMillis() + (seconds + 1L) * 1000L
                        withContext(NonCancellable + io) { vault.blockedUntil = waitingUntil }
                        AppError.RateLimited(seconds)
                    }
                    e is TelegramException && e.message.contains("CODE_INVALID") -> AppError.IncorrectCode
                    e is TelegramException && e.message.contains("PASSWORD_HASH_INVALID") -> AppError.IncorrectPassword
                    e is TelegramException && e.message.contains("PHONE_NUMBER_INVALID") -> AppError.InvalidPhoneNumber
                    else -> AppError.AuthenticationFailed()
                }
                form.update { it.copy(working = false, error = failure.toUiText()) }
            }
        }
    }

    override fun submitPhone(number: String) = submit { submitPhoneNumber(number) }
    override fun requestQr() = submit { requestQrCodeAuthentication() }
    override fun cancelQr() = submit {
        qrReset = true
        restartAuthentication()
        if (routes != null) applyLoginRoute(withContext(io) { routes.invoke() })
    }

    private suspend fun C.applyLoginRoute(route: LoginRoutes) {
        applyProxy(route.selected())
        reconnect()
    }
    override fun submitCode(code: String) = submit { this.submitCode(code) }
    override fun resendCode() {
        val state = form.value
        if (state.step != OnboardingStep.CODE || state.resendAtMillis > System.currentTimeMillis()) return
        submit {
            this.resendCode()
            form.update { it.copy(working = false) }
        }
    }
    override fun submitPassword(password: String) = submit { this.submitPassword(password) }
    override fun submitEmail(email: String) = submit { submitEmailAddress(email.trim()) }
    override fun submitEmailCode(code: String) = submit { this.submitEmailCode(code) }
    override fun selectCountry(country: Country) { form.update { it.copy(selectedCountry = country) } }
    override fun loadCountries() {
        val current = client ?: return
        if (countries?.isActive == true || form.value.countries.isNotEmpty()) return
        countries = scope.launch {
            val data = try {
                withTimeoutOrNull(8_000) { current.countries() }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { emptyList() }
            form.update { it.copy(countries = data,
                countryLoadState = if (data.isEmpty()) CountryLoadState.FAILED else CountryLoadState.READY) }
        }
    }

    fun pause() = stop(Phase.PAUSED)
    fun signOut() = stop(Phase.LOCAL, erase = true)

    private fun stop(target: Phase, erase: Boolean = false) {
        if (phase.value == Phase.STOPPING || phase.value == Phase.LOCAL) return
        val active = client
        val revoke = erase && authenticated.value != null
        val access = permit
        if (!revoke) access.set(false)
        _authenticated.value = null
        phase.value = Phase.STOPPING
        val pending = listOfNotNull(session, countries, operation)
        pending.forEach { it.cancel() }
        client = null
        session = null
        countries = null
        operation = null
        qrReset = false
        form.value = OnboardingUiState()
        // The view model may already have been cleared. Cleanup outlives its cancelled jobs.
        CoroutineScope(scope.coroutineContext.minusKey(Job)).launch {
            pending.joinAll()
            val success = withContext(io) {
                runCatching {
                    try {
                        if (revoke) active?.logout()
                    } finally {
                        access.set(false)
                        if (active != null) close(active)
                    }
                    if (erase) vault.clear()
                }.isSuccess
            }
            phase.value = when {
                !success -> Phase.LOCKED
                target == Phase.PAUSED && !vault.exists() -> Phase.LOCAL
                else -> target
            }
        }
    }
}
