package w2t.local.ui

import w2t.chat.ChatFilter
import java.time.LocalDate

/** Row is the source occurrence in a single retained conversation revision, never a display index. */
internal data class ReaderAnchor(val row: Int, val offset: Int = 0)
internal data class ReaderView(val filter: ChatFilter, val media: Boolean, val fresh: Boolean)
internal data class DetailsReturn(val view: ReaderView, val anchor: ReaderAnchor?, val target: Int, val previousHit: Int? = null) {
    fun reveal(visible: List<Int>): ReaderView =
        if (target in visible) view.copy(media = false) else ReaderView(ChatFilter(), media = false, fresh = false)
}

internal fun pickerDay(value: Long): LocalDate = LocalDate.ofEpochDay(Math.floorDiv(value, 86_400_000L))
