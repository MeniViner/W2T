package w2t.drive

import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import w2t.archive.receipt
import w2t.cloud.AccountWrites
import w2t.cloud.fullHash

/** Actual generated TDLib request types, without constructing the native client. */
class TdCloudWireTest {
    @get:Rule val temp = TemporaryFolder()
    private val marker = "#w2t-v2:" + "a".repeat(32) + ":" + "b".repeat(64)
    private val drive = CloudDrive(20, -90, marker)

    private inner class Device : TdSession {
        override val updates = MutableSharedFlow<TdApi.Object>(extraBufferCapacity = 10)
        var chats = longArrayOf(-90)
        var main = longArrayOf()
        var archive = longArrayOf()
        var mainLoads = 0
        var archiveLoads = 0
        var loadsBeforeReady = 0
        var archiveCount: Int? = null
        var archiveError = 0
        var missingHistory = false
        var switchDuringRoster = false
        val invalidMarkers = mutableSetOf<Long>()
        val details = mutableListOf<Long>()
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
        var cached: java.io.File? = null
        var latest: TdApi.File? = null
        var partial = false
        var returned: java.io.File? = null
        var upload: java.io.File? = null
        var corruptOnRequest = -1
        var lookups = 0
        var cold = false
        var completed: TdApi.File? = null
        var thumb: TdApi.Thumbnail? = null
        var pages = 0
        var stalledHistory = false
        val downloadedIds = mutableListOf<Int>()
        var large = false
        val videoSize = 70L * 1024 * 1024
        val ranges = mutableListOf<Pair<Long, Long>>()
        var stalled = false
        var inherited = false
        var cancelled = 0
        val started = CompletableDeferred<Unit>()
        val creator = TdApi.ChatMemberStatusCreator("", false, true)
        fun chat(id: Long) = TdApi.Chat().also {
            it.id = id
            it.title = titles[id] ?: title
            it.type = TdApi.ChatTypeSupergroup(-id, true)
        }
        fun message(id: Long) = TdApi.Message().also {
            it.chatId = -90
            it.id = id
            it.isChannelPost = true
            val length = if (large) videoSize else 3L
            val local = TdApi.LocalFile().also {
                it.isDownloadingActive = inherited
                it.isDownloadingCompleted = cached != null && !partial
                if (partial) it.downloadedSize = 1
                it.path = cached?.path.orEmpty()
            }
            val file = TdApi.File(11, length, length, local, TdApi.RemoteFile("server","unique",false,true,length))
            it.content = TdApi.MessageDocument(TdApi.Document("object.bin", "application/octet-stream", null, thumb, file),
                TdApi.FormattedText("W2T2:abc", emptyArray()))
        }

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : TdApi.Object> request(request: TdApi.Function<T>): T {
            val call: TdApi.Object = request
            return when (call) {
                is TdApi.GetMe -> TdApi.User().also { it.id = user; it.type = TdApi.UserTypeRegular() }
                is TdApi.LoadChats -> {
                    val loads = when (call.chatList) {
                        is TdApi.ChatListMain -> ++mainLoads
                        is TdApi.ChatListArchive -> {
                            if (archiveError != 0) throw TelegramException(archiveError, "archive error")
                            ++archiveLoads
                        }
                        else -> error("Unexpected chat list")
                    }
                    check(loads <= 200) { "Unbounded chat list load" }
                    if (loads > loadsBeforeReady) throw TelegramException(404, "list complete")
                    TdApi.Ok()
                }
                is TdApi.GetChats -> {
                    val archived = call.chatList is TdApi.ChatListArchive
                    val loads = if (archived) archiveLoads else mainLoads
                    if (loads <= loadsBeforeReady) TdApi.Chats(0, longArrayOf())
                    else if (archived) TdApi.Chats(archiveCount ?: archive.size, archive)
                    else TdApi.Chats(main.size, main)
                }
                is TdApi.SearchChatsOnServer, is TdApi.SearchChats -> {
                    if (lookupError != 0) throw TelegramException(lookupError, "lookup")
                    TdApi.Chats(chats.size, chats)
                }
                is TdApi.GetChat -> chat(call.chatId)
                is TdApi.GetSupergroup -> TdApi.Supergroup().also {
                    it.id = call.supergroupId
                    it.status = creator
                    it.isChannel = true
                    if (public) it.usernames = TdApi.Usernames(arrayOf("public"), emptyArray(), "public")
                }
                is TdApi.GetSupergroupFullInfo -> TdApi.SupergroupFullInfo().also {
                    it.memberCount = members
                    it.administratorCount = 1
                    it.canGetMembers = true
                    details += call.supergroupId
                    it.description = if (delayedInfo || call.supergroupId in invalidMarkers) "" else description
                    delayedInfo = false
                }
                is TdApi.GetSupergroupMembers -> {
                    if (switchDuringRoster) user++
                    TdApi.ChatMembers(1, arrayOf(TdApi.ChatMember(TdApi.MessageSenderUser(ownerId), 0, 0, creator)))
                }
                is TdApi.CreateNewSupergroupChat -> {
                    creates++
                    requestedTitle = call.title
                    if (!createAccepted) throw TelegramException(408,"no response")
                    check(call.isChannel && !call.isForum && !call.forImport && call.description == marker)
                    chat(-90)
                }
                is TdApi.GetChatHistory -> if (missingHistory) TdApi.Messages(1, emptyArray())
                else if (call.fromMessageId == 0L) {
                    pages++
                    TdApi.Messages(1, arrayOf(message(100)))
                } else if (stalledHistory) TdApi.Messages(1, arrayOf(message(call.fromMessageId)))
                else if (repeatCursor && call.fromMessageId == 100L) {
                    pages++
                    TdApi.Messages(2,arrayOf(message(100),message(99)))
                } else TdApi.Messages(0, emptyArray())
                is TdApi.GetMessage -> message(if (++lookups == corruptOnRequest) call.messageId + 1 else call.messageId)
                is TdApi.DeleteMessages -> {
                    check(call.chatId == drive.chatId && call.messageIds.contentEquals(longArrayOf(100)) && call.revoke)
                    deletes++
                    TdApi.Ok()
                }
                is TdApi.GetFileDownloadedPrefixSize ->
                    TdApi.FileDownloadedPrefixSize(if (large) ranges.lastOrNull { it.first == call.offset }?.second ?: 0L
                        else if (downloads == 0) 0L else downloadBytes.length.toLong() - call.offset)
                is TdApi.ReadFilePart -> if (large) {
                    TdApi.Data(ByteArray(call.count.toInt()) { (it + call.offset).toByte() })
                } else TdApi.Data(downloadBytes.toByteArray().copyOfRange(call.offset.toInt(), (call.offset + call.count).toInt()))
                is TdApi.CancelDownloadFile -> {
                    cancelled++
                    TdApi.Ok()
                }
                // A scripted completion belongs only to the immediately preceding cold request.
                is TdApi.GetFile -> completed?.also { completed = null } ?: latest ?:
                    (message(100).content as TdApi.MessageDocument).document.document
                is TdApi.DownloadFile -> {
                    if (stalled) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                    ranges += call.offset to call.limit
                    downloads++
                    downloadedIds += call.fileId
                    val payload = returned ?: temp.newFile().apply { writeText(downloadBytes) }
                    val finished = TdApi.LocalFile().also {
                        it.path = payload.path
                        it.canBeDeleted = returned == null
                        it.isDownloadingCompleted = true
                    }
                    val unique = if (call.fileId == thumb?.file?.id) "tiny" else "unique"
                    val done = TdApi.File(call.fileId, 3, 3, finished, TdApi.RemoteFile("server", unique, false, true, 3))
                    if (!cold) done else {
                        completed = done
                        TdApi.File(call.fileId, 3, 3, TdApi.LocalFile().apply { isDownloadingActive = true }, done.remote)
                    }
                }
                is TdApi.SendMessage -> {
                    val payload = call.inputMessageContent as TdApi.InputMessageDocument
                    upload = java.io.File((payload.document as TdApi.InputFileLocal).path)
                    check(upload!!.readText() == "abc")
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

    /** Only TDLib's request boundary is scripted. Use the real write journal, generated
     * messages, channel validation, upload aliases and independent download path. */
    @Test fun familyRestartsAfterThirdAcceptedSendAndProvesOnlyMissingObject() = runBlocking {
        val td = Device().apply { chats = longArrayOf() }
        val rows = linkedMapOf<Long, TdApi.Message>()
        val server = mutableMapOf<Int, ByteArray>()
        var pending: TdApi.File? = null
        var damaged = false
        var cold = false
        val reads = mutableListOf<Int>()
        val original = listOf("one", "two", "end").map { body -> temp.newFile().apply { writeText(body) } }
        val digests = original.map(::fullHash)
        val scripted = object : TdSession by td {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T : TdApi.Object> request(request: TdApi.Function<T>): T {
                val call: TdApi.Object = request
                return when (call) {
                    is TdApi.CreateNewSupergroupChat -> {
                        td.creates++
                        td.chats = longArrayOf(-90)
                        td.description = call.description
                        td.chat(-90)
                    }
                    is TdApi.GetChatHistory -> {
                        val page = rows.values.reversed().filter { call.fromMessageId == 0L || it.id < call.fromMessageId }
                        TdApi.Messages(page.size, page.toTypedArray())
                    }
                    is TdApi.SendMessage -> {
                        val input = call.inputMessageContent as TdApi.InputMessageDocument
                        val source = File((input.document as TdApi.InputFileLocal).path)
                        val id = ++td.sends
                        val size = source.length()
                        server[id] = source.readBytes()
                        val message = td.message(id.toLong())
                        val content = message.content as TdApi.MessageDocument
                        content.caption = input.caption
                        content.document.document = TdApi.File(id, size, size, TdApi.LocalFile().apply {
                            path = if (id == 4) original.last().path else source.path
                            isDownloadingCompleted = true
                        }, TdApi.RemoteFile("ref-$id", "file-$id", false, true, size))
                        rows[message.id] = message
                        if (id == 4) throw TelegramException(408, "Accepted but reply lost")
                        message
                    }
                    is TdApi.GetMessage -> rows.getValue(call.messageId)
                    is TdApi.GetFile -> pending?.also { pending = null } ?: run {
                        val doc = rows.getValue(call.fileId.toLong()).content as TdApi.MessageDocument
                        val file = doc.document.document
                        if (file.id == 4 && !cold) file
                        else TdApi.File(file.id, file.size, file.size, TdApi.LocalFile(), file.remote)
                    }
                    is TdApi.DownloadFile -> {
                        reads += call.fileId
                        val doc = rows.getValue(call.fileId.toLong()).content as TdApi.MessageDocument
                        val file = doc.document.document
                        val payload = temp.newFile().apply {
                            writeBytes(if (damaged) "bad".toByteArray() else server.getValue(file.id))
                        }
                        pending = TdApi.File(file.id, file.size, file.size, TdApi.LocalFile().apply {
                            path = payload.path
                            canBeDeleted = true
                            isDownloadingCompleted = true
                        }, file.remote)
                        TdApi.File(file.id, file.size, file.size, TdApi.LocalFile().apply {
                            isDownloadingActive = true
                        }, file.remote)
                    }
                    else -> td.request(request)
                } as T
            }
        }
        val dir = temp.newFolder()
        val clock = AtomicLong(1000L)
        suspend fun open(create: Boolean = false) = AccountWrites(20, TdCloudWire(scripted), dir,
            ByteArray(32), { true }, clock::incrementAndGet, gapMillis = 1).open(charArrayOf(), create)
        val prior = open(true).use { archive ->
            val receipts = digests.take(2).mapIndexed { i, digest ->
                archive.syncMedia(original[i], digest)
                archive.checkMedia(digest)
                checkNotNull(archive.mediaObject(digest)).receipt()
            }
            val lost = runCatching { archive.syncMedia(original.last(), digests.last()) }.exceptionOrNull()
            assertEquals(408, (lost as TelegramException).code)
            receipts
        }
        open().use { archive ->
            val digest = digests.last()
            assertEquals(prior, digests.take(2).map { checkNotNull(archive.mediaObject(it)).receipt() })
            assertTrue(runCatching { archive.checkMedia(digest) }.exceptionOrNull() is ReadbackUnavailable)
            assertEquals(listOf(2, 3), reads)
            cold = true
            damaged = true
            assertTrue(runCatching { archive.checkMedia(digest) }.exceptionOrNull() is IllegalStateException)
            damaged = false
            archive.checkMedia(digest)
            assertEquals(listOf(2, 3, 4, 4), reads)
            assertEquals(digests.toSet(), archive.inventory().map { it.file.sha256 }.toSet())
            assertEquals(4, td.sends) // One seal, three distinct objects.
            assertEquals(1, td.creates)
            assertEquals(0, td.deletes + td.cancelled)
            assertEquals(digests, original.map(::fullHash))
        }
    }

    @Test fun successfullyLoadedPageMissingFromCacheCannotAuthorizeCreation() = runBlocking {
        val td = Device().apply { chats = longArrayOf(); loadsBeforeReady = 1; main = longArrayOf(-91); titles[-91] = "Other" }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        // Repeated discovery gets an immediate 404 now. The earlier loaded page
        // still has to become visible before this wire can authorize anything.
        assertTrue(runCatching { wire.verifiedAlternatives(20) }.isFailure)
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        td.archive = longArrayOf(drive.chatId)
        assertEquals(Discovery.Found(drive), wire.discover(20))
        assertEquals(0, td.creates)
    }

    @Test fun staleMessageCacheNeedsFreshFileStateAndAnObservedColdRead() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val row = wire.documents(drive).single()
        val target = temp.root.resolve("verified")
        val source = temp.newFile().apply { writeText("abc") }
        suspend fun read() = wire.independentDownload(drive, row, target) { _, _ -> }
        td.cached = source
        td.cold = true
        for (partial in listOf(true, false)) {
            td.partial = partial
            assertTrue(runCatching { read() }.exceptionOrNull() is ReadbackUnavailable)
            assertFalse(target.exists())
        }
        val current = TdApi.File(11, 3, 3, TdApi.LocalFile(), TdApi.RemoteFile("server", "other", false, true, 3))
        td.latest = current
        assertTrue(runCatching { read() }.isFailure)
        current.remote.uniqueId = "unique"
        current.local.isDownloadingActive = true
        assertTrue(runCatching { read() }.exceptionOrNull() is ReadbackUnavailable)
        assertEquals(0, td.downloads + td.cancelled)
        current.local.isDownloadingActive = false
        read()
        assertEquals("abc", target.readText())
        assertEquals("abc", source.readText())
        assertEquals(1, td.downloads)
        assertEquals(0, td.sends + td.cancelled + td.deletes)
    }

    @Test fun coldSearchMissFindsChannelOnlyAfterArchivedListIsExhausted() = runBlocking {
        val td = Device().apply {
            chats = longArrayOf()
            main = longArrayOf(-91)
            titles[-91] = "Unrelated"
            archive = longArrayOf(drive.chatId)
            loadsBeforeReady = 3
        }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Found(drive), wire.discover(20))
        assertEquals(4, td.mainLoads)
        assertEquals(4, td.archiveLoads)
        assertEquals(listOf(90L), td.details)
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        assertEquals(0, td.creates + td.pages + td.lookups + td.sends)
    }

    @Test fun secondInstallationCannotCreateWhenChannelAppearsBetweenDiscoveryAndCreate() = runBlocking {
        val td = Device().apply { chats = longArrayOf() }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Missing, wire.discover(20))
        td.main = longArrayOf(drive.chatId)
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        assertEquals(0, td.creates)
        assertEquals(Discovery.Found(drive), wire.discover(20))
    }

    @Test fun duplicateChannelNamesBlockCreationAndAlternativesOnlyReturnVerifiedDistinctChannels() = runBlocking {
        val td = Device().apply {
            main = longArrayOf(-90)
            archive = longArrayOf(-91)
        }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Ambiguous, wire.discover(20))
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        assertEquals(listOf(drive, drive.copy(chatId = -91)), wire.verifiedAlternatives(20))
        td.invalidMarkers += 91L
        assertEquals(listOf(drive), wire.verifiedAlternatives(20))
        assertEquals(Discovery.Ambiguous, wire.discover(20))
        td.ownerId = 21
        assertTrue(wire.verifiedAlternatives(20).isEmpty())
        td.ownerId = 20
        td.public = true
        assertTrue(wire.verifiedAlternatives(20).isEmpty())
        assertEquals(0, td.creates + td.pages + td.lookups + td.sends)
    }

    @Test fun accountChangeWhileVerifyingAlternativesCannotReturnCandidates() = runBlocking {
        val td = Device().apply { switchDuringRoster = true }
        val wire = TdCloudWire(td)
        assertTrue(runCatching { wire.verifiedAlternatives(20) }.isFailure)
        assertEquals(0, td.creates + td.pages + td.lookups + td.sends)
    }

    @Test fun incompleteOrUnboundedListsDoNotAuthorizeDiscoveryOrCreation() = runBlocking {
        val td = Device().apply { chats = longArrayOf(); archiveCount = 1 }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        assertTrue(runCatching { wire.verifiedAlternatives(20) }.isFailure)
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        td.archiveCount = null
        td.archiveError = 403
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        td.archiveError = 0
        td.loadsBeforeReady = Int.MAX_VALUE
        assertEquals(Discovery.Inaccessible, wire.discover(20))
        assertTrue(td.mainLoads < 200)
        assertEquals(0, td.creates)
    }

    @Test fun missingHistoryDoesNotTurnAColdExistingChannelIntoAnEmptyNewArchive() = runBlocking {
        val td = Device().apply {
            chats = longArrayOf()
            main = longArrayOf(drive.chatId)
            missingHistory = true
        }
        val wire = TdCloudWire(td)
        assertEquals(Discovery.Found(drive), wire.discover(20))
        assertTrue(runCatching { wire.documents(drive) }.isFailure)
        assertTrue(runCatching { wire.create(20, marker) }.isFailure)
        assertEquals(0, td.creates + td.sends)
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

    @Test fun coldLargeDocumentRequestsOnlyRangesAndReusesDownloadedPrefix() = runBlocking {
        val td = Device().apply { large = true }
        val wire = TdCloudWire(td)
        val row = wire.documents(drive).single()
        val size = 1024 * 1024
        assertEquals(size, wire.range(drive, row, 0, size).size)
        assertEquals(listOf(0L to size.toLong()), td.ranges)
        assertEquals(size, wire.range(drive, row, 0, size).size)
        val seek = td.videoSize - size - 9
        val last = wire.range(drive, row, seek, size)
        assertEquals(seek.toByte(), last.first())
        assertEquals((seek + size - 1).toByte(), last.last())
        assertEquals(listOf(0L to size.toLong(), seek to size.toLong()), td.ranges)
    }

    @Test fun rangeCancellationLeavesExistingReadersAlone() = runBlocking {
        for (active in listOf(false, true)) {
            val td = Device().apply { large = true; stalled = true; inherited = active }
            val wire = TdCloudWire(td)
            val row = wire.documents(drive).single()
            val job = launch { wire.range(drive, row, 8, 4096) }
            withTimeout(3000) { td.started.await() }
            job.cancelAndJoin()
            assertEquals(if (active) 0 else 1, td.cancelled)
        }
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

    @Test fun rebindRenamedChannelOnlyAfterKnownIdentityAndMembershipChecks() = runBlocking {
        val td = Device().apply { title = "Family archive" }
        val wire = TdCloudWire(td)
        assertTrue(runCatching { wire.verify(drive) }.isFailure)
        assertEquals(Discovery.Inaccessible, wire.discoverKnown(drive.copy(marker = "wrong")))
        assertEquals(Discovery.Found(drive), wire.discoverKnown(drive))
        wire.verify(drive)
        td.members = 2
        assertEquals(Discovery.Inaccessible, wire.discoverKnown(drive))
        assertTrue(runCatching { wire.verify(drive) }.isFailure)
        assertEquals(0, td.creates)
    }

    @Test fun historyFrontierIsRequiredAndStallsFailClosed() = runBlocking {
        val td = Device().apply { repeatCursor = true }
        val wire = TdCloudWire(td)
        assertEquals(emptyList<Long>(), wire.documentsAfter(drive, 100)?.map { it.messageId })
        assertEquals(1, td.pages)
        assertEquals(listOf(100L), wire.documentsAfter(drive, 99)?.map { it.messageId })
        assertNull(wire.documentsAfter(drive, 98))
        td.stalledHistory = true
        assertTrue(runCatching { wire.documents(drive) }.isFailure)
    }

    @Test fun uploadAliasIsDisposableAndOriginalIsNeverUsedAsIndependentReadback() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val source = temp.newFile("original.bin").apply { writeText("abc") }
        val row = wire.sendPhotoDocument(drive, source, "W2T2:abc", {}, { _, _ -> })
        assertNotEquals(source, td.upload)
        assertFalse(td.upload!!.exists())
        assertEquals("abc", source.readText())
        val target = java.io.File(temp.root, "verify")
        suspend fun verify() = wire.independentDownload(drive, row, target) { _, _ -> }
        td.cached = source
        assertTrue(runCatching { verify() }.exceptionOrNull() is ReadbackUnavailable)
        assertEquals(0, td.downloads)
        td.cached = null
        td.returned = source
        assertTrue(runCatching { verify() }.exceptionOrNull() is ReadbackUnavailable)
        assertFalse(target.exists())
        td.returned = null
        assertTrue(runCatching { verify() }.exceptionOrNull() is ReadbackUnavailable)
        td.cold = true
        td.downloadBytes = "ab"
        assertTrue(runCatching { verify() }.isFailure)
        assertFalse(target.exists())
        td.downloadBytes = "abc"
        td.corruptOnRequest = td.lookups + 2
        assertTrue(runCatching { verify() }.isFailure)
        assertFalse(target.exists())
        td.corruptOnRequest = -1
        td.cached = td.upload
        val progress = mutableListOf<Pair<Long, Long>>()
        withContext(DownloadProgress { copied, total -> progress += copied to total }) { verify() }
        assertEquals(listOf(0L to 3L, 3L to 3L), progress)
        assertEquals("abc", target.readText())
        assertEquals("abc", source.readText())
        assertEquals(0, td.deletes)
    }

    @Test fun thumbnailsNeverRequestTheFullDocumentEvenWhenItsLocatorIsSubstituted() = runBlocking {
        val td = Device()
        val wire = TdCloudWire(td)
        val row = wire.documents(drive).single()
        assertNull(wire.thumbnail(drive, row))
        val file = TdApi.File(11, 3, 3, TdApi.LocalFile(), TdApi.RemoteFile("thumb","tiny",false,true,3))
        td.thumb = TdApi.Thumbnail(TdApi.ThumbnailFormatJpeg(), 240, 320, file)
        assertNull(wire.thumbnail(drive, row))
        file.id = 12
        file.size = 1_000_000
        assertNull(wire.thumbnail(drive, row))
        file.size = 3
        assertArrayEquals("abc".toByteArray(), wire.thumbnail(drive, row))
        assertEquals(listOf(12), td.downloadedIds)
        assertEquals(listOf(0L to 3L), td.ranges)
        td.user++
        assertTrue(runCatching { wire.thumbnail(drive, row) }.isFailure)
        assertEquals(1, td.downloads)
    }
}
