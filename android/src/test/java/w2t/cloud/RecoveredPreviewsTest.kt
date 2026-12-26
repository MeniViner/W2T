package w2t.cloud

import com.drdisagree.teledrive.core.telegram.TelegramException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecoveredPreviewsTest {
    @Test fun clearInvalidatesInflightPreviewWithoutDiscardingOtherAccounts() = runBlocking {
        val pool = PreviewPool()
        val other = PreviewPool()
        other.load("x") { ByteArray(3) }
        pool.load("x") { ByteArray(2) }
        assertEquals(2, pool.size)
        pool.load("y") { pool.clear(); ByteArray(4) }
        assertEquals(0, pool.size)
        assertEquals(3, other.size)
        assertNull(pool.load("x") { null })
    }

    @Test fun coalescesOneVisibleDigestAndBoundsPhysicalBytesAcrossSessions() = runBlocking {
        val a = PreviewPool(maxBytes = 10)
        val b = PreviewPool(maxBytes = 10)
        var calls = 0
        suspend fun fetch() = ByteArray(6) { 1 }.also { calls++; delay(5) }
        val images = (1..24).map { async { a.load("march") { fetch() } } }.awaitAll()
        assertEquals(1, calls)
        images.forEach { assertSame(images.first(), it) }
        assertNull(b.load("march") { null })
        assertNull(a.load("bad") { ByteArray(11) })
        a.load("august") { fetch() }
        a.load("march") { fetch() }
        assertEquals(3, calls)
    }

    @Test fun outOfViewCancelsAndDoesNotPoisonRetryOrOtherVisibleConsumers() = runBlocking {
        val pool = PreviewPool()
        val started = CompletableDeferred<Unit>()
        val abandoned = launch {
            pool.load("clip") { started.complete(Unit); awaitCancellation() }
        }
        withTimeout(2000L) {
            started.await()
            val visible = async { pool.load("clip") { byteArrayOf(1) } }
            abandoned.cancelAndJoin()
            assertArrayEquals(byteArrayOf(1), visible.await())
        }
    }

    @Test fun scrollingLimitsConcurrencyAndHonorsServerDirectedPause() = runBlocking {
        var now = 100L
        val pool = PreviewPool(clock = { now })
        var active = 0
        var peak = 0
        (1..50).map { i ->
            async {
                pool.load("thumbnail-$i") {
                    peak = maxOf(peak, ++active)
                    delay(5)
                    active--
                    byteArrayOf(i.toByte())
                }
            }
        }.awaitAll()
        assertEquals(2, peak)
        assertTrue(runCatching { pool.load("limited") { throw TelegramException(429, "wait", 2) } }.isFailure)
        now += 1999
        assertNull(pool.load("other") { error("must not request") })
        now++
        assertArrayEquals(byteArrayOf(7), pool.load("other") { byteArrayOf(7) })
    }
}
