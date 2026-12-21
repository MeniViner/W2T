package w2t.archive

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.chat.Transcript

class VaultTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "archive")
    private val source get() = File(temp.root, "source")
    private val target get() = File(temp.root, "target")
    private val recovery get() = "בדיקה בלבד synthetic 🔒".toCharArray()
    private fun files() = root.listFiles()!!.associate { it.name to Pair(it.length(), it.lastModified()) }

    private fun fixture() {
        val bytes = ByteArray(1_200_001) { (it % 254).toByte() }
        for (id in listOf("first", "second")) {
            val dir = File(source,id).apply { mkdirs() }
            File(dir,"attachment.jpg").writeBytes(bytes)
            File(dir,"record.json").writeText("secret-$id")
            File(dir,"chat.txt").writeText((1..30).joinToString("\n") {
                "01/02/2024, 20:00 - Dana: $id hello שלום" + if (it == 1) "\n<attached: attachment.jpg>" else ""
            })
            File(dir,".w2t-pages").apply { mkdirs() }.resolve("temporary").writeText("discard")
        }
        File(source,"first/empty").createNewFile()
    }

    @Test fun restoreAndRepeatWithNoNewWrites() {
        fixture()
        Vault.backup(root, source, recovery)
        root.listFiles()!!.forEach {
            assertFalse(it.name.contains("attachment"))
            assertFalse(it.readBytes().toString(Charsets.ISO_8859_1).contains("secret-first"))
            assertTrue(it.setLastModified(1_600_000_000_000L))
        }
        val before = files()
        assertEquals(1, before.values.count { it.first > 1_000_000L })
        Vault.backup(root, source, recovery)
        assertEquals(before, files())
        Vault.restore(root, target, recovery)
        assertFalse(File(target,"first/.w2t-pages").exists())
        assertTrue(File(target,"first/empty").isFile)
        for (id in listOf("first", "second")) {
            val body = File(target,"$id/chat.txt").readText()
            assertEquals(30, Transcript.parse(body,"UTC",true).size)
            for (name in listOf("chat.txt","record.json","attachment.jpg")) {
                assertArrayEquals(File(source,"$id/$name").readBytes(), File(target,"$id/$name").readBytes())
            }
        }
    }

    @Test fun appendKeepsPreviousGenerationAndReusesUnchangedBlobs() {
        fixture()
        Vault.backup(root,source,recovery)
        val previous = files()
        File(source, "first/chat.txt").appendText("\n" + List(5) { "01/02/2024, 20:05 - Dana: five" }.joinToString("\n"))
        Vault.backup(root,source,recovery)
        assertTrue(files().entries.containsAll(previous.entries))
        assertEquals(previous.size + 2, files().size)
        Vault.restore(root,target,recovery)
        assertEquals(35, Transcript.parse(File(target,"first/chat.txt").readText(),"UTC",true).size)
        val earlier = File(temp.root,"earlier")
        Vault.restoreVersion(root,earlier,recovery,1)
        assertEquals(30, Transcript.parse(File(earlier,"first/chat.txt").readText(),"UTC",true).size)
    }

    @Test fun wrongPassphraseOrExistingTargetDoesNotOverwrite() {
        fixture()
        Vault.backup(root,source,recovery)
        val previous = files()
        val wrong = "different recovery key".toCharArray()
        assertThrows(Exception::class.java) { Vault.restore(root,target,wrong) }
        assertThrows(Exception::class.java) { Vault.backup(root,source,wrong) }
        assertFalse(target.exists())
        assertEquals(previous, files())
        target.writeText("existing")
        assertThrows(Exception::class.java) { Vault.restore(root,target,recovery) }
        assertEquals("existing", target.readText())
    }

    @Test fun damagedOrMissingPartCannotPublish() {
        fixture()
        Vault.backup(root,source,recovery)
        val large = root.listFiles()!!.maxBy { it.length() }
        RandomAccessFile(large, "rw").use {
            it.seek(it.length() - 1)
            val last = it.read()
            it.seek(it.length() - 1)
            it.write(last xor 1)
        }
        assertThrows(Exception::class.java) { Vault.restore(root,target,recovery) }
        assertFalse(target.exists())
        val previous = files()
        assertThrows(Exception::class.java) { Vault.backup(root,source,recovery) }
        assertEquals(previous,files())
        Files.delete(large.toPath())
        assertThrows(Exception::class.java) { Vault.restore(root,target,recovery) }
        assertFalse(target.exists())
    }

    @Test fun unrelatedDirectoriesAndUnsafePathsAreRejected() {
        fixture()
        assertThrows(Exception::class.java) { Vault.backup(File(source,"nested"),source,recovery) }
        assertThrows(Exception::class.java) { Vault.backup(root,source,"x".toCharArray()) }
        assertThrows(Exception::class.java) { Vault.backup(source,source,recovery) }
        for (path in listOf("../target", "/absolute", "a/../b", "a//b", "a\\b","C:/a",".w2t-pages/x")) {
            assertThrows(Exception::class.java) { requireVaultPath(path) }
        }
        val other = temp.newFolder()
        File(other,"unknown").writeText("other app")
        assertThrows(Exception::class.java) { Vault.backup(other,source,recovery) }
        assertEquals(1, other.listFiles()!!.size)
    }

    @Test fun corruptedLatestManifestLeavesOlderGenerationRecoverable() {
        fixture()
        Vault.backup(root,source,recovery)
        File(source,"first/record.json").writeText("changed")
        Vault.backup(root,source,recovery)
        val last = root.listFiles()!!.single { it.name.startsWith("v-00000002-") }
        last.writeBytes(byteArrayOf(1,2,3))
        assertThrows(Exception::class.java) { Vault.restore(root,target,recovery) }
        assertFalse(target.exists())
        Vault.restoreVersion(root,target,recovery,1)
        assertEquals("secret-first",File(target,"first/record.json").readText())
    }

    @Test fun identicalPayloadsCannotBeCorrelatedAcrossKeyDomains() {
        fixture()
        val second = temp.newFolder()
        Vault.backup(root,source,recovery)
        Vault.backup(second,source,recovery)
        assertEquals(setOf("w2t-v1.key"),root.list()!!.intersect(second.list()!!.toSet()))
    }
}
