package w2t.drive

import com.drdisagree.teledrive.core.telegram.RemoteDocument
import com.drdisagree.teledrive.core.telegram.TdLibTelegramClient
import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import kotlin.math.ceil
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi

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

    /** Narrow the search by title before fetching any details. A collision blocks creation. */
    override suspend fun discover(account: Long): Discovery {
        owner(account)
        val candidates = linkedSetOf<Long>()
        try {
            val server = td.request(TdApi.SearchChatsOnServer(TITLE, LIMIT))
            val local = td.request(TdApi.SearchChats(TITLE, LIMIT))
            for (page in listOf(server, local)) {
                check(page.chatIds.size < LIMIT && page.totalCount <= page.chatIds.size) {
                    "Incomplete drive search"
                }
                candidates.addAll(page.chatIds.toList())
            }
            val matches = candidates.map { td.request(TdApi.GetChat(it)).also { chat -> check(chat.id == it) } }
                .filter { inScope(it.title) }
            val result = when {
                matches.isEmpty() -> Discovery.Missing
                matches.size > 1 -> Discovery.Ambiguous
                else -> candidate(account, matches.single())?.let(Discovery::Found) ?: Discovery.Inaccessible
            }
            owner(account)
            return result
        } catch (e: TelegramException) {
            if (e.code == 403 || e.code == 404) return Discovery.Inaccessible
            throw e
        }
    }

    private suspend fun candidate(account: Long, chat: TdApi.Chat): CloudDrive? {
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return null
        if (!type.isChannel || chat.id == 0L || chat.messageAutoDeleteTime != 0) return null
        if (scope.isEmpty()) {
            if (chat.title != TITLE) return null
        } else {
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
        check(candidate(drive.account, chat) == drive) { "Drive binding changed" }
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

    override suspend fun documents(drive: CloudDrive): List<RemoteDocument> {
        verify(drive)
        val rows = mutableListOf<RemoteDocument>()
        var cursor = 0L
        while (true) {
            val page = td.request(TdApi.GetChatHistory(drive.chatId, cursor, 0, LIMIT, false))
            if (page.messages.isEmpty()) break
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
                if (message.content is TdApi.MessageDocument) rows += message.document(drive)
            }
            if (before == cursor) break
        }
        owner(drive.account)
        return rows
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
    ): RemoteDocument = coroutineScope {
        require(file.isFile && file.length() > 0L && caption.length <= 1024 &&
            (caption.startsWith("W2T2-") || caption.startsWith("W2T2:")))
        verify(drive)
        val content = TdApi.InputMessageDocument(TdApi.InputFileLocal(file.absolutePath), null, true,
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

    private suspend fun verifiedFile(drive: CloudDrive, document: RemoteDocument): TdApi.File {
        require(document.chatId == drive.chatId && document.messageId > 0)
        verify(drive)
        val message = td.request(TdApi.GetMessage(drive.chatId, document.messageId))
        val current = message.document(drive)
        check(current.messageId == document.messageId && current.uniqueFileId == document.uniqueFileId &&
            current.sizeBytes == document.sizeBytes && current.caption == document.caption)
        return (message.content as TdApi.MessageDocument).document.document
    }

    override suspend fun remove(drive: CloudDrive, document: RemoteDocument) {
        require(document.caption.startsWith("W2T2:"))
        verifiedFile(drive,document)
        owner(drive.account)
        td.request(TdApi.DeleteMessages(drive.chatId,longArrayOf(document.messageId),true))
    }

    /** Exact ciphertext slice. Authentication of each decrypted chunk belongs to the vault. */
    override suspend fun range(
        drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int
    ): ByteArray {
        require(count in 1..2 * 1024 * 1024 && offset >= 0 && document.sizeBytes >= count &&
            offset <= document.sizeBytes - count)
        val file = verifiedFile(drive, document)
        val partial = td.request(TdApi.DownloadFile(file.id, 32, offset, count.toLong(), true))
        check(partial.id == file.id && partial.remote.uniqueId == document.uniqueFileId)
        check(td.request(TdApi.GetFileDownloadedPrefixSize(file.id, offset)).size >= count)
        val bytes = ByteArray(count)
        var cursor = 0
        while (cursor < count) {
            val n = minOf(512 * 1024, count - cursor)
            val data = td.request(TdApi.ReadFilePart(file.id, offset + cursor, n.toLong())).data
            check(data.size == n) { "Incomplete file range" }
            data.copyInto(bytes, cursor)
            cursor += n
        }
        owner(drive.account)
        return bytes
    }

    override suspend fun download(
        drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        require(!target.exists())
        val file = verifiedFile(drive, document)
        val current = document
        val finished = withTimeoutOrNull(UPLOAD_TIMEOUT) {
            var transfer = td.request(TdApi.DownloadFile(file.id, 16, 0, 0, false))
            while (!transfer.local.isDownloadingCompleted) {
                progress(transfer.local.downloadedSize, current.sizeBytes)
                delay(500)
                transfer = td.request(TdApi.GetFile(file.id))
            }
            transfer
        } ?: throw TelegramException(408, "Download incomplete")
        check(finished.id == file.id && finished.remote.uniqueId == current.uniqueFileId)
        val source = File(finished.local.path)
        check(source.isFile && source.length() == current.sizeBytes)
        check(target.createNewFile())
        try {
            val bytes = source.inputStream().use { input -> target.outputStream().use { out -> input.copyTo(out) } }
            check(bytes == current.sizeBytes)
            owner(drive.account)
            progress(bytes, bytes)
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
        private const val UPLOAD_TIMEOUT = 30L * 60 * 1000
    }
}
