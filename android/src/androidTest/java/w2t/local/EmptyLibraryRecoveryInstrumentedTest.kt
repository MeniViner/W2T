package w2t.local

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.chat.Transcript
import w2t.cloud.fullHash

/** Private, per-test library and preferences. No session, network, or production destinations. */
@RunWith(AndroidJUnit4::class)
class EmptyLibraryRecoveryInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(app.noBackupFilesDir, "empty-recovery-${UUID.randomUUID()}").apply { check(mkdir()) }
    private val stores = mutableSetOf<String>()
    private val account = 19L
    private val previous = "a".repeat(64)
    private val replacement = "b".repeat(64)
    private val other = "c".repeat(64)

    private inner class Client : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val store = "${root.name}-$name"
            stores.add(store)
            return super.getSharedPreferences(store, mode)
        }
    }

    private val client = Client()
    private val prefs = client.getSharedPreferences("media-sync", 0)
    private val library = Library(client)

    @After fun cleanup() {
        try {
            for (name in stores) app.deleteSharedPreferences(name)
        } finally { check(root.deleteRecursively()) }
    }

    private fun bind() {
        check(prefs.edit().putString("binding", previous)
            .putString("account-binding/$account", previous)
            .putBoolean("configured", true).putBoolean("protect/$previous", true)
            .putString("account-binding/20", other).putString("recovery-slot/20", other)
            .putBoolean("protect/$other", true).commit())
    }

    private fun refused(
        old: String? = previous, selected: String = replacement, target: Library = library,
        current: () -> Boolean = { true }
    ) {
        val before = prefs.all.toMap()
        assertThrows(IllegalStateException::class.java) {
            target.selectRecovery(account, old, selected, current)
        }
        assertEquals(before, prefs.all)
    }

    @Test fun existingCommittedChatBlocksSwitchEvenWithNoPendingWork() {
        bind()
        assertTrue(library.emptyForRecovery())
        val stage = File(root, "staging/${UUID.randomUUID()}").canonicalFile.apply { check(mkdir()) }
        val text = "12/03/2018, 14:32 - Dana: בהצלחה"
        val transcript = File(stage, "_chat.txt").apply { writeText(text) }
        val saved = library.commitNew(Snapshot(stage, "Family", "Asia/Jerusalem", true,
            transcript, emptyList(), fullHash(transcript), 1_780_000_000_000L,
            Transcript.parse(text, "Asia/Jerusalem", true), paths = emptyList(), skipped = emptyList(),
            importBinding = previous))
        // Isolate the actual directory guard from the queue guard.
        check(prefs.edit().remove("pending/$previous/${saved.conversationId}").commit())
        assertTrue(File(root, "staging").listFiles()!!.isEmpty())
        assertFalse(library.emptyForRecovery())
        refused()
        val reopened = Library(Client())
        val record = reopened.records().single()
        assertEquals(saved.conversationId, record.conversationId)
        assertEquals(text, reopened.open(record).transcript.readText())
    }

    @Test fun stagingCreatedAfterPreviewIncludingPendingComparisonIsPreserved() {
        bind()
        assertTrue(library.emptyForRecovery())
        val folder = File(root, "staging/${UUID.randomUUID()}").apply { check(mkdir()) }
        assertFalse(library.emptyForRecovery())
        refused()
        val review = File(folder, ".review.json").apply { writeText("synthetic-comparison") }
        refused(target = Library(Client()))
        assertEquals("synthetic-comparison", review.readText())
        check(folder.deleteRecursively())
        assertTrue(library.emptyForRecovery())
    }

    @Test fun queueAndPublicationMarkersInAnyScopeBlockRecovery() {
        bind()
        for (key in listOf("pending/$previous/id", "pending/$other/id", "before-setup/id",
            "publishing/$previous/id", "trash-op/$previous/id")) {
            assertTrue(library.emptyForRecovery())
            check(prefs.edit().putBoolean(key, true).commit())
            assertFalse(key, library.emptyForRecovery())
            refused()
            assertTrue(prefs.contains(key))
            check(prefs.edit().remove(key).commit())
        }
        assertTrue(library.emptyForRecovery())
    }

    @Test fun bothBindingsMustMatchAndSessionMustRemainCurrentThroughCommit() {
        bind()
        refused(old = null)
        refused(selected = previous)
        refused { false }
        var checks = 0
        refused { ++checks == 1 }
        assertTrue(checks >= 2)
        check(prefs.edit().putString("binding", other).commit())
        refused()
        check(prefs.edit().putString("binding", previous).putString("account-binding/$account", other).commit())
        refused()
        check(prefs.edit().remove("binding").commit())
        refused(old = null)
    }

    @Test fun confirmedSwitchSelectsOnlyThisAccountAndLeavesOldProtectionAndPointerIntact() {
        bind()
        val pointer = File(root, "cloud-v2/$account/destination-$account")
        check(pointer.parentFile!!.mkdirs())
        val original = byteArrayOf(4, 1, 7, 2)
        pointer.writeBytes(original)
        library.selectRecovery(account, previous, replacement) { true }
        val fresh = Client().getSharedPreferences("media-sync", 0)
        assertFalse(fresh.contains("binding"))
        assertEquals(replacement, fresh.getString("account-binding/$account", null))
        assertEquals(replacement, fresh.getString("recovery-slot/$account", null))
        assertEquals(account, fresh.getLong("activating", 0))
        assertTrue(fresh.getBoolean("configured", false))
        assertTrue(fresh.getBoolean("protect/$previous", false))
        assertTrue(fresh.getBoolean("protect/$other", false))
        assertFalse(fresh.contains("protect/$replacement"))
        assertEquals(other, fresh.getString("account-binding/20", null))
        assertEquals(other, fresh.getString("recovery-slot/20", null))
        assertArrayEquals(original, pointer.readBytes())
        // A delayed confirmation from the old screen cannot overwrite the new selection.
        refused(selected = other, target = Library(Client()))
    }

    @Test fun freshUnboundClientCanSelectWithoutMakingTheDestinationActivePrematurely() {
        assertTrue(library.emptyForRecovery())
        library.selectRecovery(account, null, replacement) { true }
        assertFalse(prefs.contains("binding"))
        assertTrue(prefs.getBoolean("configured", false))
        assertEquals(account, prefs.getLong("activating", 0))
        assertEquals(replacement, prefs.getString("account-binding/$account", null))
        assertEquals(replacement, prefs.getString("recovery-slot/$account", null))
        refused(old = null, selected = other)
    }

    @Test fun refusedPreferenceTransactionIsReportedWithoutSelectingAReplacement() {
        bind()
        var attempts = 0
        // Reject before persistence. This models an editor reporting commit=false, not a
        // device power failure or the platform cache state after an actual disk error.
        val deny = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val type = SharedPreferences.Editor::class.java
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { editor, method, _ ->
                    when (method.name) {
                        "commit" -> { attempts++; false }
                        "apply" -> error("Recovery must wait for durable commit")
                        else -> editor
                    }
                } as SharedPreferences.Editor
            }
        }
        val failing = object : ContextWrapper(client) {
            override fun getSharedPreferences(name: String, mode: Int) =
                if (name == "media-sync") deny else client.getSharedPreferences(name, mode)
        }
        refused(target = Library(failing))
        assertEquals(1, attempts)
        assertEquals(previous, prefs.getString("binding", null))
        assertFalse(prefs.contains("recovery-slot/$account"))
        assertFalse(prefs.contains("activating"))
    }
}
