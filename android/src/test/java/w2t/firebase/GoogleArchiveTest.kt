package w2t.firebase

import com.drdisagree.teledrive.core.telegram.TelegramCredentials
import com.drdisagree.teledrive.core.telegram.TelegramUser
import com.drdisagree.teledrive.domain.model.AppTheme
import com.drdisagree.teledrive.domain.model.UserPreferences
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.fullHash
import w2t.local.HostLibrary
import w2t.local.Library

class GoogleArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val user = Store()
    private val scope = "a".repeat(64)
    private fun device() = HostLibrary(temp.newFolder()).also {
        it.prefs.edit().putString(GOOGLE_OWNER, user.owner).commit()
    }
    private fun HostLibrary.syncer() = GoogleArchive(storage, user) { prefs.getString(GOOGLE_OWNER, null) == user.owner }
    private fun transcript() = temp.newFile("Family.txt").apply {
        writeText("12/03/2018, 14:32 - Dana: movie.mp4 (file attached)\n12/03/2018, 14:33 - Lee: שלום\n12/03/2018, 14:34 - Dana: Sunday")
    }

    @Test fun freshInstallWithoutTelegram() = runBlocking {
        val first = device()
        val export = transcript()
        val media = temp.newFile("movie.mp4").apply { writeText("private-binary-sentinel".repeat(200)) }
        val id = first.ingest(export, media).conversationId
        first.syncer().sync("")
        assertEquals(2, user.heads.size)
        assertFalse(user.parts.values.any { it.decodeToString().contains("private-binary-sentinel") })
        val clean = device()
        clean.syncer().sync("")
        val loaded = clean.library.open(clean.library.records().single())
        assertEquals(id, loaded.conversationId)
        assertEquals(export.readText(), loaded.transcript.readText())
        assertEquals(3, loaded.messages.size)
        assertEquals(1, loaded.media.size)
        assertFalse(loaded.media.single().exists())
        assertEquals("media", Library.googleReceipt(clean.prefs, id))
        assertFalse(clean.prefs.contains("archive-ready/$id"))
        assertFalse(clean.prefs.contains("verified/$id"))
        first.syncer().sync("")
        clean.syncer().sync("")
        assertEquals(2, user.writes)
        clean.prefs.edit().remove(GOOGLE_OWNER).commit()
        assertTrue(clean.library.records().isEmpty())
        clean.prefs.edit().putString(GOOGLE_OWNER, ownerKey("another")).commit()
        assertTrue(clean.library.records().isEmpty())
        assertTrue(runCatching { clean.syncer().sync("") }.isFailure)
        clean.prefs.edit().putString(GOOGLE_OWNER, user.owner).commit()
        assertEquals(id, clean.library.records().single().conversationId)
    }

    @Test fun updatedChatAdvancesOnceAndTrashIsRespected() = runBlocking {
        val first = device()
        val source = transcript()
        val id = first.ingest(source).conversationId
        first.syncer().sync("")
        val second = device()
        second.syncer().sync("")
        source.appendText("\n12/03/2018, 14:38 - Lee: Monday")
        assertEquals(id, first.ingest(source).conversationId)
        first.syncer().sync("")
        second.syncer().sync("")
        second.syncer().sync("")
        assertEquals(4, second.library.open(second.library.records().single()).messages.size)
        assertEquals(4, user.writes)
        assertTrue(first.library.trashConversation(id))
        first.syncer().sync("")
        second.syncer().sync("")
        assertTrue(second.library.records().isEmpty())
        val clean = device()
        clean.syncer().sync("")
        assertTrue(clean.library.records().isEmpty())
        assertTrue(first.library.restoreTrash(id))
        first.syncer().sync("")
        second.syncer().sync("")
        assertEquals(id, second.library.records().single().conversationId)
    }

    @Test fun textReceiptIsScopedAndCannotSurviveAnEditOrAuthorizeMediaCleanup() = runBlocking {
        val client = device()
        val data = transcript()
        val id = client.ingest(data).conversationId
        assertNull(Library.googleReceipt(client.prefs, id))
        client.syncer().sync("")
        assertEquals("text", Library.googleReceipt(client.prefs, id))
        val revision = checkNotNull(client.library.currentPublicationRevision(id))
        val parent = checkNotNull(client.library.remoteLabel(id))
        data.appendText("\n12/03/2018, 14:37 - Lee: new row")
        assertEquals(id, client.ingest(data).conversationId)
        assertNull(Library.googleReceipt(client.prefs, id))
        assertFalse(client.library.confirmText(id, parent, revision) { true })
        client.syncer().sync("")
        assertEquals("text", Library.googleReceipt(client.prefs, id))
        assertFalse(Library.hasCurrentReceipt(client.prefs, scope, id))
        client.prefs.edit().putString(GOOGLE_OWNER, ownerKey("another")).commit()
        assertNull(Library.googleReceipt(client.prefs, id))
    }

    @Test fun localImportRemainsVisibleAfterLeavingPairedGoogleAccount() = runBlocking {
        val client = device()
        client.prefs.edit().putString("binding", scope).putString("google-pair/$scope", user.owner)
            .putBoolean("configured", true).remove(GOOGLE_OWNER).commit()
        val id = client.ingest(transcript()).conversationId
        val imported = client.library.records().single()
        assertEquals(id, imported.conversationId)
        assertNull(client.library.owner(imported))
        assertNull(client.library.textOwner(id))
    }

    @Test fun accountChangeFencesStagedImports() = runBlocking {
        val client = device()
        val staged = client.stage(transcript())
        client.prefs.edit().putString(GOOGLE_OWNER, ownerKey("different")).commit()
        assertTrue(runCatching { client.library.commitNew(staged) }.isFailure)
        assertTrue(client.library.allRecords().isEmpty())
        client.prefs.edit().putString(GOOGLE_OWNER, user.owner).commit()
        assertTrue(client.library.commitNew(staged).saved)
    }

    @Test fun doNotClaimExistingAnonymousImports() = runBlocking {
        val first = HostLibrary(temp.newFolder())
        first.ingest(transcript())
        first.prefs.edit().putString(GOOGLE_OWNER, user.owner).commit()
        first.syncer().sync("")
        assertTrue(user.parts.isEmpty())
    }

    @Test fun verifiedDriveMigratesOnlyMatchingTranscripts() = runBlocking {
        val old = Store()
        val telegram = GoogleDocuments(old) { true }
        val source = device()
        val id = source.ingest(transcript()).conversationId
        GoogleArchive(source.storage, old) { true }.sync("")
        source.prefs.edit().remove("google-owner/$id").putString("binding", scope)
            .putString("owner/$id", scope).commit()
        val hint = TelegramHint(scope, "A", "example", "")
        source.syncer().link(hint, telegram)
        assertEquals(user.owner, source.library.textOwner(id))
        assertEquals(hint, user.previousTelegram())
        assertEquals(old.heads, user.heads)
        val clean = device()
        clean.syncer().sync(scope)
        assertEquals(id, clean.library.records().single().conversationId)
        assertFalse(clean.prefs.contains("verified/$id"))
        assertTrue(runCatching { source.syncer().link(hint.copy(scope = "b".repeat(64)), telegram) }.isFailure)
        assertEquals(scope, user.previousTelegram()?.scope)
    }

    @Test fun interruptedChunkAndAccountChangeNeverPublish() = runBlocking {
        val data = temp.newFile().apply { writeBytes(ByteArray(CHUNK + 5) { 42 }) }
        val hash = fullHash(data)
        val docs = GoogleDocuments(user) { user.active() }
        user.afterPart = { user.ok = false }
        assertTrue(runCatching { docs.uploadStreamedTranscript(hash, data) }.isFailure)
        assertEquals(1, user.parts.size)
        assertTrue(user.heads.isEmpty())
        user.ok = true
        user.afterPart = {}
        docs.uploadStreamedTranscript(hash, data)
        val destination = File(temp.root, "copy")
        docs.download(hash, destination)
        assertEquals(hash, fullHash(destination))
        destination.delete()
        user.parts.getValue(hash to 1)[0] = 0
        assertTrue(runCatching { docs.download(hash, destination) }.isFailure)
        assertFalse(destination.exists())
        assertTrue(runCatching { docs.upload(hash, data) }.isFailure)
        assertTrue(runCatching { Header("media", 1) }.isFailure)
        assertTrue(runCatching { Header("transcript-v2", 83890177) }.isFailure)
    }

    @Test fun contactHintIsNotAFullPhoneNumber() {
        val who = TelegramUser(123, "Lee", "Smith", "@lee", "+1 555 123 4567", false)
        val hint = TelegramHint.from(scope, who)
        assertEquals("Lee Smith · @lee", hint.caption())
        assertTrue(hint.last4.isBlank())
        assertFalse(hint.toString().contains("555"))
        val masked = TelegramHint.from(scope, who.copy(username = null))
        assertEquals("Lee Smith · ••••4567", masked.caption())
        assertEquals("4567", masked.last4)
        assertNotEquals(ownerKey("uid1"), ownerKey("uid2"))
    }

    @Test fun selfNameAndResetUseConversationIdOnly() = runBlocking {
        val first = device()
        val id = first.ingest(transcript()).conversationId
        first.syncer().sync("")
        first.library.setSelfName(id, "Dana")
        first.library.setSelfName("not-our-record", "Private")
        val p = PortableSettings(first.storage, Settings(UserPreferences()))
        p.syncReaderNames(user) { true }
        assertEquals(mapOf(id to "Dana"), user.readerNames())
        val clean = device()
        clean.syncer().sync("")
        val q = PortableSettings(clean.storage, Settings(UserPreferences()))
        q.syncReaderNames(user) { true }
        val people = listOf("Dana", "Lee")
        assertEquals("Dana", clean.library.selfName(id, "Family", people))
        first.library.setSelfName(id, null)
        p.syncReaderNames(user) { true }
        q.syncReaderNames(user) { true }
        assertNull(clean.library.selfName(id, "Family", people))
    }

    @Test fun settingsTravelWithoutSecretsOrDeviceGrants() = runBlocking {
        val first = device()
        first.storage.preferences("chat.import").edit().putString("zone", "Asia/Jerusalem").commit()
        val local = Settings(UserPreferences(theme = AppTheme.DARK, appLockEnabled = true,
            storageChatId = 123L, backupFolders = setOf("private-folder"), downloadDirectory = "/private/folder"))
        PortableSettings(first.storage, local).sync(user) { true }
        val sent = checkNotNull(user.settings())
        for (name in listOf("appLock", "storageChatId", "private-folder", "/private", "apiHash")) assertFalse(name in sent)
        val clean = device()
        val settings = Settings(UserPreferences(blockScreenCapture = true))
        val portable = PortableSettings(clean.storage, settings)
        portable.sync(user) { true }
        assertEquals(AppTheme.DARK, settings.preferences.value.theme)
        assertTrue(settings.preferences.value.blockScreenCapture)
        assertFalse(settings.preferences.value.appLockEnabled)
        assertEquals("Asia/Jerusalem", clean.storage.preferences("chat.import").getString("zone", null))
        val another = Store("uid2")
        portable.sync(another) { true }
        assertFalse(checkNotNull(another.settings()).contains("Asia/Jerusalem"))
        assertEquals(AppTheme.SYSTEM, settings.preferences.value.theme)
        portable.sync(user) { true }
        assertEquals(AppTheme.DARK, settings.preferences.value.theme)
        assertFalse(user.saveSettings(null, "stale"))
        assertEquals(sent, user.settings())
    }

    private class Settings(initial: UserPreferences) : SettingsRepository {
        override val preferences = MutableStateFlow(initial)
        override suspend fun update(transform: (UserPreferences) -> UserPreferences) { preferences.value = transform(preferences.value) }
        override suspend fun getTelegramCredentials(): TelegramCredentials? = error("secrets")
        override suspend fun setTelegramCredentials(credentials: TelegramCredentials) = error("secrets")
        override suspend fun hasStoredTelegramCredentials(): Boolean = error("secrets")
        override suspend fun clearTelegramCredentials() = error("secrets")
    }

    internal class Store(uid: String = "uid1") : GoogleStore {
        override val owner = ownerKey(uid)
        override val email = "fake@example.invalid"
        var ok = true
        var afterPart: () -> Unit = {}
        var writes = 0
        val parts = mutableMapOf<Pair<String, Int>, ByteArray>()
        val heads = mutableMapOf<String, Header>()
        private val generations = mutableMapOf<String, Long>()
        private var hint: TelegramHint? = null
        private var settings: String? = null
        override fun active() = ok
        override suspend fun previousTelegram() = hint
        override suspend fun bindTelegram(hint: TelegramHint) { check(this.hint?.scope == null || this.hint?.scope == hint.scope); this.hint = hint }
        private val names = mutableMapOf<String, String>()
        override suspend fun readerNames() = names.toMap()
        override suspend fun saveName(id: String, previous: String?, value: String): Boolean {
            if (names[id] != previous) return false
            names[id] = value
            return true
        }
        override suspend fun settings() = settings
        override suspend fun saveSettings(previous: String?, json: String): Boolean {
            if (previous != settings) return false
            settings = json
            return true
        }
        override suspend fun list() = heads.toMap()
        override suspend fun header(key: String) = heads[key]
        override suspend fun putPart(key: String, number: Int, content: ByteArray) {
            check(parts.getOrPut(key to number) { content.copyOf() }.contentEquals(content))
            afterPart()
        }
        override suspend fun part(key: String, number: Int) = parts.getValue(key to number).copyOf()
        override suspend fun publish(key: String, header: Header, generation: Generation?) {
            if (generation != null) {
                check((generations[generation.id] ?: 0L) + 1 == generation.number)
                generations[generation.id] = generation.number
            }
            check(heads.put(key, header) == null)
            writes++
        }
    }
}
