package w2t.account

import com.drdisagree.teledrive.core.telegram.*
import com.drdisagree.teledrive.presentation.onboarding.OnboardingStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

@OptIn(ExperimentalCoroutinesApi::class)
class AccountControllerTest {
    private class FakeVault : SessionVault {
        var record: SessionRecord? = null
        var denied = false
        override var blockedUntil = 0L
        override fun exists() = record != null
        override fun open(credentials: TelegramCredentials?): SessionRecord {
            check(!denied)
            if (credentials != null) record = SessionRecord(credentials, ByteArray(32))
            return checkNotNull(record)
        }
        override fun remember(record: SessionRecord, accountId: Long) {
            this.record = SessionRecord(record.credentials, record.databaseKey, accountId)
        }
        override fun clear() { record = null }
    }

    private val vault = FakeVault()
    private val key = TelegramCredentials(42, "0".repeat(32))
    private val auth = MutableStateFlow<TelegramAuthState>(TelegramAuthState.WaitingForPhoneNumber)
    private val calls = mutableListOf<String>()
    private var userId = 20L
    private var failWithWait = false
    private var routeAccepted = false
    private val permits = mutableListOf<() -> Boolean>()

    // A strict allowlist makes accidental drive discovery or mutation fail the test.
    private fun fake(allowed: () -> Boolean): TelegramClient {
        permits.add(allowed)
        return Proxy.newProxyInstance(
            TelegramClient::class.java.classLoader, arrayOf(TelegramClient::class.java)
        ) { _, method, args ->
            assertTrue(allowed())
            calls.add(method.name)
            when (method.name) {
                "getAuthState" -> auth
                "start", "logout" -> Unit
                "applyProxy", "reconnect" -> check(routeAccepted)
                "submitPhoneNumber" -> if (failWithWait) {
                    // Throwing from a Java proxy wraps checked exceptions in UndeclaredThrowableException.
                    // Resume the suspend call exactly as the TDLib callback does instead.
                    val continuation = args.last() as Continuation<*>
                    continuation.resumeWithException(TelegramException(429, "retry", 120))
                    COROUTINE_SUSPENDED
                } else Unit
                "getCurrentUser" -> TelegramUser(userId, "Example", "", null, "", false)
                else -> throw AssertionError(method.name)
            }
        } as TelegramClient
    }

    private fun TestScope.controller(
        enabled: Boolean = true,
        routes: (() -> LoginRoutes)? = null
    ) = AccountController(
        this, enabled, vault,
        create = { _, permit -> fake(permit) },
        close = { calls.add("close") },
        io = StandardTestDispatcher(testScheduler),
        routes = routes
    )

    @Test fun offlineVariantNeverOpensSavedCredentialsOrCreatesTransport() = runTest {
        vault.open(key)
        vault.denied = true
        val account = controller(false)
        account.connect()
        account.submitCredentials("42", key.apiHash)
        advanceUntilIdle()
        assertEquals(Phase.LOCAL, account.phase.value)
        assertTrue(permits.isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test fun cancellationBeforeSubmitHasNoTransportSideEffects() = runTest {
        val account = controller()
        account.connect()
        assertEquals(OnboardingStep.API_CREDENTIALS, account.form.value.step)
        account.pause()
        advanceUntilIdle()
        assertEquals(Phase.LOCAL, account.phase.value)
        assertTrue(permits.isEmpty())
        assertFalse(vault.exists())
    }

    @Test fun interruptedLoginNeedsExplicitResumeAndNeverReusesPermit() = runTest {
        val account = controller()
        account.connect()
        repeat(2) { account.submitCredentials("42", key.apiHash) }
        runCurrent()
        assertEquals(OnboardingStep.PHONE, account.form.value.step)
        repeat(2) { account.submitPhone("+10000000000") }
        runCurrent()
        assertEquals(1, calls.count { it == "submitPhoneNumber" })
        assertEquals(1, permits.size)
        account.pause()
        assertFalse(permits.first()())
        runCurrent()
        auth.value = TelegramAuthState.Ready
        val restarted = controller()
        runCurrent()
        assertEquals(Phase.PAUSED, restarted.phase.value)
        assertNull(restarted.authenticated.value)
        assertEquals(1, permits.size)
        restarted.connect()
        runCurrent()
        assertEquals(userId, restarted.authenticated.value?.user?.id)
        assertFalse(permits.first()())
        restarted.signOut()
        assertNull(restarted.authenticated.value)
        advanceUntilIdle()
        assertFalse(permits.last()())
        assertFalse(vault.exists())
        assertEquals(1, calls.count { it == "logout" })
    }

    @Test fun differentUserCannotReusePersistedBinding() = runTest {
        vault.remember(vault.open(key), 18L)
        auth.value = TelegramAuthState.Ready
        val account = controller()
        account.connect()
        advanceUntilIdle()
        assertEquals(Phase.LOCKED, account.phase.value)
        assertNull(account.authenticated.value)
        assertEquals(18L, vault.record?.accountId)
        assertFalse(permits.single()())
    }

    @Test fun deniedKeyAccessLeavesSessionLockedWithoutNetwork() = runTest {
        vault.open(key)
        vault.denied = true
        val account = controller()
        account.connect()
        advanceUntilIdle()
        assertEquals(Phase.LOCKED, account.phase.value)
        assertTrue(permits.isEmpty())
        assertTrue(vault.exists())
    }

    @Test fun revokedSessionStopsTransportAndDoesNotReauthenticate() = runTest {
        vault.open(key)
        auth.value = TelegramAuthState.Ready
        val account = controller()
        account.connect()
        runCurrent()
        assertNotNull(account.authenticated.value)
        auth.value = TelegramAuthState.LoggingOut
        runCurrent()
        auth.value = TelegramAuthState.Ready
        advanceUntilIdle()
        assertEquals(Phase.PAUSED, account.phase.value)
        assertNull(account.authenticated.value)
        assertFalse(permits.single()())
        assertEquals(1, calls.count { it == "getCurrentUser" })
    }

    @Test fun serverWaitIsHonouredEvenAfterPauseAndRecreation() = runTest {
        failWithWait = true
        vault.open(key)
        val account = controller()
        account.connect()
        runCurrent()
        account.submitPhone("+10000000000")
        runCurrent()
        assertTrue(vault.blockedUntil > System.currentTimeMillis())
        account.submitPhone("+10000000000")
        account.pause()
        runCurrent()
        val next = controller()
        next.connect()
        runCurrent()
        assertEquals(1, permits.size)
        assertEquals(1, calls.count { it == "submitPhoneNumber" })
        next.pause()
        advanceUntilIdle()
    }

    @Test fun proxySetupPrecedesAccountReadAndRequiresOptIn() = runTest {
        vault.open(key)
        auth.value = TelegramAuthState.Ready
        var opened = 0
        val account = controller(routes = { opened++; LoginRoutes() })
        runCurrent()
        assertEquals(0, opened)
        assertTrue(calls.isEmpty())
        routeAccepted = true
        account.connect()
        runCurrent()
        assertEquals(1, opened)
        assertEquals(listOf("start", "applyProxy", "reconnect", "getAuthState", "getCurrentUser"), calls.take(5))
        account.pause()
        advanceUntilIdle()
    }

    @Test fun unreadableRoutePreventsTransportCreation() = runTest {
        vault.open(key)
        val account = controller(routes = { error("Unreadable encrypted route") })
        account.connect()
        advanceUntilIdle()
        assertTrue(permits.isEmpty())
        assertEquals(Phase.FAILED, account.phase.value)
    }
}
