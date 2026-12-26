package w2t.drive

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The observation follows one requesting coroutine through the existing archive resolver. */
internal class DownloadProgress(val update: (Long, Long) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DownloadProgress>
}
