package w2t.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SharePlanTest {
    private fun items(count: Int) = List(count) { ShareRef("family", "v1", it / 2, it, 17) }
    private fun restart(plan: SharePlan): SharePlan {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { plan.write(it) }
        return DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { SharePlan.read(it) }
    }

    @Test fun batchesAreOrderedBoundedAndRequireContinuation() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) { SharePlan(emptyList()) }
        for (size in listOf(1, 99, 100, 101, 250, 251, 501)) {
            val chosen = items(size)
            val offered = mutableListOf<ShareRef>()
            var plan = SharePlan(chosen, "משפחה".repeat(10_000))
            val progress = mutableListOf<Int>()
            while (true) {
                assertTrue(plan.batch.size in 1..100)
                assertThrows(IllegalStateException::class.java) { plan.next() }
                plan.prepare(Long.MAX_VALUE, progress::add) { offered += it }
                plan = restart(plan.copy(offered = true))
                assertEquals(50_000, plan.text.length)
                assertEquals(chosen.subList(plan.start, plan.end), plan.batch)
                if (!plan.hasNext) break
                plan = plan.next()
            }
            assertEquals(chosen, offered)
            assertEquals((1..size).toList(), progress)
        }
    }

    @Test fun cancellationAndFailureKeepCurrentBatchWithoutSkippingRemainingItems() = runBlocking {
        val plan = SharePlan(items(251)).copy(offered = true).next()
        val progress = mutableListOf<Int>()
        val error = runCatching {
            plan.prepare(Long.MAX_VALUE, progress::add) { if (it.row == 125) throw IOException() }
        }
        assertTrue(error.exceptionOrNull() is IOException)
        assertEquals((101..125).toList(), progress)
        val resumed = restart(plan)
        assertEquals(plan, resumed)
        val seen = mutableListOf<ShareRef>()
        val job = launch {
            resumed.prepare(Long.MAX_VALUE, {}) {
                seen.add(it)
                if (seen.size == 25) cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(25, seen.size)
        assertEquals(resumed, restart(resumed))
    }

    @Test fun preflightFailsBeforeMaterializingAnyFile() = runBlocking {
        var count = 0
        val plan = SharePlan(items(501))
        val result = runCatching { plan.prepare(SHARE_RESERVE + 1699, {}) { count++ } }
        assertTrue(result.exceptionOrNull() is ShareSpaceException)
        assertEquals(0, count)
        plan.prepare(SHARE_RESERVE + 1700, {}) { count++ }
        assertEquals(100, count)
    }

    @Test fun mimeReflectsActualBatch() {
        assertEquals("image/jpeg", shareMime(listOf("image/jpeg", "image/jpeg")))
        assertEquals("image/*", shareMime(listOf("image/jpeg", "image/webp")))
        assertEquals("*/*", shareMime(listOf("image/jpeg", "video/mp4")))
    }
}
