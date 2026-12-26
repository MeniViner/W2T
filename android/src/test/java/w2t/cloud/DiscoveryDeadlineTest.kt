package w2t.cloud

import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import w2t.drive.CloudWire
import w2t.drive.Discovery

class DiscoveryDeadlineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun session(lookup: suspend () -> Discovery): AccountWrites {
        val wire = Proxy.newProxyInstance(CloudWire::class.java.classLoader, arrayOf(CloudWire::class.java)) { _, method, _ ->
            if (method.name == "account") 19L else error(method.name)
        } as CloudWire
        return AccountWrites(19, object : CloudWire by wire {
            override suspend fun discover(account: Long) = lookup()
        }, temp.newFolder(), ByteArray(32), alive = { true })
    }

    @Test fun stalledLookupFailsWithoutCancellingTransferAndCanRetry() = runTest {
        var calls = 0
        val client = session { if (++calls == 1) awaitCancellation() else Discovery.Missing }
        val transfer = async { delay(90_000); "completed" }
        val error = runCatching { withTimeout(60_000) { client.discover() } }.exceptionOrNull()
        assertTrue("Lookup must fail before the caller's outer deadline: $error", error is IOException)
        assertEquals(Discovery.Missing, client.discover())
        assertEquals(2, calls)
        assertEquals("completed", transfer.await())
    }

    @Test fun callerCancellationIsNotConvertedIntoRetryableFailure() = runTest {
        val result = runCatching { withTimeout(100) { session { awaitCancellation() }.discover() } }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
