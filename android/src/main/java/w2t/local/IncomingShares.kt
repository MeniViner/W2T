package w2t.local

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as tr
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.common.NotificationDestinations
import com.drdisagree.teledrive.core.files.PendingShare
import com.drdisagree.teledrive.presentation.AppUiState
import com.drdisagree.teledrive.presentation.SignedOutDrive
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first

private const val MAX_SHARED = 10_000
internal enum class ShareAction { CHOOSE, FILES, CHAT, NOTE, INVALID }

internal fun possibleTranscript(name: String?, mime: String?): Boolean {
    val extension = name?.substringAfterLast('.', "")?.lowercase()
    if (extension == "zip" || extension == "txt") return true
    if (!extension.isNullOrBlank() && extension !in listOf("bin", "dat")) return false
    return mime?.substringBefore(';')?.trim()?.lowercase() in
        setOf("text/plain", "application/zip", "application/x-zip-compressed")
}

internal fun shareAction(streams: Int, hasTranscript: Boolean, text: String?): ShareAction = when {
    streams !in 0..MAX_SHARED -> ShareAction.INVALID
    streams > 0 -> if (hasTranscript) ShareAction.CHOOSE else ShareAction.FILES
    !text.isNullOrBlank() && text.length <= 60_000 -> ShareAction.NOTE
    else -> ShareAction.INVALID
}

internal class ShareRequest(
    val action: ShareAction,
    val files: List<Uri> = emptyList(),
    val text: String? = null
) {
    val handled = CompletableDeferred<Unit>()
}

/**
 * Intent delivery is the event boundary. Rotation keeps this owner and its in-flight choice.
 * Grants live with the receiving task. Do not persist URIs or read file bytes before consent.
 */
internal class IncomingShares(private val app: Application) : AndroidViewModel(app) {
    private val deliveries = Channel<Intent>(16)
    var current by mutableStateOf<ShareRequest?>(null)
        private set
    var destination by mutableStateOf<String?>(null)
        private set
    private var offered: PendingShare? = null

    init {
        viewModelScope.launch {
            for (input in deliveries) {
                val next = try {
                    withContext(Dispatchers.IO) { classify(input) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ShareRequest(ShareAction.INVALID)
                }
                current = next
                next.handled.await()
                current = null
                // Let Files complete or dismiss its folder picker before offering a later intent.
                offered?.uris?.first { it.isEmpty() }
                offered = null
            }
        }
    }

    fun receive(input: Intent) {
        if (input.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        if (!deliveries.trySend(Intent(input)).isSuccess) {
            android.widget.Toast.makeText(app, R.string.share_busy, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun classify(input: Intent): ShareRequest {
        val files = linkedSetOf<Uri>()
        if (input.action == Intent.ACTION_SEND_MULTIPLE) {
            val items = IntentCompat.getParcelableArrayListExtra(input, Intent.EXTRA_STREAM, Uri::class.java)
            require((items?.size ?: 0) <= MAX_SHARED)
            items?.let { files.addAll(it) }
        } else {
            IntentCompat.getParcelableExtra(input, Intent.EXTRA_STREAM, Uri::class.java)?.let { files.add(it) }
        }
        input.clipData?.let { clip ->
            require(clip.itemCount <= MAX_SHARED)
            repeat(clip.itemCount) { i -> clip.getItemAt(i).uri?.let { files.add(it) } }
        }
        if (files.isEmpty() && input.data != null) files.add(requireNotNull(input.data))
        require(files.size <= MAX_SHARED)
        val text = if (files.isEmpty()) input.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
        var transcript = false
        val resolver = app.contentResolver
        for (uri in files) {
            require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
            require(app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
            if (transcript) continue
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                }
            }.getOrNull() ?: uri.lastPathSegment
            val type = runCatching { resolver.getType(uri) }.getOrNull()
            transcript = possibleTranscript(name, type) || possibleTranscript(name, input.type)
        }
        val action = shareAction(files.size, transcript, text)
        val trusted = files.all { it.authority in setOf("com.whatsapp.provider.media", "com.whatsapp.w4b.provider.media") }
        return ShareRequest(when {
            action == ShareAction.CHOOSE && trusted -> ShareAction.CHAT
            action == ShareAction.FILES || action == ShareAction.NOTE -> ShareAction.INVALID
            else -> action
        }, files.toList(), text)
    }

    fun dispatch(request: ShareRequest, action: ShareAction, pending: PendingShare, chats: ChatSession) {
        if (request !== current || request.handled.isCompleted || destination != null) return
        when (action) {
            ShareAction.FILES -> {
                offered = pending
                destination = "w2t.files"
            }
            ShareAction.CHAT -> {
                if (!chats.canAcceptShare()) return
                chats.receive(request.files)
                destination = "w2t.chats"
            }
            ShareAction.NOTE -> {
                offered = pending
                pending.offerText(request.text)
                destination = NotificationDestinations.NOTE
            }
            else -> request.handled.complete(Unit)
        }
    }

    fun arrived() {
        val request = current ?: return
        when (destination) {
            "w2t.files" -> offered?.offer(request.files.map(Uri::toString))
            NotificationDestinations.NOTE -> offered?.clearText()
        }
        destination = null
        request.handled.complete(Unit)
    }

    override fun onCleared() {
        deliveries.cancel()
        offered?.clear()
        offered?.clearText()
    }
}

private fun ChatSession.canAcceptShare() =
    current?.saved != false && sources.isEmpty() && !busy && review == null && Exports.active.value?.automatic != false

@Composable
internal fun SharedDrive(
    state: AppUiState, pending: PendingShare, chats: ChatSession, incoming: IncomingShares
) {
    val request = incoming.current
    LaunchedEffect(request) {
        if (request?.action == ShareAction.CHAT && !chats.canAcceptShare()) {
            android.widget.Toast.makeText(chats.app, R.string.share_chat_busy, android.widget.Toast.LENGTH_SHORT).show()
            incoming.dispatch(request, ShareAction.INVALID, pending, chats)
        } else if (request != null && request.action in setOf(ShareAction.FILES, ShareAction.NOTE, ShareAction.CHAT)) {
            incoming.dispatch(request, request.action, pending, chats)
        }
    }
    val sharing = rememberMediaSharing(chats)
    CompositionLocalProvider(LocalMediaSharing provides sharing) {
        SignedOutDrive(state, pending, incoming.destination, overlays = {
            MediaSharingDialog(sharing)
            if (request != null && incoming.destination == null && !request.handled.isCompleted) {
                val dismiss = { incoming.dispatch(request, ShareAction.INVALID, pending, chats) }
                if (request.action == ShareAction.CHOOSE) {
                    AlertDialog(
                        onDismissRequest = dismiss,
                        title = { Text(tr(R.string.share_chat)) },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Text(tr(R.string.share_local, request.files.size))
                                Text(tr(R.string.share_import_effect))
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { incoming.dispatch(request, ShareAction.CHAT, pending, chats) },
                                enabled = chats.canAcceptShare()) { Text(tr(R.string.w_choose)) }
                        },
                        dismissButton = { TextButton(onClick = dismiss) { Text(tr(R.string.w_cancel)) } }
                    )
                } else if (request.action == ShareAction.INVALID) {
                    AlertDialog(onDismissRequest = dismiss, text = { Text(tr(R.string.share_invalid)) },
                        confirmButton = { TextButton(onClick = dismiss) { Text(tr(R.string.w_done)) } })
                }
            }
        }, onHandled = incoming::arrived)
    }
}
