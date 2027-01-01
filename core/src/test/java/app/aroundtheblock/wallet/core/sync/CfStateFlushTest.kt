package app.aroundtheblock.wallet.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * STORE-DURABILITY: only a write that FAILED is reported for retry. A snapshot a delete made stale is
 * not a failure and does not run the checkpoint gate. Order: ledger, then the caller's block window,
 * then the header chain.
 */
class CfStateFlushTest {

    companion object {
        /** The fixed part of a stored ledger (BRCFScanLedgerSerialize), nothing outstanding. */
        fun bytes(scanned: Int, abandonedBelow: Int = 0, version: Int = 3): ByteArray =
            ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x43464C31).putInt(version).putInt(1).putInt(scanned).putInt(scanned).putInt(abandonedBelow).array()
    }

    private fun ledger(result: StoreWrite = StoreWrite.LANDED, obsolete: Boolean = false, writes: MutableList<String>? = null) =
        CfStateFlush.PendingLedger(bytes(100), CfLedgerTrail { null }, { obsolete }, { writes?.add("ledger"); result })

    @Test fun `both landed`() {
        val o = CfStateFlush.flush(ledger(), { true }, { StoreWrite.LANDED })
        assertTrue(o.allLanded)
    }

    @Test fun `the order is gate, ledger, the caller's write, headers`() {
        val order = mutableListOf<String>()
        CfStateFlush.flush(ledger(writes = order), { order += "gate"; true }, { order += "headers"; StoreWrite.LANDED },
            beforeHeaders = { order += "blocks" })
        assertEquals(listOf("gate", "ledger", "blocks", "headers"), order)
    }

    @Test fun `the caller's write runs even with nothing pending`() {
        var ran = false
        assertEquals(CfStateFlush.Outcome.NOTHING, CfStateFlush.flush(null, { true }, null, beforeHeaders = { ran = true }))
        assertTrue(ran)
    }

    @Test fun `a failed header write is reported and the ledger is still written`() {
        val writes = mutableListOf<String>()
        val o = CfStateFlush.flush(ledger(writes = writes), { true }, { StoreWrite.FAILED })
        assertEquals(CfStateFlush.Outcome(StoreWrite.LANDED, StoreWrite.FAILED), o)
        assertFalse(o.allLanded)
        assertEquals(listOf("ledger"), writes)
    }

    @Test fun `a failed ledger write is reported`() {
        val o = CfStateFlush.flush(ledger(StoreWrite.FAILED), { true }, { StoreWrite.LANDED })
        assertFalse(o.ledgerLanded)
        assertFalse(o.allLanded)
    }

    // CF-WINDOW-RESCAN. A small wallet of stores: what is on "disk", and the service's trail over it.
    private class Disk(frontier: Int?) {
        var ledger: ByteArray? = frontier?.let { bytes(it) }
        var headers = 0
        var fails = false
        var epoch = 0L
        val trail = CfLedgerTrail { ledger }
        lateinit var pending: Pair<ByteArray, Long>

        /** The core hands over a ledger scanned through [scanned]. */
        fun note(scanned: Int, abandonedBelow: Int = 0) {
            pending = bytes(scanned, abandonedBelow) to epoch
            trail.note(pending.first, epoch)
        }

        fun flush(gate: Boolean = true) = CfStateFlush.flush(
            CfStateFlush.PendingLedger(pending.first, trail, { epoch != pending.second }) {
                if (fails) StoreWrite.FAILED else { ledger = it; StoreWrite.LANDED }
            },
            { gate }, { headers++; StoreWrite.LANDED },
        )

        val stored: Long? get() = ledger?.let(CfScanLedgerStore::lowestNeeded)
    }

    @Test fun `a ledger frozen behind the headers holds nothing back`() {
        val d = Disk(1_000)
        for (scanned in listOf(2_000, 3_000, 2_500)) {   // forward, and back to a height still above the file's
            d.note(scanned)
            val o = d.flush(gate = false)
            assertEquals(StoreWrite.FAILED, o.ledger)
            assertEquals(StoreWrite.LANDED, o.headers)
        }
        assertEquals(3, d.headers)
        assertEquals("the refused checkpoint still keeps the frontier where it was", 1_001L, d.stored)
    }

    @Test fun `no headers land while a ledger that moved back is not on disk`() {
        val d = Disk(1_000)
        d.fails = true
        d.note(400)
        assertEquals("kept for the retry", StoreWrite.FAILED, d.flush().headers)
        d.note(1_500)                                    // caught up before it ever landed
        assertEquals(StoreWrite.FAILED, d.flush().headers)
        assertEquals(0, d.headers)
        d.fails = false
        assertTrue(d.flush().allLanded)
        assertEquals(1_501L, d.stored)
        d.fails = true
        d.note(1_600)
        assertEquals("the debt is paid once", StoreWrite.LANDED, d.flush().headers)
    }

    @Test fun `a ledger that moved back passes a shut gate, at its lowest`() {
        val d = Disk(1_000)
        d.note(700); d.note(400); d.note(1_500)
        val o = d.flush(gate = false)
        assertEquals("the latest is still owed", StoreWrite.FAILED, o.ledger)
        assertEquals(StoreWrite.LANDED, o.headers)
        assertEquals(401L, d.stored)
        d.note(1_600)
        assertEquals(StoreWrite.LANDED, d.flush(gate = false).headers)
        assertEquals("nothing above the gate is ever stored", 401L, d.stored)
    }

    @Test fun `an older ledger landing late does not pay for a move back after it`() {
        val d = Disk(1_000)
        d.note(1_200)
        val older = d.pending
        d.note(400)
        d.trail.landed(older.first)
        assertTrue(d.trail.owed() != null)
        d.fails = true
        assertEquals(StoreWrite.FAILED, d.flush().headers)
    }

    @Test fun `a delete ends the debt, and no file owes nothing`() {
        val d = Disk(1_000)
        d.fails = true
        d.note(400)
        d.epoch++; d.ledger = null
        assertEquals("the snapshot is stale", StoreWrite.LANDED, d.flush().headers)
        d.note(300)
        assertEquals(StoreWrite.LANDED, d.flush().headers)
        assertEquals(null, d.trail.owed())
    }

    @Test fun `the resume height is the core's`() {
        assertEquals(401L, CfScanLedgerStore.lowestNeeded(bytes(400)))
        assertEquals(900L, CfScanLedgerStore.lowestNeeded(bytes(400, abandonedBelow = 900)))
        assertEquals(401L, CfScanLedgerStore.lowestNeeded(bytes(400, abandonedBelow = 900, version = 1)))
        assertEquals(null, CfScanLedgerStore.lowestNeeded(ByteArray(28)))
        assertEquals(null, CfScanLedgerStore.lowestNeeded(ByteArray(3)))
    }

    @Test fun `a shut checkpoint gate does not write the ledger and counts as failed`() {
        val writes = mutableListOf<String>()
        val o = CfStateFlush.flush(ledger(writes = writes), { false }, null)
        assertEquals(emptyList<String>(), writes)
        assertEquals(StoreWrite.FAILED, o.ledger)
    }

    @Test fun `a stale ledger is neither gated nor written, and is not a failure`() {
        var asked = 0
        val writes = mutableListOf<String>()
        val o = CfStateFlush.flush(ledger(obsolete = true, writes = writes), { asked++; true }, null)
        assertEquals(0, asked)
        assertEquals(emptyList<String>(), writes)
        assertEquals(StoreWrite.OBSOLETE, o.ledger)
        assertTrue("a stale snapshot is not retried", o.allLanded)
    }

    @Test fun `a write the store drops as stale is not a failure`() {
        val o = CfStateFlush.flush(ledger(StoreWrite.OBSOLETE), { true }, { StoreWrite.OBSOLETE })
        assertTrue(o.allLanded)
    }

    @Test fun `the gate is asked only when a ledger is pending`() {
        var asked = 0
        val o = CfStateFlush.flush(null, { asked++; true }, { StoreWrite.LANDED })
        assertEquals(0, asked)
        assertTrue(o.allLanded)
    }

    @Test fun `a write that throws counts as failed`() {
        val o = CfStateFlush.flush(CfStateFlush.PendingLedger(bytes(100), CfLedgerTrail { null }, { false }, { error("y") }), { true }, { error("x") })
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.FAILED), o)
    }
}
