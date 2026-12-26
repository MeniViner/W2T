package w2t.local

import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.domain.model.AppLanguage
import org.junit.Assert.*
import org.junit.Test
import w2t.account.ChatConnection
import w2t.account.Phase
import w2t.account.chatConnection

class FirstUseTest {
    @Test fun signInRequiresAPhaseAndAnIdentityAndNeverDependsOnDriveStatus() {
        assertEquals(ChatConnection.DISABLED, chatConnection(false, Phase.LOCAL, false))
        assertEquals(R.string.account_connect, chatConnection(true, Phase.LOCAL, false).action())
        assertEquals(R.string.a_resume, chatConnection(true, Phase.CONNECTING, false).action())
        assertEquals(ChatConnection.PAUSED, chatConnection(true, Phase.PAUSED, false))
        assertEquals(ChatConnection.RETRY, chatConnection(true, Phase.FAILED, false))
        assertEquals(R.string.f_account, chatConnection(true, Phase.LOCKED, false).action())
        assertEquals(ChatConnection.CHANGING, chatConnection(true, Phase.AUTHENTICATED, false))
        assertNull(chatConnection(true, Phase.STOPPING, true).action())
        assertNull(chatConnection(true, Phase.AUTHENTICATED, true).action())
        assertEquals(ChatConnection.CONNECTED, chatConnection(true, Phase.AUTHENTICATED, true))
    }

    @Test fun localeRequestUsesRuntimePackageAndFallsBackOnOlderOrRestrictedDevices() {
        val opened = mutableListOf<String>()
        val qa = "com.menis10tec.w2t.qa.cloud"
        assertFalse(openAppLanguageSettings(30, qa) { opened.add(it) })
        assertFalse(openAppLanguageSettings(32, qa) { opened.add(it) })
        assertTrue(openAppLanguageSettings(33, qa) { opened.add(it) })
        assertEquals(listOf("package:$qa"), opened)
        assertFalse(openAppLanguageSettings(34, qa) { throw SecurityException() })
    }

    @Test fun systemFollowsSupportedLocalesAndUserChoiceWins() {
        assertEquals(AppLanguage.HEBREW, effectiveLanguage(AppLanguage.SYSTEM, "fr-FR,iw-IL,en-US"))
        assertEquals(AppLanguage.ENGLISH, effectiveLanguage(AppLanguage.SYSTEM, "en-GB,he-IL"))
        assertEquals(AppLanguage.ENGLISH, effectiveLanguage(AppLanguage.SYSTEM, "fr-FR"))
        assertEquals(AppLanguage.HEBREW, effectiveLanguage(AppLanguage.HEBREW, "en-US"))
        assertEquals(AppLanguage.ENGLISH, effectiveLanguage(AppLanguage.ENGLISH, "he-IL"))
    }

    @Test fun aboutLinksAreScopedAndUnavailableHandlersAreReported() {
        val project = "https://github.com/MeniViner/W2T"
        assertEquals("$project/releases", AboutLink.RELEASES.url)
        assertEquals("$project/issues", AboutLink.SUPPORT.url)
        assertEquals("$project/blob/main/LICENSE", AboutLink.LICENSE.url)
        assertTrue(AboutLink.PRIVACY.url.startsWith("https://gist.github.com/MeniViner/"))
        assertTrue(AboutLink.HEEBO.url.endsWith("/ofl/heebo/OFL.txt"))
        assertTrue(AboutLink.TELEDRIVE.url.endsWith("/Mahmud0808/TeleDrive"))
        assertFalse(openAboutLink(AboutLink.PROJECT) { throw SecurityException() })
        assertTrue(openAboutLink(AboutLink.PROJECT) { assertEquals(project, it) })
    }
}
