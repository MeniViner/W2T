package w2t.account

import com.drdisagree.teledrive.core.telegram.TelegramProxyType
import com.drdisagree.teledrive.domain.model.ProxyServer
import org.junit.Assert.*
import org.junit.Test

class LoginRoutesTest {
    private val one = ProxyServer("one", "First", TelegramProxyType.SOCKS5,
        "first.invalid", 1080, "sample", "test fixture", isActive = true)
    private val two = ProxyServer("two", "Second", TelegramProxyType.MTPROTO,
        "second.invalid", 443, secret = "test fixture")

    @Test fun perDeviceProfilesRequireExplicitEnablement() {
        val saved = LoginRoutes(listOf(one, two))
        val reopened = LoginRoutes.decode(saved.bytes())
        assertEquals(saved.servers, reopened.servers)
        assertNull(reopened.selected())
        val enabled = LoginRoutes(reopened.servers, true)
        val route = checkNotNull(LoginRoutes.decode(enabled.bytes()).selected())
        assertEquals(one.host, route.host)
        assertEquals(one.type, route.type)
        assertEquals(one.password, route.password)
    }

    @Test fun rejectsInvalidOrAmbiguousRoutesInsteadOfFallingBack() {
        assertTrue(runCatching { LoginRoutes(listOf(one, two.copy(isActive = true)), true) }.isFailure)
        assertTrue(runCatching { LoginRoutes(listOf(one.copy(host = "invalid/data")), true) }.isFailure)
        assertTrue(runCatching { LoginRoutes(listOf(one.copy(port = 0)), true) }.isFailure)
        assertTrue(runCatching { LoginRoutes(listOf(two.copy(isActive = true, secret = null)), true) }.isFailure)
        val bytes = LoginRoutes(listOf(one), true).bytes()
        assertTrue(runCatching { LoginRoutes.decode(bytes.copyOf(bytes.size - 1)) }.isFailure)
    }
}
