package w2t.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class StickerKindTest {
    @Test fun transcriptAndFiltersUseTheSameExportMarker() {
        val rows = Transcript.parse(
            "12/03/2018, 14:32 - דנה: STK-20180312-WA0012.webp (file attached)\n" +
            "12/03/2018, 14:33 - Dana: <attached: sky.WEBP>\n" +
            "12/03/2018, 14:34 - Dana: <attached: 00000012-STICKER-2018-03-12-14-34-01.webp>",
            "Asia/Jerusalem", true
        )
        fun rowsOf(kind: MediaKind) = ChatFilter(types = setOf(kind)).apply(rows, "Asia/Jerusalem").visible
        assertEquals(listOf(0, 2), rowsOf(MediaKind.STICKER))
        assertEquals(listOf(1), rowsOf(MediaKind.PHOTO))
    }

    @Test fun requireEntireLeafNotFolderOrPartialPrefix() {
        assertEquals(MediaKind.STICKER, mediaKind("Media/stk-20181230-wa0104.WEBP"))
        for (path in listOf("Stickers/sticker.webp", "STK-catalogue.webp", "STK-20181230-WA0104-copy.webp",
            "photo.webp", "a-STK-20181230-WA0104.webp")) assertEquals(MediaKind.PHOTO, mediaKind(path))
    }
}
