package w2t.local.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.core.telegram.PHOTO_BYTES
import com.drdisagree.teledrive.core.telegram.PhotoResult
import com.drdisagree.teledrive.core.telegram.contactQueries
import com.drdisagree.teledrive.core.telegram.normalizedContact
import com.drdisagree.teledrive.presentation.settings.SettingsClickRow
import com.drdisagree.teledrive.presentation.settings.SettingsGroup
import java.io.File
import kotlinx.coroutines.*
import w2t.account.AccountSession
import w2t.account.Phase
import w2t.local.ApprovedPhotos
import w2t.local.conversationInitial

private class Photos(
    val store: ApprovedPhotos,
    val active: () -> Boolean,
    val find: suspend (List<String>) -> PhotoResult
) {
    val revisions = mutableStateMapOf<String, Int>()
}

private val LocalPhotos = compositionLocalOf<Photos?> { null }

@Composable
internal fun ProvideConversationPhotos(account: AccountSession, content: @Composable () -> Unit) {
    val phase by account.controller.phase.collectAsState()
    val activeUser by account.authenticated.collectAsState()
    val user = activeUser?.takeIf { account.enabled && phase == Phase.AUTHENTICATED }
    val app = LocalContext.current.applicationContext
    val photos = remember(account, user) {
        user?.let {
            val current = { account.authenticated.value === user && account.controller.phase.value == Phase.AUTHENTICATED }
            val store = ApprovedPhotos(File(app.noBackupFilesDir, "library"), user.user.id, current) { id ->
                account.mediaPrefs.getString("record-dir/$id", null)
            }
            Photos(store, current) { query -> user.client.contactPhotos(user.user.id, query, current) }
        }
    }
    CompositionLocalProvider(LocalPhotos provides photos, content = content)
}

private fun decodePhoto(bytes: ByteArray) = if (bytes.size !in 1..PHOTO_BYTES) null else {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outWidth !in 1..512 || info.outHeight !in 1..512) null
    else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}

@Composable
private fun approved(id: String, photos: Photos?) = key(id, photos, photos?.revisions?.get(id)) {
    produceState<androidx.compose.ui.graphics.ImageBitmap?>(null) {
        if (photos != null) {
            val image = withContext(Dispatchers.IO) { runCatching { photos.store.read(id)?.let(::decodePhoto) }.getOrNull() }
            if (photos.active()) value = image
        }
    }.value
}

@Composable
internal fun ConversationAvatar(id: String, title: String, modifier: Modifier = Modifier) {
    val photos = LocalPhotos.current
    val image = approved(id, photos)
    val colors = MaterialTheme.colorScheme
    Box(modifier.clip(CircleShape).background(colors.primaryContainer).clearAndSetSemantics {},
        contentAlignment = Alignment.Center) {
        if (image != null && photos?.active?.invoke() == true) {
            Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(remember(title) {
                title.trim().split(Regex("\\s+"), limit = 3).take(2).joinToString("") { conversationInitial(it) }
            }, color = colors.onPrimaryContainer,
                style = MaterialTheme.typography.titleMedium, maxLines = 1)
        }
    }
}

@Composable
internal fun ConversationPhotoActions(id: String, title: String, participants: Collection<String>, self: String?) {
    val photos = LocalPhotos.current
    val query = remember(title, participants, self) { contactQueries(title, participants, self).ifEmpty { null } }
    val hasPhoto = approved(id, photos) != null
    if (query == null && !hasPhoto) return
    key(id, photos, query) {
        var result by remember { mutableStateOf<PhotoResult?>(null) }
        var manual by remember { mutableStateOf("") }
        var job by remember { mutableStateOf<Job?>(null) }
        val scope = rememberCoroutineScope()
        fun act(action: suspend (Photos) -> PhotoResult?) {
            if (photos == null || job != null) return
            result = null
            job = scope.launch {
                try {
                    val next = withContext(Dispatchers.IO) { action(photos) }
                    if (photos.active()) result = next
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { result = PhotoResult.Unavailable }
                finally { job = null }
            }
        }
        fun choose(bytes: ByteArray?) = act {
            it.store.choose(id, bytes)
            withContext(Dispatchers.Main.immediate) {
                if (it.active()) it.revisions[id] = (it.revisions[id] ?: 0) + 1
            }
            null
        }
        SettingsGroup {
            add(visible = query != null) {
                SettingsClickRow(tr(if (hasPhoto) R.string.details_replace else R.string.details_find),
                    onClick = { act { it.find(checkNotNull(query)) } }, icon = Icons.Rounded.PersonSearch,
                    subtitle = if (photos == null) tr(R.string.details_connect) else null,
                    enabled = photos != null && job == null && result !is PhotoResult.Options)
            }
            add(visible = hasPhoto) {
                SettingsClickRow(tr(R.string.details_remove), { choose(null) },
                    icon = Icons.Rounded.PersonRemove, enabled = job == null)
            }
        }
        if (job != null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        if (result == PhotoResult.NoMatch || result == PhotoResult.NoPhoto) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(manual, { if (it.length <= 128) manual = it }, singleLine = true,
                    modifier = Modifier.weight(1f), label = { Text(tr(R.string.st_contact)) })
                val term = normalizedContact(manual)
                IconButton(onClick = { act { it.find(listOf(term)) } },
                    enabled = term.isNotBlank() && !term.any(Char::isISOControl) && term != self?.let(::normalizedContact)) {
                    Icon(Icons.Rounded.Search, tr(R.string.details_find))
                }
            }
        }
        when (val options = result) {
            is PhotoResult.Options -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(tr(R.string.details_confirm), style = MaterialTheme.typography.titleMedium)
                options.photos.forEach { photo ->
                    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, photo) {
                        value = withContext(Dispatchers.IO) { decodePhoto(photo.bytes) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        bitmap?.let { Image(it, null, Modifier.size(48.dp).clip(CircleShape), contentScale = ContentScale.Crop) }
                        Column(Modifier.weight(1f).padding(8.dp)) {
                            Text("\u2068${photo.name}\u2069")
                            Text("\u2066${photo.identity}\u2069", style = MaterialTheme.typography.bodySmall)
                        }
                        if (bitmap != null) TextButton({ choose(photo.bytes) }) { Text(tr(R.string.details_yes)) }
                        else Text(tr(R.string.details_no_image), style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton({ result = null }) { Text(tr(R.string.details_later)) }
            }
            null -> Unit
            else -> Text(tr(when (options) {
                PhotoResult.NoMatch -> R.string.details_no_match
                PhotoResult.NoPhoto -> R.string.details_no_image
                PhotoResult.Wait -> R.string.details_wait
                else -> R.string.details_unavailable
            }), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
