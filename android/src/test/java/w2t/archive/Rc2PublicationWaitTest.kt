package w2t.archive

import com.drdisagree.teledrive.core.telegram.TelegramException
import java.io.File
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.cloud.CloudDocuments
import w2t.cloud.WritePaused

class Rc2PublicationWaitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun serverWaitOnReadbackTakesPrecedenceOverEarlierSendTimeout() = runBlocking {
        val root = temp.newFolder()
        for (wait in listOf(TelegramException(429, "retry after 90", 90), WritePaused(12345L))) {
            val timeout = SocketTimeoutException()
            val docs = object : CloudDocuments {
                override suspend fun labels() = emptyList<String>()
                override suspend fun upload(label: String, file: File): Unit = throw timeout
                override suspend fun download(label: String, destination: File): Unit = throw wait
            }
            val bytes = "synthetic transcript".toByteArray()
            val failure = runCatching {
                docs.writeAndVerify(digestArchiveBytes(bytes), bytes, root)
            }.exceptionOrNull()
            assertSame("Drain requires the real server deadline", wait, failure)
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun sendWaitMustNotIssueAReadbackBeforeDeadline() = runBlocking {
        val root = temp.newFolder()
        for (wait in listOf(TelegramException(429, "retry after 90", 90), WritePaused(12345L))) {
            val docs = object : CloudDocuments {
                override suspend fun labels() = emptyList<String>()
                override suspend fun upload(label: String, file: File): Unit = throw wait
                override suspend fun download(label: String, destination: File): Unit = error("No read allowed")
            }
            val bytes = "synthetic index".toByteArray()
            val failure = runCatching {
                docs.writeAndVerify(digestArchiveBytes(bytes), bytes, root, index = true)
            }.exceptionOrNull()
            assertSame(wait, failure)
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }
}
