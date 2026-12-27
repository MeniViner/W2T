package w2t.local

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.R
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*

/** Only the offline QA package, with a synthetic release. Run with and without POST_NOTIFICATIONS. */
class UpdateAlertsTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val prefs = app.getSharedPreferences("w2t-updates", 0)
    private val release = Update("0.1.6", 123456, "b".repeat(64))

    @Before @After fun resetAlerts() {
        check(app.packageName == "com.menis10tec.w2t.qa")
        manager.cancel(UPDATE_ID)
        prefs.edit().clear().commit()
    }

    @Test fun installerIsShareableAndCleanupIsScoped() {
        val directory = java.io.File(app.cacheDir, "updates").apply { mkdirs() }
        val old = java.io.File.createTempFile("update-", ".apk", directory)
        val current = java.io.File.createTempFile("update-", ".apk", directory)
        val unrelated = java.io.File.createTempFile("other-", ".apk", directory)
        try {
            current.writeText("synthetic")
            val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".fileprovider", current)
            assertEquals("synthetic", app.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            assertTrue(old.setLastModified(1000L))
            assertTrue(unrelated.setLastModified(1000L))
            app.pruneOldUpdates()
            assertFalse(old.exists())
            assertTrue(current.exists())
            assertTrue(unrelated.exists())
            pruneInstallers(directory, Long.MAX_VALUE)
            assertFalse(current.exists())
            assertTrue(unrelated.exists())
        } finally {
            listOf(old, current, unrelated).forEach { it.delete() }
        }
    }

    @Test fun inAppAndSystemAlertsHaveIndependentDelivery() {
        val enabled = app.updateNotificationsEnabled()
        var requests = 0
        val alerts = UpdateAlerts(app, "0.1.5") { requests++; release }
        ui.setContent { MaterialTheme { UpdatePrompt(alerts) } }
        runBlocking { alerts.check() }
        val title = ui.activity.getString(R.string.up_available, release.version)
        ui.waitUntil(5000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(title).assertIsDisplayed()
        if (enabled) {
            ui.waitUntil(5000) { manager.activeNotifications.any { it.id == UPDATE_ID } }
            val notice = manager.activeNotifications.single { it.id == UPDATE_ID }.notification
            assertEquals(app.getString(R.string.up_available, release.version),
                notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertNotNull(notice.contentIntent)
        } else {
            assertFalse(manager.activeNotifications.any { it.id == UPDATE_ID })
            assertFalse(prefs.contains("notified"))
        }
        ui.onNodeWithText(ui.activity.getString(R.string.up_later)).performClick()
        ui.onNodeWithText(title).assertDoesNotExist()
        manager.cancel(UPDATE_ID)
        ui.waitUntil(5000) { manager.activeNotifications.none { it.id == UPDATE_ID } }
        val restarted = UpdateAlerts(app, "0.1.5") { error("cache should be used") }
        runBlocking {
            assertEquals(release, restarted.check())
            assertNull(restarted.offer.value)
            restarted.check(opened = true)
            assertEquals(release, restarted.offer.value)
            assertEquals(1, requests)
            assertFalse(manager.activeNotifications.any { it.id == UPDATE_ID })
            val newer = UpdateAlerts(app, "0.1.5") { release.copy(version = "0.1.7") }
            prefs.edit().remove("checked").remove("attempt").commit()
            newer.check()
            assertEquals("0.1.7", newer.offer.value?.version)
            if (enabled) assertEquals("0.1.7", prefs.getString("notified", null))
            val upgraded = UpdateAlerts(app, "0.1.7") { null }
            assertNull(upgraded.check())
            assertNull(upgraded.offer.value)
        }
    }
}
