package w2t.local

import java.io.File
import java.io.RandomAccessFile
import java.util.RandomAccess
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.ChatFilter
import w2t.chat.Transcript

class MessagePagesTest {
    @get:Rule val temp = TemporaryFolder()
    private val pages get() = File(temp.root, "pages")
    private fun source(text: String) = temp.newFile().apply { writeText(text) }
    private fun row(n: Int) = "04/05/2024, 13:09 - Dana: Hello $n 🎈\nשורה נוספת"
    private fun open(file: File) = pageMessages(file, "UTC", true, pages)

    @Test fun randomAccessRetainsOrderAcrossPages() {
        val text = (0..1700).joinToString("\r\n", prefix = "\uFEFF") { row(it) }
        val file = source(text)
        val rows = open(file)
        assertTrue(rows is RandomAccess)
        assertEquals(1701, rows.size)
        for (i in listOf(1700, 1, 127, 128, 512, 0, 1699)) {
            assertEquals("Hello $i 🎈\nשורה נוספת", rows[i].text)
        }
        assertThrows(IndexOutOfBoundsException::class.java) { rows[-1] }
        assertThrows(IndexOutOfBoundsException::class.java) { rows[rows.size] }
        assertEquals(Transcript.parse(text, "UTC", true), rows)
        assertEquals(listOf(1407), ChatFilter(query = "Hello 1407").apply(rows, "UTC").visible)
        assertEquals(text, file.readText())
    }

    @Test fun duplicateReferencesAndInvalidInstantsSurvive() {
        val line = "31/02/2024, 14:00 - A: <attached: X.jpg>"
        val rows = open(source("$line\n$line\n01/03/2024, 15:00 - System"))
        assertNull(rows.first().epochMillis)
        assertNull(rows.last().sender)
        assertEquals(mapOf(0 to 0, 1 to 0), Transcript.match(rows, listOf("x.jpg")).linked)
    }

    @Test fun repeatedOpenRebuildsCorruptionAndKeepsPreviousReader() {
        val file = source(row(1))
        val first = open(file)
        pages.listFiles()!!.single().writeBytes(byteArrayOf(1))
        assertThrows(java.io.IOException::class.java) { first[0] }
        val reopened = open(file)
        assertEquals(first, reopened)
        assertEquals(1, pages.listFiles()!!.size)
        val otherDate = pageMessages(file,"Asia/Jerusalem",false,pages)
        assertNotEquals(first.single().epochMillis, otherDate.single().epochMillis)
        file.writeText(row(2))
        val changed = open(file)
        assertTrue(changed.single().text.contains("Hello 2"))
        assertTrue(reopened.single().text.contains("Hello 1"))
    }

    @Test fun cacheIsBoundedAndIntegrityIsChecked() {
        val rows = open(source((0..4000).joinToString("\n") { row(it) }))
        rows.forEach { assertNotNull(it.sender) }
        RandomAccessFile(pages.listFiles()!!.single(), "rw").use { it.writeByte(127) }
        assertEquals("Dana", rows.last().sender)
        assertThrows(java.io.IOException::class.java) { rows.first() }
    }

    @Test fun longUtf8AndMovedDirectoryRemainReadable() {
        val body = "שלום🌊".repeat(20000)
        val file = source("04/05/2024, 13:09 - Dana: $body")
        val original = open(file)
        val moved = File(temp.root, "saved")
        assertTrue(pages.renameTo(moved))
        assertEquals(body, original.relocatePages(moved).single().text)
    }

    @Test fun badInputNeverPublishesPartialOrDamagesValidPages() {
        val file = source(row(3))
        val original = open(file)
        val page = pages.listFiles()!!.single()
        val bytes = page.readBytes()
        file.appendBytes(byteArrayOf(0xc0.toByte(), 0x80.toByte()))
        assertThrows(java.io.IOException::class.java) { open(file) }
        assertThrows(IllegalArgumentException::class.java) { open(source("unrecognized")) }
        assertThrows(IllegalArgumentException::class.java) { open(source(row(1) + "x".repeat(1_100_000))) }
        assertEquals(listOf(page), pages.listFiles()!!.toList())
        assertArrayEquals(bytes, page.readBytes())
        assertEquals("Dana", original.single().sender)
    }
}
