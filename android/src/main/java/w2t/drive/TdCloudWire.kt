package w2t.drive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.TdLibTelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import java.nio.file.Files
import kotlin.math.ceil
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi

internal class ReadbackUnavailable : java.io.IOException("Independent readback unavailable")

/** Test seam directly below the production policy, with no native client in local tests. */
internal interface TdSession {
    val updates: SharedFlow<TdApi.Object>
    suspend fun <T : TdApi.Object> request(request: TdApi.Function<T>): T
}

private class Session(private val client: TdLibTelegramClient) : TdSession {
    // A wire must never follow a replacement authentication attempt, even for the same account.
    private val generation by lazy { client.driveGeneration() }
    override val updates get() = client.driveUpdates
    override suspend fun <T : TdApi.Object> request(request: TdApi.Function<T>) =
        client.driveRequest(generation, request)
}

/** No automatic retries, cleanup writes, channel adoption, or contact messages. */
internal class TdCloudWire(private val td: TdSession, name: String = "") : CloudWire {
    constructor(client: TdLibTelegramClient, name: String = "") : this(Session(client), name)

    private val scope = scopeName(name)
    private val title = if (scope.isEmpty()) TITLE else "$TITLE · $name"
    private fun inScope(value: String) = value.trim().equals(title, ignoreCase = true)

    private val createLock = Mutex()
    private var attempted = false
    private val format = Regex("#w2t-v[23]:[a-f0-9]{32}:[a-f0-9]{64}")

    override suspend fun account(): Long {
        val user = td.request(TdApi.GetMe())
        check(user.type is TdApi.UserTypeRegular && user.id > 0)
        return user.id
    }

    private suspend fun owner(expected: Long) {
        check(account() == expected) { "Telegram account changed" }
    }

    private class IncompleteListing : IllegalStateException("Incomplete drive discovery")

    // On a cold login both search calls can be empty even for a long-established channel.
    // Only LoadChats returning 404 means this list is exhausted. A short page isn't proof.
    private val awaitingSnapshot = java.util.concurrent.ConcurrentHashMap.newKeySet<Class<out TdApi.ChatList>>()

    private suspend fun loadList(list: TdApi.ChatList) {
        repeat(MAX_LOAD_CALLS) {
            try {
                td.request(TdApi.LoadChats(list, LIMIT))
                awaitingSnapshot.add(list.javaClass)
            } catch (e: TelegramException) {
                if (e.code == 404) return
                throw e
            }
        }
        throw IncompleteListing()
    }

    private suspend fun matchingChats(account: Long): List<TdApi.Chat> {
        owner(account)
        val lists = listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())
        for (list in lists) loadList(list)
        val ids = linkedSetOf<Long>()
        fun include(page: TdApi.Chats, limit: Int) {
            val rows = page.chatIds ?: throw IncompleteListing()
            if (rows.size >= limit || page.totalCount != rows.size || 0L in rows ||
                rows.toSet().size != rows.size) throw IncompleteListing()
            ids.addAll(rows.toList())
        }
        for (list in lists) {
            val page = td.request(TdApi.GetChats(list, LIST_LIMIT))
            include(page, LIST_LIMIT)
            // A successful load followed by an empty local view is inconsistent. Never
            // authorize creation from it, even when neither search has caught up yet.
            if (page.chatIds.isNotEmpty()) awaitingSnapshot.remove(list.javaClass)
            else if (list.javaClass in awaitingSnapshot) throw IncompleteListing()
        }
        include(td.request(TdApi.SearchChatsOnServer(TITLE, LIMIT)), LIMIT)
        include(td.request(TdApi.SearchChats(TITLE, LIMIT)), LIMIT)
        // GetChat reads TDLib's local metadata. Never request message history for discovery.
        val matches = mutableListOf<TdApi.Chat>()
        for (id in ids) {
            val chat = td.request(TdApi.GetChat(id))
            if (chat.id != id || chat.title == null) throw IncompleteListing()
            if (inScope(chat.title)) matches += chat
        }
        owner(account)
        return matches
    }

    /** Read-only candidates for an explicit recovery decision. Never change the active binding. */
    suspend fun verifiedAlternatives(account: Long): List<CloudDrive> {
        val verified = matchingChats(account).mapNotNull { candidate(account, it) }
        owner(account)
        return verified
    }

    override suspend fun discover(account: Long): Discovery {
        return try {
            val matches = matchingChats(account)
            val result = when {
                matches.isEmpty() -> Discovery.Missing
                matches.size > 1 -> Discovery.Ambiguous
                else -> candidate(account, matches.single())?.let(Discovery::Found) ?: Discovery.Inaccessible
            }
            owner(account)
            result
        } catch (_: IncompleteListing) {
            Discovery.Inaccessible
        } catch (e: TelegramException) {
            if (e.code == 403 || e.code == 404) Discovery.Inaccessible else throw e
        }
    }

    @Volatile private var known: CloudDrive? = null

    /** A durable channel ID and authenticated marker survive a user rename. Never adopt by title here. */
    override suspend fun discoverKnown(drive: CloudDrive): Discovery {
        owner(drive.account)
        return try {
            val chat = td.request(TdApi.GetChat(drive.chatId))
            val result = candidate(drive.account, chat, knownId = true)
            owner(drive.account)
            if (result != drive) Discovery.Inaccessible else {
                known = drive
                Discovery.Found(drive)
            }
        } catch (e: TelegramException) {
            if (e.code == 403 || e.code == 404) Discovery.Inaccessible else throw e
        }
    }

    private suspend fun candidate(account: Long, chat: TdApi.Chat, knownId: Boolean = false): CloudDrive? {
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return null
        if (!type.isChannel || chat.id == 0L || chat.messageAutoDeleteTime != 0) return null
        if (!knownId && scope.isEmpty()) {
            if (chat.title != TITLE) return null
        } else if (!knownId) {
            val suffix = chat.title.removePrefix("$TITLE · ")
            if (suffix == chat.title || !validName(suffix) || scopeName(suffix) != scope) return null
        }
        val group = td.request(TdApi.GetSupergroup(type.supergroupId))
        if (group.id != type.supergroupId || !group.isChannel || group.hasLinkedChat ||
            group.hasLocation || group.hasDirectMessagesGroup || group.isDirectMessagesGroup ||
            (group.status as? TdApi.ChatMemberStatusCreator)?.isMember != true ||
            !group.usernames?.activeUsernames.isNullOrEmpty() || group.memberCount > 1) return null
        val info = td.request(TdApi.GetSupergroupFullInfo(group.id))
        if (!format.matches(info.description.orEmpty()) || info.memberCount != 1 ||
            info.administratorCount != 1 || info.linkedChatId != 0L || info.directMessagesChatId != 0L ||
            info.location != null || !info.canGetMembers || info.hasHiddenMembers) return null
        val roster = td.request(TdApi.GetSupergroupMembers(group.id, TdApi.SupergroupMembersFilterRecent(), 0, 2))
        val member = roster.members.singleOrNull() ?: return null
        if (roster.totalCount != 1 || (member.memberId as? TdApi.MessageSenderUser)?.userId != account ||
            (member.status as? TdApi.ChatMemberStatusCreator)?.isMember != true) return null
        return CloudDrive(account, chat.id, info.description)
    }

    override suspend fun verify(drive: CloudDrive) {
        owner(drive.account)
        val chat = td.request(TdApi.GetChat(drive.chatId))
        check(candidate(drive.account, chat, knownId = drive == known) == drive) { "Drive binding changed" }
        owner(drive.account)
    }

    // The scheduler durably records intent first. A timeout leaves this session read-only for creation.
    override suspend fun create(account: Long, marker: String): CloudDrive = createLock.withLock {
        require(format.matches(marker))
        check(!attempted && discover(account) == Discovery.Missing)
        attempted = true
        val chat = td.request(TdApi.CreateNewSupergroupChat(title, false, true, marker, null, 0, false))
        val created = CloudDrive(account, chat.id, marker)
        // Membership and full info may arrive after the create response. Never resend creation.
        for (attempt in 0..3) {
            owner(account)
            val current = td.request(TdApi.GetChat(chat.id))
            if (candidate(account,current) == created) return@withLock created
            if (attempt < 3) delay(500L shl attempt)
        }
        error("Channel not verified")
    }

    private fun TdApi.Message.document(drive: CloudDrive): RemoteDocument {
        check(chatId == drive.chatId && id > 0L && sendingState == null && isChannelPost && forwardInfo == null)
        val data = content as TdApi.MessageDocument
        val file = data.document.document
        val remote = file.remote
        check(remote.id.isNotEmpty() && remote.uniqueId.isNotEmpty() && file.size > 0L)
        return RemoteDocument(chatId, id, remote.id, remote.uniqueId, data.document.fileName,
            data.document.mimeType, file.size, data.caption.text, date)
    }

    override suspend fun documents(drive: CloudDrive): List<RemoteDocument> =
        checkNotNull(history(drive, null))

    override suspend fun documentsAfter(drive: CloudDrive, afterMessageId: Long): List<RemoteDocument>? {
        require(afterMessageId > 0)
        return history(drive, afterMessageId)
    }

    private suspend fun history(drive: CloudDrive, frontier: Long?): List<RemoteDocument>? {
        verify(drive)
        val rows = mutableListOf<RemoteDocument>()
        var cursor = 0L
        while (true) {
            val page = td.request(TdApi.GetChatHistory(drive.chatId, cursor, 0, LIMIT, false))
            if (page.messages.isEmpty()) {
                check(page.totalCount == 0) { "Incomplete history" }
                break
            }
            val before = cursor
            for ((index, message) in page.messages.withIndex()) {
                // Some TDLib versions repeat the cursor as the first row of a page.
                if (before != 0L && index == 0 && message.id == before && message.chatId == drive.chatId) continue
                check(message.chatId == drive.chatId && message.id > 0 && (cursor == 0L || message.id < cursor))
                cursor = message.id
                when (val state = message.sendingState) {
                    is TdApi.MessageSendingStateFailed -> throw failure(state.error, state)
                    null -> Unit
                    else -> error("Unresolved send in drive")
                }
                if (frontier != null && cursor <= frontier) {
                    owner(drive.account)
                    if (cursor != frontier || message.content !is TdApi.MessageDocument) return null
                    message.document(drive)
                    return rows
                }
                if (message.content is TdApi.MessageDocument) rows += message.document(drive)
            }
            check(before != cursor) { "History stalled" }
        }
        owner(drive.account)
        return if (frontier == null) rows else null
    }

    private fun failure(error: TdApi.Error, state: TdApi.MessageSendingStateFailed?): TelegramException {
        val wait = maxOf(TelegramException.from(error.code, error.message).retryAfterSeconds ?: 0,
            ceil(state?.retryAfter ?: 0.0).toInt())
        return if (wait > 0) TelegramException(429, "Server wait", wait)
        else TelegramException(error.code, "Document send failed")
    }

    override suspend fun send(
        drive: CloudDrive, file: File, caption: String,
        onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
    ): RemoteDocument = sendDocument(drive, file, caption, onPending, progress, null)

    override suspend fun sendPhotoDocument(
        drive: CloudDrive, file: File, caption: String,
        onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
    ): RemoteDocument = withContext(Dispatchers.IO) {
        // Keep the user's source and the durable prepared file out of TDLib's local-upload locator.
        // Only this private disposable alias is released. No DeleteFile or cache eviction is needed.
        val scratch = Files.createTempDirectory("w2t-send-").toFile()
        try {
            val alias = File(scratch, file.name)
            try {
                Files.createLink(alias.toPath(), file.toPath())
            } catch (_: java.io.IOException) {
                Files.copy(file.toPath(), alias.toPath())
            }
            val thumbnail = DocumentThumbnail.prepare(alias)?.let { preview ->
                val jpeg = File.createTempFile("cover-", ".jpg", scratch)
                jpeg.writeBytes(preview.jpeg)
                TdApi.InputThumbnail(TdApi.InputFileLocal(jpeg.absolutePath), preview.width, preview.height)
            }
            currentCoroutineContext().ensureActive()
            sendDocument(drive, alias, caption, onPending, progress, thumbnail)
        } finally {
            scratch.deleteRecursively()
        }
    }

    private suspend fun sendDocument(
        drive: CloudDrive, file: File, caption: String,
        onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit, thumbnail: TdApi.InputThumbnail?
    ): RemoteDocument = coroutineScope {
        require(file.isFile && file.length() > 0L && caption.length <= 1024 &&
            (caption.startsWith("W2T2-") || caption.startsWith("W2T2:")))
        verify(drive)
        val content = TdApi.InputMessageDocument(TdApi.InputFileLocal(file.absolutePath), thumbnail, true,
            TdApi.FormattedText(caption, emptyArray()))
        val options = TdApi.MessageSendOptions().apply { disableNotification = true }
        val pending = CompletableDeferred<TdApi.Message>()
        // Subscribe before SendMessage. TDLib can acknowledge before its original callback returns.
        val receipt = async(start = CoroutineStart.UNDISPATCHED) {
            td.updates.first { update ->
                val message = pending.await()
                when (update) {
                    is TdApi.UpdateMessageSendSucceeded ->
                        update.oldMessageId == message.id && update.message.chatId == drive.chatId
                    is TdApi.UpdateMessageSendFailed ->
                        update.oldMessageId == message.id && update.message.chatId == drive.chatId
                    is TdApi.UpdateFile -> {
                        val item = (message.content as? TdApi.MessageDocument)?.document?.document
                        if (item?.id == update.file.id) progress(update.file.remote.uploadedSize, file.length())
                        false
                    }
                    else -> false
                }
            }
        }
        try {
            val submitted = try {
                td.request(TdApi.SendMessage(drive.chatId, null, null, options, null, content))
            } catch (e: TelegramException) {
                if (e.isRateLimit) throw SubmissionRefused(e.retryAfterSeconds)
                throw e
            }
            check(submitted.chatId == drive.chatId)
            val sent = when (val state = submitted.sendingState) {
                is TdApi.MessageSendingStateFailed -> throw failure(state.error, state)
                is TdApi.MessageSendingStatePending -> {
                    onPending(submitted.id)
                    pending.complete(submitted)
                    when (val answer = withTimeoutOrNull(UPLOAD_TIMEOUT) { receipt.await() }) {
                        is TdApi.UpdateMessageSendSucceeded -> answer.message
                        is TdApi.UpdateMessageSendFailed ->
                            throw failure(answer.error, answer.message.sendingState as? TdApi.MessageSendingStateFailed)
                        else -> throw TelegramException(408, "Unknown document outcome")
                    }
                }
                null -> submitted
                else -> error("Unknown document outcome")
            }
            val remote = sent.document(drive)
            check(remote.caption == caption && remote.sizeBytes == file.length())
            owner(drive.account)
            progress(remote.sizeBytes, remote.sizeBytes)
            remote
        } finally {
            receipt.cancel()
        }
    }

    private suspend fun verifiedFile(drive: CloudDrive, document: RemoteDocument): TdApi.File =
        verifiedDocument(drive, document).document

    private suspend fun verifiedDocument(drive: CloudDrive, document: RemoteDocument): TdApi.Document {
        require(document.chatId == drive.chatId && document.messageId > 0)
        verify(drive)
        val message = td.request(TdApi.GetMessage(drive.chatId, document.messageId))
        val current = message.document(drive)
        check(current.messageId == document.messageId && current.uniqueFileId == document.uniqueFileId &&
            current.sizeBytes == document.sizeBytes && current.caption == document.caption)
        return (message.content as TdApi.MessageDocument).document
    }

    override suspend fun thumbnail(drive: CloudDrive, document: RemoteDocument): ByteArray? =
        transferLock(document).withLock {
            val current = verifiedDocument(drive, document)
            val thumb = current.thumbnail ?: return@withLock null
            val file = thumb.file
            if (thumb.format !is TdApi.ThumbnailFormatJpeg ||
                thumb.width !in 1..DocumentThumbnail.MAX_EDGE || thumb.height !in 1..DocumentThumbnail.MAX_EDGE ||
                file.id <= 0 || file.id == current.document.id || file.remote.uniqueId.isNullOrBlank() ||
                file.remote.uniqueId == document.uniqueFileId ||
                file.size !in 1L..DocumentThumbnail.MAX_BYTES.toLong()) return@withLock null
            val finished = requestFile(file) {
                td.request(TdApi.DownloadFile(file.id, 4, 0, file.size, true))
            }
            check(finished.id == file.id && finished.remote.uniqueId == file.remote.uniqueId &&
                finished.size == file.size && finished.local.isDownloadingCompleted)
            val data = td.request(TdApi.ReadFilePart(file.id, 0, file.size)).data
            check(data.size.toLong() == file.size)
            owner(drive.account)
            data
        }

    override suspend fun remove(drive: CloudDrive, document: RemoteDocument) {
        require(document.caption.startsWith("W2T2:"))
        verifiedFile(drive,document)
        owner(drive.account)
        td.request(TdApi.DeleteMessages(drive.chatId,longArrayOf(document.messageId),true))
    }

    // TDLib tracks one download position per file. A seek must not redirect a verification
    // download for the same document. Keep the lock set bounded across large histories.
    private val transferLocks = Array(64) { Mutex() }
    private fun transferLock(document: RemoteDocument) =
        transferLocks[document.uniqueFileId.hashCode() and (transferLocks.size - 1)]

    private suspend fun requestFile(file: TdApi.File, request: suspend () -> TdApi.File): TdApi.File {
        try {
            return request()
        } catch (e: CancellationException) {
            // Never cancel a transfer inherited from another TDLib reader.
            if (!file.local.isDownloadingActive) withContext(NonCancellable) {
                withTimeoutOrNull(1_000) { runCatching { td.request(TdApi.CancelDownloadFile(file.id, false)) } }
            }
            throw e
        }
    }

    /** Exact slice. Authentication of each decrypted chunk belongs to the vault. */
    override suspend fun range(
        drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int
    ): ByteArray = transferLock(document).withLock {
        require(count in 1..2 * 1024 * 1024 && offset >= 0 && document.sizeBytes >= count &&
            offset <= document.sizeBytes - count)
        val file = verifiedFile(drive, document)
        suspend fun buffered() = td.request(TdApi.GetFileDownloadedPrefixSize(file.id, offset)).size >= count
        if (!buffered()) {
            val partial = requestFile(file) {
                td.request(TdApi.DownloadFile(file.id, 32, offset, count.toLong(), true))
            }
            check(partial.id == file.id && partial.remote.uniqueId == document.uniqueFileId)
            check(buffered()) { "Incomplete file range" }
        }
        val bytes = ByteArray(count)
        var cursor = 0
        while (cursor < count) {
            currentCoroutineContext().ensureActive()
            val n = minOf(512 * 1024, count - cursor)
            val data = td.request(TdApi.ReadFilePart(file.id, offset + cursor, n.toLong())).data
            check(data.size == n) { "Incomplete file range" }
            data.copyInto(bytes, cursor)
            cursor += n
        }
        owner(drive.account)
        bytes
    }

    override suspend fun download(
        drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
    ) = transferLock(document).withLock {
        withContext(Dispatchers.IO) { downloadLocked(drive, document, target, progress) }
    }

    override suspend fun independentDownload(
        drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
    ) = transferLock(document).withLock {
        withContext(Dispatchers.IO) { downloadLocked(drive, document, target, progress, independent = true) }
    }

    private suspend fun downloadLocked(
        drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit,
        independent: Boolean = false
    ) {
        require(!target.exists())
        val messageFile = verifiedFile(drive, document)
        val current = document
        val observer = currentCoroutineContext()[DownloadProgress]
        // GetMessage may still describe the upload or a past partial cache. Re-resolve
        // metadata only. A live reader, cache hit or changed file cannot supply proof.
        fun TdApi.File.localFile() = local.path?.takeIf { it.isNotEmpty() }?.let(::File)
        val prior = messageFile.localFile()
        val file = if (independent) {
            if (messageFile.local.isDownloadingActive) throw ReadbackUnavailable()
            val latest = td.request(TdApi.GetFile(messageFile.id))
            val local = latest.local
            val path = latest.localFile()
            // A vanished upload alias may linger until the next DownloadFile.
            if (latest.id != messageFile.id || latest.remote.uniqueId != current.uniqueFileId ||
                latest.size != current.sizeBytes || local.isDownloadingActive || path?.exists() == true ||
                (path == null && (local.isDownloadingCompleted || local.downloadedSize != 0L ||
                    local.downloadedPrefixSize != 0L))) throw ReadbackUnavailable()
            latest
        } else messageFile
        val finished = withTimeoutOrNull(UPLOAD_TIMEOUT) {
            requestFile(file) {
                var transfer = td.request(TdApi.DownloadFile(file.id, 16, 0, 0, false))
                // A synchronous cache hit, including a different cached locator that only
                // became visible during DownloadFile, cannot establish a round trip.
                if (independent && (transfer.id != file.id || transfer.remote.uniqueId != current.uniqueFileId ||
                        transfer.local.isDownloadingCompleted ||
                        !transfer.local.isDownloadingActive || transfer.local.downloadedPrefixSize != 0L ||
                        transfer.local.downloadedSize != 0L)) throw ReadbackUnavailable()
                while (!transfer.local.isDownloadingCompleted) {
                    check(transfer.id == file.id && transfer.remote.uniqueId == current.uniqueFileId)
                    check(transfer.local.isDownloadingActive) { "Download stopped" }
                    progress(transfer.local.downloadedSize, current.sizeBytes)
                    observer?.update?.invoke(transfer.local.downloadedSize, current.sizeBytes)
                    delay(500)
                    transfer = td.request(TdApi.GetFile(file.id))
                }
                transfer
            }
        } ?: throw TelegramException(408, "Download incomplete")
        check(finished.id == file.id && finished.remote.uniqueId == current.uniqueFileId)
        val source = File(finished.local.path)
        if (independent) {
            val reused = listOfNotNull(prior, file.localFile()).any {
                it.canonicalFile == source.canonicalFile || it.exists() && Files.isSameFile(it.toPath(), source.toPath())
            }
            if (reused || finished.size != current.sizeBytes || !finished.remote.isUploadingCompleted ||
                !finished.local.canBeDeleted) throw ReadbackUnavailable()
        }
        check(source.isFile && source.length() == current.sizeBytes)
        check(target.createNewFile())
        try {
            val bytes = source.inputStream().use { input ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        out.write(buffer, 0, size)
                        copied += size
                    }
                    copied
                }
            }
            check(bytes == current.sizeBytes)
            if (independent) verifiedFile(drive, document)
            owner(drive.account)
            progress(bytes, bytes)
            observer?.update?.invoke(bytes, bytes)
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
    }

    companion object {
        private val suffix = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,31}")
        fun validName(name: String) = suffix.matches(name)
        fun scopeName(name: String): String {
            require(name.isEmpty() || validName(name))
            return name.lowercase(java.util.Locale.ROOT)
        }
        private const val TITLE = "W2T"
        private const val LIMIT = 100
        // One extra call for the 404 and one extra row to detect a truncated local snapshot.
        private const val MAX_LOAD_CALLS = 101
        private const val LIST_LIMIT = (MAX_LOAD_CALLS - 1) * LIMIT + 1
        private const val UPLOAD_TIMEOUT = 30L * 60 * 1000
    }
}
