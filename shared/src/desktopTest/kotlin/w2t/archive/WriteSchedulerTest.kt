package w2t.archive

import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WriteSchedulerTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = 100_000L
    private val key = ByteArray(32) { 42 }
    private fun scheduler() = WriteScheduler(temp.root,"account.one",key) { now }
    private fun op(kind: WriteKind = WriteKind.UPLOAD) = WriteOperation(UUID.randomUUID(),kind,"a".repeat(64))
    private val transport = object : GuardedWrites {
        var sends = 0
        var permitted = true
        var submit: () -> WriteReceipt = { WriteReceipt.Final(44) }
        var probe: (Long?) -> WriteReceipt = { WriteReceipt.Unknown }
        override fun authorized(account: String, op: WriteOperation) = permitted && account == "account.one"
        override fun send(op: WriteOperation): WriteReceipt { sends++; return submit() }
        override fun reconcile(op: WriteOperation, pendingId: Long?) = probe(pendingId)
    }

    @Test fun noBurstAcrossKindsOrSchedulerInstances() {
        val first = op()
        assertEquals(WriteResult.Done(44),scheduler().execute(first,transport))
        assertEquals(WriteResult.Done(44),scheduler().execute(first,transport))
        for (kind in WriteKind.entries) {
            val next = op(kind)
            assertEquals(WriteResult.Wait(now + 6000),scheduler().execute(next,transport))
            now += 6000
            assertEquals(WriteResult.Done(44),scheduler().execute(next,transport))
        }
        assertEquals(WriteKind.entries.size + 1,transport.sends)
        assertThrows(Exception::class.java) { scheduler().execute(first.copy(digest = "b".repeat(64)),transport) }
    }

    @Test fun crashAfterSendReconcilesWithoutDuplicate() {
        val operation = op()
        transport.submit = { throw IOException("synthetic failure") }
        assertThrows(IOException::class.java) { scheduler().execute(operation,transport) }
        now += 6000
        assertEquals(operation,scheduler().pendingOperation())
        transport.probe = { id -> assertNull(id); WriteReceipt.Final(42) }
        assertEquals(WriteResult.Done(42),scheduler().execute(operation,transport))
        assertEquals(1,transport.sends)
    }

    @Test fun pendingIdAndAccountGuardSurviveRestart() {
        val operation = op()
        transport.submit = { WriteReceipt.Pending(-8) }
        assertEquals(WriteResult.Pending,scheduler().execute(operation,transport))
        now += 6000
        assertEquals(WriteResult.Busy,scheduler().execute(op(),transport))
        transport.permitted = false
        assertEquals(WriteResult.Denied,scheduler().execute(operation,transport))
        transport.permitted = true
        transport.probe = { id -> assertEquals(-8L,id); WriteReceipt.Final(84) }
        assertEquals(WriteResult.Done(84),scheduler().execute(operation,transport))
        assertEquals(1,transport.sends)
    }

    @Test fun asynchronousWaitPersistsAndRepeatedLimitsStop() {
        transport.submit = {
            scheduler().reportLimit(20_000)
            assertEquals(WriteResult.Busy,scheduler().execute(op(),transport))
            WriteReceipt.Final(1)
        }
        assertEquals(WriteResult.Done(1),scheduler().execute(op(),transport))
        now += 6100
        assertEquals(WriteResult.Wait(120_000),scheduler().execute(op(),transport))
        scheduler().reportLimit(500)
        now += 50_000
        assertEquals(WriteResult.Review,scheduler().execute(op(),transport))
        assertEquals(1,transport.sends)
    }

    @Test fun unknownLimitStopsAcrossRestart() {
        scheduler().reportLimit(null)
        now += 1_000_000
        assertEquals(WriteResult.Review,scheduler().execute(op(),transport))
        assertEquals(0,transport.sends)
    }

    @Test fun confirmedAbsentIsRequiredForRetry() {
        val op = op()
        transport.submit = { WriteReceipt.RateLimit(9000) }
        assertEquals(WriteResult.Wait(109_000),scheduler().execute(op,transport))
        now += 9000
        transport.probe = { WriteReceipt.Absent }
        transport.submit = { WriteReceipt.Final(50) }
        assertEquals(WriteResult.Done(50),scheduler().execute(op,transport))
        assertEquals(2,transport.sends)
    }

    @Test fun unknownOutcomeNeverResubmitsAndDamagedStateFailsClosed() {
        val op = op()
        transport.submit = { WriteReceipt.Unknown }
        assertEquals(WriteResult.Pending,scheduler().execute(op,transport))
        now += 6000
        assertEquals(WriteResult.Pending,scheduler().execute(op,transport))
        val state = temp.root.listFiles()!!.single { it.extension == "journal" }
        state.writeText("broken")
        assertThrows(Exception::class.java) { scheduler().execute(op,transport) }
        assertEquals(1,transport.sends)
    }

    @Test fun evenShortAsyncWaitCountsTowardRepeatedLimits() {
        transport.submit = {
            scheduler().reportLimit(100)
            WriteReceipt.Final(5)
        }
        scheduler().execute(op(),transport)
        scheduler().reportLimit(100)
        now += 10_000
        assertEquals(WriteResult.Review,scheduler().execute(op(),transport))
    }

    @Test fun backwardClockDoesNotBypassCooldown() {
        scheduler().execute(op(),transport)
        now -= 500
        assertEquals(WriteResult.Review,scheduler().execute(op(),transport))
        now += 100_000
        assertEquals(WriteResult.Review,scheduler().execute(op(),transport))
    }

    @Test fun directRefusalAllowsRetryAfterWaitButPendingIdSurvivesAsyncFailure() {
        val first = op()
        transport.submit = { WriteReceipt.RateLimit(9000, rejectedBeforeAcceptance = true) }
        assertEquals(WriteResult.Wait(109000),scheduler().execute(first,transport))
        assertNull(scheduler().pendingOperation())
        assertEquals(WriteResult.Wait(109000),scheduler().execute(first,transport))
        now += 9000
        transport.submit = { scheduler().accepted(first, -74); throw IOException("ack lost") }
        assertThrows(IOException::class.java) { scheduler().execute(first,transport) }
        now += 6000
        transport.probe = { id -> assertEquals(-74L,id); WriteReceipt.Final(55) }
        assertEquals(WriteResult.Done(55),scheduler().execute(first,transport))
        assertEquals(2,transport.sends)
    }
}
