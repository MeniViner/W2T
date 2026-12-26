package w2t.local

import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.domain.model.AppTheme
import com.drdisagree.teledrive.domain.model.ThemeColor
import com.drdisagree.teledrive.domain.model.UserPreferences
import org.junit.Assert.*
import org.junit.Test

class LocalSettingsPolicyTest {
    @Test fun hebrewFirstOnlyForANewInstallWithNoSelection() {
        assertEquals("he", initialLanguage(10, 10, null))
        assertEquals("system", initialLanguage(10, 11, null))
        assertEquals("system", initialLanguage(10, 10, "system"))
        assertEquals("en", initialLanguage(10, 10, "en"))
        assertEquals("he", initialLanguage(10, 11, "he"))
    }

    @Test fun restoredSettingsCannotStartAccountOrMaintenanceWork() {
        val prefs = UserPreferences(
            storageChatId = 42L, autoBackupEnabled = true, instantBackupEnabled = true,
            proxyEnabled = true, deleteAfterUpload = true, linkPreviews = true,
            updateCheckEnabled = true, appLockEnabled = true
        ).localOnly()
        assertNull(prefs.storageChatId)
        assertFalse(prefs.autoBackupEnabled)
        assertFalse(prefs.instantBackupEnabled)
        assertFalse(prefs.proxyEnabled)
        assertFalse(prefs.deleteAfterUpload)
        assertFalse(prefs.linkPreviews)
        assertFalse(prefs.updateCheckEnabled)
        assertFalse(prefs.appLockEnabled)
        assertEquals(prefs, prefs.localOnly())
    }

    @Test fun presentationChoicesSurviveLocalPolicy() {
        val prefs = UserPreferences(
            language = AppLanguage.fromCode("he"), theme = AppTheme.DARK,
            themeColor = ThemeColor.TEAL, pureBlack = true, liquidGlass = true,
            blockScreenCapture = true, galleryGridSize = 5, showRecentFiles = false
        ).localOnly()
        assertEquals(AppLanguage.HEBREW, prefs.language)
        assertEquals(AppTheme.DARK, prefs.theme)
        assertEquals(ThemeColor.TEAL, prefs.themeColor)
        assertTrue(prefs.pureBlack)
        assertTrue(prefs.liquidGlass)
        assertTrue(prefs.blockScreenCapture)
        assertEquals(5, prefs.galleryGridSize)
        assertFalse(prefs.showRecentFiles)
    }
}
