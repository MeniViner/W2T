package w2t.local

import org.junit.Assert.*
import org.junit.Test

class ChatDefaultsTest {
    @Test fun explicitIdentityOverridesExportLabels() {
        assertTrue(sentByMe("You",null))
        assertTrue(sentByMe("אני",null))
        assertFalse(sentByMe("You","Dana"))
        assertTrue(sentByMe("Dana","Dana"))
        assertFalse(sentByMe(null,null))
    }

    @Test fun automaticNames() {
        assertEquals("רות", chatTitle("צ׳אט ב-WhatsApp עם ‏רות.zip","_chat.txt","?"))
        assertEquals("Dana", chatTitle("archive.zip","folder/WhatsApp Chat with Dana.txt","?"))
        assertEquals("Group", chatTitle("Group.zip","_chat.txt","?"))
        assertEquals("?", chatTitle("_chat.txt","_chat.txt","?"))
    }

    @Test fun orderFromUnambiguousMessageOrDefault() {
        assertFalse(detectDayFirst(sequenceOf("01/01/24, 12:00 - A: hi","[12/31/24, 12:00] B: yo"),true))
        assertTrue(detectDayFirst(sequenceOf("31.12.2026, 12:00 - A: hi"),false))
        assertFalse(detectDayFirst(sequenceOf("02/01/24, 12:00 - A: hi"),false))
    }
}
