package w2t.drive

import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Actual generated TDLib request types, without constructing the native client. */
class TdCloudWireTest {
    @get:Rule val temp = TemporaryFolder()
    private val marker = "#w2t-v2:" + "a".repeat(32) + ":" + "b".repeat(64)
    private val drive = CloudDrive(20, -90, marker)

    private inner class Device : TdSession {
        override val updates = MutableSharedFlow<TdApi.Object>(extraBufferCapacity = 10)
        var chats = longArrayOf(-90)
        var user = 20L
        var ownerId = 20L
        var members = 1
        var title = "W2T"
        val titles = mutableMapOf<Long, String>()
        var requestedTitle: String? = null
        var description = marker
        var lookupError = 0
        var createAccepted = false
        var delayedInfo = false
        var repeatCursor = false
        var deletes = 0
        var creates = 0
        var sends = 0
        var public = false
        var reject = false
        var downloadBytes = "abc"
        var downloads = 0
        val creator = TdApi.ChatMemberStatusCreator("", false, true)
        fun chat(id: Long) = TdApi.Chat().also {
            it.id = id
            it.title = titles[id] ?: title
            it.type = TdApi.ChatTypeSupergroup(90, true)
        }
        fun message(id: Long) = TdApi.Message().also {
            it.chatId = -90
            it.id = id
            it.isChannelPost = true
            val file = TdApi.File(11, 3, 3, TdApi.LocalFile(), TdApi.RemoteFile("server","unique",false,true,3))
            it.content = TdApi.MessageDocument(TdApi.Document("object.bin", "application/octet-stream", null, null, file),
                TdApi.FormattedText("W2T2:abc", emptyArray()))
        }

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : TdApi.Object> request(request: TdApi.Function<T>): T {
            val call: TdApi.Object = request
            return when (call) {
                is TdApi.GetMe -> TdApi.User().also { it.id = user; it.type = TdApi.UserTypeRegular() }
                is TdApi.SearchChatsOnServer, is TdApi.SearchChats -> {
                    if (lookupError != 0) throw TelegramException(lookupError, "lookup")
                    TdApi.Chats(chats.size, chats)
                }
                is TdApi.GetChat -> chat(call.chatId)
                is TdApi.GetSupergroup -> TdApi.Supergroup().also {
                    it.id = 90
                    it.status = creator
                    it.isChannel = true
                    if (public) it.usernames = TdApi.Usernames(arrayOf("public"), emptyArray(), "public")
                }
                is TdApi.GetSupergroupFullInfo -> TdApi.SupergroupFullInfo().also {
                    it.memberCount = members
                    it.administratorCount = 1
                    it.canGetMembers = true
                    it.description = if (delayedInfo) "" else description
                    delayedInfo = false
                }
                is TdApi.GetSupergroupMembers -> TdApi.ChatMembers(1,
                    arrayOf(TdApi.ChatMember(TdApi.MessageSenderUser(ownerId), 0, 0, creator)))
                is TdApi.CreateNewSupergroupChat -> {
                    creates++
                    requestedTitle = call.title
                    if (!createAccepted) throw TelegramException(408,"no response")
                    check(call.isChannel && !call.isForum && !call.forImport && call.description == marker)
                    chat(-90)
                }
                is TdApi.GetChatHistory -> if (call.fromMessageId == 0L) {
                    TdApi.Messages(1, arrayOf(message(100)))
                } else if (repeatCursor && call.fromMessageId == 100L) {
                    TdApi.Messages(2,arrayOf(message(100),message(99)))
                } else TdApi.Messages(0, emptyArray())
                is TdApi.GetMessage -> message(call.messageId)
                is TdApi.DeleteMessages -> {
                    check(call.chatId == drive.chatId && call.messageIds.contentEquals(longArrayOf(100)) && call.revoke)
                    deletes++
                    TdApi.Ok()
                }
                is TdApi.GetFileDownloadedPrefixSize ->
                    TdApi.FileDownloadedPrefixSize(downloadBytes.length.toLong() - call.offset)
                is TdApi.ReadFilePart ->
                    TdApi.Data(downloadBytes.toByteArray().copyOfRange(call.offset.toInt(), (call.offset + call.count).toInt()))
                is TdApi.DownloadFile -> {
                    downloads++
                    val payload = temp.newFile().apply { writeText(downloadBytes) }
                    val finished = TdApi.LocalFile().also {
                        it.path = payload.path
                        it.isDownloadingCompleted = true
                    }
                    TdApi.File(call.fileId, 3, 3, finished, TdApi.RemoteFile("server","unique",false,true,3))
                }
                is TdApi.SendMessage -> {
                    sends++
                    val m = message(100)
                    if (reject) {
                        val error = TdApi.Error(429, "retry after 21")
                        m.sendingState = TdApi.MessageSendingStateFailed().also { it.error = error; it.retryAfter = 21.7 }
                        updates.emit(TdApi.UpdateMessageSendFailed(m, 7, error))
                    } else {
                        updates.emit(TdApi.UpdateMessageSendSucceeded(m, 7))
                    }
                    message(7).also { it.sendingState = TdApi.MessageSendingStatePending() }
                }
                else -> error("Unexpected call ${request.javaClass.simpleName}")
            } as T
        }
    }

    @Test fun incompleteSearchAndAmbiguityNeverCreate() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        td.lookupError = 500
        assertTrue(runCatching { wire.create(20, marker) }.exceptionOrNull() is TelegramException)
        td.lookupError = 403
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        td.lookupError = 0
        td.chats = longArrayOf(-90, -91)
        assertEquals(Discovery.Ambiguous, wire.discover(20))
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        assertEquals(0, td.creates)
    }

    @Test fun privateOwnershipAndSessionAreRevalidated() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Found(drive), wire.discover(20))
        td.description = "#teledrive-storage"
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        td.description = marker
        td.public = true
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        td.public = false
        td.ownerId = 101
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        td.ownerId = 20
        td.members = 2
        assertTrue(runCatching { wire.verify(drive) }.isFailure)
        td.members = 1
        td.user = 21
        assertTrue(runCatching { wire.verify(drive) }.isFailure)
        assertEquals(0, td.creates + td.sends)
    }

    @Test fun newChannelUsesReceiptUntilSearchAndMembershipCatchUp() = runBlocking {
        val td = Device().apply {
            chats = longArrayOf()
            createAccepted = true
            delayedInfo = true
            repeatCursor = true
        }
        val wire = TdCloudWire(td)
        assertEquals(drive,wire.create(20,marker))
        assertEquals(1,td.creates)
        assertEquals(listOf(100L,99L),wire.documents(drive).map { it.messageId })
    }

    @Test fun deletionRequiresTheOriginalPrivateChannelAndExactDocument() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val row = wire.documents(drive).single()
        assertTrue(runCatching { wire.remove(drive,row.copy(caption="W2T2-anchor")) }.isFailure)
        assertTrue(runCatching { wire.remove(drive,row.copy(uniqueFileId="wrong")) }.isFailure)
        td.members = 2
        assertTrue(runCatching { wire.remove(drive,row) }.isFailure)
        assertEquals(0,td.deletes)
        td.members = 1
        wire.remove(drive,row)
        assertEquals(1,td.deletes)
    }

    @Test fun unknownCreationCannotBeReissued() = runBlocking {
        val td = Device()
        td.chats = longArrayOf()
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Missing, wire.discover(20))
        repeat(2) { assertTrue(runCatching { wire.create(20, marker) }.isFailure) }
        assertEquals(1, td.creates)
    }

    @Test fun earlyAcknowledgementAndAsyncWaitAreNotRetried() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val file = temp.newFile().apply { writeText("abc") }
        val pending = mutableListOf<Long>()
        suspend fun submit() = withTimeout(3000L) {
            wire.send(drive, file, "W2T2:abc", { pending += it }, { _, _ -> })
        }
        assertEquals(100L, submit().messageId)
        td.reject = true
        val error = runCatching { submit() }.exceptionOrNull() as TelegramException
        assertEquals(22, error.retryAfterSeconds)
        assertEquals(listOf(7L, 7L), pending)
        assertEquals(2, td.sends)
    }

    @Test fun historyAndDownloadValidateIdentityAndRejectPartialBytes() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val remote = wire.documents(drive).single()
        val target = java.io.File(temp.root, "output")
        suspend fun fetch(row: com.drdisagree.teledrive.core.telegram.RemoteDocument) =
            wire.download(drive, row, target) { _, _ -> }
        assertTrue(runCatching { fetch(remote.copy(chatId = -91)) }.isFailure)
        assertTrue(runCatching { fetch(remote.copy(uniqueFileId = "other")) }.isFailure)
        assertEquals(0, td.downloads)
        td.downloadBytes = "ab"
        assertTrue(runCatching { fetch(remote) }.isFailure)
        assertFalse(target.exists())
        td.downloadBytes = "abc"
        fetch(remote)
        assertEquals("abc", target.readText())
        assertTrue(runCatching { fetch(remote) }.isFailure)
        assertEquals(2, td.downloads)
    }

    @Test fun nameIsolationAndCaseCollision() = runBlocking {
        val td = Device()
        td.chats = longArrayOf(-90, -91, -92)
        td.titles[-91] = "W2T · Photos"
        td.titles[-92] = "W2T · Photos_2"
        val default = TdCloudWire(td)
        val photos = TdCloudWire(td, "photos")
        assertEquals(Discovery.Found(drive), default.discover(20))
        assertEquals(Discovery.Found(drive.copy(chatId = -91)), photos.discover(20))
        assertTrue(runCatching { photos.verify(drive) }.isFailure)
        assertTrue(runCatching { default.verify(drive.copy(chatId = -91)) }.isFailure)
        td.titles[-92] = "W2T · PHOTOS"
        assertEquals(Discovery.Ambiguous, photos.discover(20))
        assertTrue(runCatching { photos.create(20, marker) }.isFailure)
        assertEquals(0, td.creates)
        assertEquals(Discovery.Found(drive), default.discover(20))
    }

    @Test fun explicitCreationOnlyTargetsSelectedName() = runBlocking {
        val td = Device()
        for (invalid in listOf(" ", ".", "../x", "-a", "a ", "abc/def", "a:b", "א", "a".repeat(33))) {
            assertTrue(runCatching { TdCloudWire(td, invalid) }.isFailure)
        }
        assertFalse(TdCloudWire.validName(""))
        assertEquals("", TdCloudWire.scopeName(""))
        assertEquals("files-2", TdCloudWire.scopeName("Files-2"))
        val files = TdCloudWire(td, "Files-2")
        assertEquals(Discovery.Missing, files.discover(20))
        assertTrue(runCatching { files.create(20, marker) }.isFailure)
        assertEquals("W2T · Files-2", td.requestedTitle)
        assertEquals(1, td.creates)
    }

    @Test fun rangeChecksIdentityLimitsOverflowAndCompletion() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val row = wire.documents(drive).single()
        for ((offset, size) in listOf(-1L to 1, 0L to 0, 2L to 2, Long.MAX_VALUE to 1)) {
            assertTrue(runCatching { wire.range(drive, row, offset, size) }.isFailure)
        }
        assertTrue(runCatching { wire.range(drive, row.copy(sizeBytes = Long.MAX_VALUE), 0, 2097153) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { wire.range(drive, row.copy(uniqueFileId = "other"), 0, 1) }.isFailure)
        assertEquals(0, td.downloads)
        assertArrayEquals("bc".toByteArray(), wire.range(drive, row, 1, 2))
        td.downloadBytes = "ab"
        assertTrue(runCatching { wire.range(drive, row, 1, 2) }.isFailure)
    }
}
