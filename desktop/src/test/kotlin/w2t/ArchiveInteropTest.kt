package w2t

import com.drdisagree.teledrive.desktop.readBackup
import java.io.File
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import w2t.archive.*

class ArchiveInteropTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun openPortableConversation() {
        val synthetic = System.getenv("W2T_SYNTHETIC_ARCHIVE")
        val pass = "SyntheticFixture13".toCharArray()
        val file = if (synthetic != null) File(synthetic) else {
            val entries=temp.newFolder()
            val sample=entries.resolve("fixture").apply { mkdirs() }
            sample.resolve("record.json").writeText("""{"title":"North","zone":"Asia/Jerusalem","dayFirst":true,"transcript":"_chat.txt"}""")
            sample.resolve("_chat.txt").writeText((1..30).joinToString("\n") { "29/03/2025, 23:48 - Dana: hello $it" })
            val archive=temp.root.resolve("vault")
            Vault.backup(archive, entries, pass.copyOf())
            temp.newFile().also { it.outputStream().use { out -> Portable.pack(archive,out) } }
        }
        val result=readBackup(file,pass).single()
        assertEquals("North",result.title)
        assertEquals(30,result.messages.size)
        assertEquals("Dana",result.messages.first().sender)
        assertTrue(pass.all { it=='\u0000' })
    }
}
