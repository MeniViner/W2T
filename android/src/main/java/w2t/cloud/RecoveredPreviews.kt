package w2t.cloud

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.drdisagree.teledrive.core.telegram.TelegramException
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import w2t.drive.DocumentThumbnail
import w2t.local.Snapshot
import w2t.local.archivalTarget
import w2t.local.isCanonical
import w2t.local.occurrence

/** The authenticated occurrence is authoritative. Older exports may only have a slot reference. */
internal fun Snapshot.mediaDigest(index: Int, row: Int?): String? {
    if (index !in media.indices || row != null && links.linked[row] != index) return null
    return (occurrence(index, row)?.archival?.takeIf { it.length == 64 }
        ?: archivalTarget(index, row)?.digest
        ?: if (isCanonical(index, row)) archivalDigest(index) else sourceDigest(index))
        .takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}

/**
 * Each drive generation gets its own encoded-byte cache. The last visible consumer owns
 * the request, so leaving the viewport cancels reads. No original bytes or disk copies.
 */
internal class PreviewPool(
    private val maxBytes: Int = 2 * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val slots = Semaphore(2)
    private val locks = Array(32) { Mutex() }
    private val cache = LinkedHashMap<String, ByteArray>(64, 0.75f, true)
    private var stored = 0
    val size: Int get() = synchronized(cache) { stored }
    private var generation = 0L

    fun clear() = synchronized(cache) {
        cache.clear()
        stored = 0
        generation += 1
    }
    @Volatile private var resumeAt = 0L

    suspend fun load(digest: String, fetch: suspend () -> ByteArray?): ByteArray? =
        locks[digest.hashCode() and 31].withLock {
            val started = synchronized(cache) {
                cache[digest]?.let { return@withLock it }
                generation
            }
            slots.withPermit {
                if (clock() < resumeAt) return@withPermit null
                val data = try {
                    fetch()
                } catch (e: TelegramException) {
                    if (e.isRateLimit) synchronized(cache) {
                        resumeAt = maxOf(resumeAt, clock() + 1000L * maxOf(1, e.retryAfterSeconds ?: 60))
                    }
                    throw e
                } ?: return@withPermit null
                currentCoroutineContext().ensureActive()
                if (data.size !in 1..minOf(DocumentThumbnail.MAX_BYTES, maxBytes)) return@withPermit null
                synchronized(cache) {
                    if (generation != started) return@withPermit data
                    while (cache.size >= 64 || stored + data.size > maxBytes) {
                        stored -= checkNotNull(cache.remove(cache.keys.first())).size
                    }
                    cache[digest] = data
                    stored += data.size
                }
                data
            }
        }
}

private val generations = WeakHashMap<BoundDrive, PreviewPool>()

internal fun cachedPreviews(drive: BoundDrive?): PreviewPool? =
    synchronized(generations) { generations[drive] }

/** Called only in composed Reader/Files cells. Re-keying also drops the old Compose value immediately. */
@Composable
internal fun recoveredPreview(cloud: CloudSession, digest: String?): ByteArray? {
    val drive = cloud.bound ?: return null
    if (digest == null || !cloud.alive()) return null
    val owner = LocalLifecycleOwner.current
    return key(drive, digest, cloud.revision) {
        val preview by produceState<ByteArray?>(null, owner) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val pool = synchronized(generations) { generations.getOrPut(drive) { PreviewPool() } }
                try {
                    val result = pool.load(digest) { cloud.preview(drive, digest) }
                    if (drive === cloud.bound && cloud.alive() && result != null) value = result
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Missing legacy thumbnail or offline. The original still opens on demand.
                }
            }
        }
        preview
    }
}
