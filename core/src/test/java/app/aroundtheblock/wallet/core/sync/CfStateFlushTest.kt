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
 * then the header chain; after a rebuild of that chain, CF-WINDOW-RESCAN's.
 */
class CfStateFlushTest {

    companion object {
        /** A stored ledger (BRCFScanLedgerSerialize): scanned, asked for through [requested], [holes] in between. */
        fun bytes(scanned: Int, requested: Int = scanned, abandonedBelow: Int = 0, holes: List<Int> = emptyList()): ByteArray =
            ByteBuffer.allocate(32 + 6*holes.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x43464C31).putInt(3).putInt(1).putInt(scanned).putInt(requested).putInt(abandonedBelow)
                .putInt(holes.size).also { b -> holes.forEach { b.putInt(it).put(0).put(0) } }.putInt(0).array()

        /** A stored chain (BRCompactFilterChainSerialize) from height 1 through [tip]: [branch] from height [fork] up. */
        fun chain(tip: Int, branch: Int = 0, fork: Int = 1): ByteArray =
            ByteBuffer.allocate(46 + 32*tip).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46434243).put(1).put(0).putInt(1).put(ByteArray(32)).putInt(tip)
                .also { b -> for (h in 1..tip) b.putInt(if (h >= fork) branch else 0).putInt(h).put(ByteArray(24)) }.array()
    }

    /** What is on "disk", and the service's pending state over it. CfLedgerModelTest runs the same in any order. */
    private class Disk(var ledger: ByteArray? = null) {
        var chain: ByteArray? = null
        var ledgerFails = false
        var headersFail = false
        var epoch = 0L
        val writes = mutableListOf<String>()
        var duringLedger: () -> Unit = {}
        val pending = CfPendingState { ledger }

        fun note(b: ByteArray) = pending.note(b, epoch)
        fun headers(b: ByteArray) = pending.noteHeaders(b, 0L)

        fun flush(gate: Boolean = true) = CfStateFlush.flush(
            pending,
            ledger = CfStateFlush.Store({ it != epoch }) { b, _ ->
                duringLedger()
                if (ledgerFails) StoreWrite.FAILED else {
                    writes += "ledger ${CfScanLedgerStore.lowestNeeded(b)}/${CfScanLedgerStore.requested(b)}"
                    ledger = b; StoreWrite.LANDED
                }
            },
            checkpointGate = { writes += "gate"; gate },
            headers = CfStateFlush.Store({ false }) { b, _ ->
                if (headersFail) StoreWrite.FAILED else { writes += "headers"; chain = b; StoreWrite.LANDED }
            },
            beforeHeaders = { writes += "blocks" },
        ).also { last = writes.toList(); writes.clear() }

        var last = emptyList<String>()

        /** One chain, saved: the state every case starts from. */
        fun settled(): Disk { headers(chain(10)); flush(); writes.clear(); return this }
    }

    @Test fun `one chain - gate, ledger, the caller's write, headers`() {
        val d = Disk().settled()
        d.note(bytes(12)); d.headers(chain(12))
        assertTrue(d.flush().allLanded)
        assertEquals(listOf("gate", "ledger 13/12", "blocks", "headers"), d.last)
    }

    @Test fun `the caller's write runs even with nothing pending`() {
        val d = Disk()
        assertEquals(CfStateFlush.Outcome.NOTHING, d.flush())
        assertEquals("and the gate is not asked", listOf("blocks"), d.last)
    }

    @Test fun `a failed write is reported, and on one chain stops nothing else`() {
        val d = Disk().settled()
        d.note(bytes(12)); d.headers(chain(12))
        d.headersFail = true
        assertEquals(CfStateFlush.Outcome(StoreWrite.LANDED, StoreWrite.FAILED), d.flush())
        d.headersFail = false; d.ledgerFails = true
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.LANDED), d.flush())
    }

    @Test fun `a shut checkpoint gate does not write the ledger, counts as failed, and lets the headers land`() {
        val d = Disk(bytes(5)).settled()
        for (at in listOf(12, 20, 15)) {                 // on, and back to a height the file does not claim
            d.note(bytes(at)); d.headers(chain(20))
            assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.LANDED), d.flush(gate = false))
        }
        assertEquals(6L, CfScanLedgerStore.lowestNeeded(d.ledger!!))
    }

    @Test fun `a stale ledger is neither gated nor written, and is not a failure`() {
        val d = Disk().settled()
        d.note(bytes(12))
        d.epoch++
        assertEquals(CfStateFlush.Outcome(StoreWrite.OBSOLETE, StoreWrite.LANDED), d.flush())
        assertEquals(listOf("blocks", "headers"), d.last)
    }

    @Test fun `a write that throws counts as failed`() {
        val pending = CfPendingState { null }
        pending.note(bytes(1), 0L); pending.noteHeaders(chain(1), 0L)
        val o = CfStateFlush.flush(pending, CfStateFlush.Store({ false }) { _, _ -> error("y") }, { true },
            CfStateFlush.Store({ false }) { _, _ -> error("x") })
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.FAILED), o)
    }

    // ── CF-WINDOW-RESCAN ──

    @Test fun `a rebuild - a bare ledger, the headers, then the ledger`() {
        val d = Disk(bytes(10)).settled()
        d.note(bytes(3)); d.headers(chain(12, branch = 1, fork = 4)); d.note(bytes(3, 12, holes = listOf(4, 7)))
        assertTrue(d.flush().allLanded)
        assertEquals(listOf("ledger 4/3", "blocks", "headers", "gate", "ledger 4/12"), d.last)
    }

    @Test fun `each waits for the one before, and the rebuild is remembered`() {
        val d = Disk(bytes(10)).settled()
        d.note(bytes(3)); d.headers(chain(12, branch = 1, fork = 4)); d.note(bytes(12))     // caught up already
        d.ledgerFails = true
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.FAILED), d.flush())
        d.ledgerFails = false; d.headersFail = true
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.FAILED), d.flush())
        assertEquals("the new ledger claims what was judged on headers that are not stored", listOf("ledger 4/3", "blocks"), d.last)
        d.headersFail = false
        assertTrue(d.flush().allLanded)
        d.flush()
        assertEquals("then the usual order again", listOf("gate", "ledger 13/12", "blocks", "headers"), d.last)
    }

    @Test fun `past a shut gate goes the bare ledger, and it claims nothing above its bottom`() {
        val d = Disk(bytes(10)).settled()
        d.note(bytes(3)); d.headers(chain(20, branch = 1, fork = 4)); d.note(bytes(3, 20, holes = listOf(4)))
        assertEquals(CfStateFlush.Outcome(StoreWrite.FAILED, StoreWrite.LANDED), d.flush(gate = false))
        assertEquals(listOf("ledger 4/3", "blocks", "headers", "gate"), d.last)
    }

    @Test fun `what the file claims above its own hole counts, and the hole stays`() {
        val d = Disk(bytes(3, 9, holes = listOf(4))).settled()
        d.note(bytes(20)); d.note(bytes(7)); d.headers(chain(20, branch = 1, fork = 8))
        d.flush(gate = false)
        assertEquals("ledger 4/3", d.last.first())
    }

    @Test fun `a rebuild during a save is left for the next`() {
        val d = Disk(bytes(10)).settled()
        d.note(bytes(12)); d.headers(chain(12))
        d.duringLedger = { d.duringLedger = {}; d.note(bytes(3)); d.headers(chain(14, branch = 1, fork = 4)) }
        assertTrue(d.flush().allLanded)
        assertTrue("this save stores the pair it took", d.chain!!.contentEquals(chain(12)))
        d.flush(gate = false)
        assertEquals(listOf("ledger 4/3", "blocks", "headers", "gate"), d.last)
    }

    @Test fun `a rebuild above everything judged - headers before the ledger`() {
        val d = Disk(bytes(5)).settled()
        d.note(bytes(5)); d.headers(chain(12, branch = 1, fork = 8)); d.note(bytes(12))
        assertTrue(d.flush().allLanded)
        assertEquals(listOf("blocks", "headers", "gate", "ledger 13/12"), d.last)
    }

    @Test fun `headers that never land keep no ledger back while the chain is the stored one`() {
        val d = Disk(bytes(5))
        d.pending.headersRestored(chain(5))
        d.headersFail = true
        for (at in 6..9) {
            d.headers(chain(at)); d.note(bytes(at))
            assertEquals(CfStateFlush.Outcome(StoreWrite.LANDED, StoreWrite.FAILED), d.flush())
        }
        assertEquals(10L, CfScanLedgerStore.lowestNeeded(d.ledger!!))
    }

    @Test fun `the first headers of a session that are another chain are a rebuild`() {
        for (known in listOf(true, false)) {             // false: nobody said what the session started from
            val d = Disk(bytes(5))
            if (known) d.pending.headersRestored(chain(8))
            d.headers(chain(9, branch = if (known) 1 else 0, fork = 7)); d.note(bytes(9))
            assertTrue(d.flush().allLanded)
            assertEquals(listOf("blocks", "headers", "gate", "ledger 10/9"), d.last)
        }
    }

    @Test fun `a rebuild the newest headers do not show yet - the ledger alone settles it, or the bare one`() {
        for (gate in listOf(true, false)) {
            val d = Disk(bytes(10)).settled()
            d.note(bytes(3))                             // moved back; the new chain's headers are still to come
            d.flush(gate)
            assertEquals(listOf("gate", "ledger 4/3", "blocks", "headers"), d.last)
            assertEquals(3L, CfScanLedgerStore.requested(d.ledger!!))
        }
    }

    @Test fun `a delete ends what the file claimed`() {
        val d = Disk(bytes(10)).settled()
        d.note(bytes(10)); d.epoch++; d.ledger = null
        d.note(bytes(3)); d.headers(chain(12, branch = 1, fork = 4))
        d.flush()
        assertEquals(listOf("blocks", "headers", "gate", "ledger 4/3"), d.last)
    }

    @Test fun `a bare ledger keeps what was surfaced, and is a whole ledger`() {
        val d = Disk(bytes(9, 20, abandonedBelow = 7)).settled()
        d.note(bytes(15, abandonedBelow = 7)); d.headers(chain(20, branch = 1, fork = 16))
        d.flush(gate = false)
        val b = d.ledger!!
        assertEquals(7L, CfScanLedgerStore.abandonedBelow(b))
        assertEquals(1L, CfScanLedgerStore.start(b))
        assertTrue(CfScanLedgerStore.isComplete(b))
    }

    @Test fun `which heights opened`() {
        fun opened(a: ByteArray, b: ByteArray) = CfScanLedgerStore.lowestOpened(a, b)
        assertEquals("a scan under way opens nothing", null, opened(bytes(3, 9, holes = listOf(4, 6)), bytes(5, 12, holes = listOf(6, 11))))
        assertEquals(4L, opened(bytes(9), bytes(3)))
        assertEquals("a hole was never claimed", 5L, opened(bytes(3, 9, holes = listOf(4)), bytes(3)))
        assertEquals(7L, opened(bytes(9), bytes(6, 9, holes = listOf(7))))
        assertEquals(null, opened(ByteArray(3), bytes(3)))
    }

    @Test fun `which headers carry on`() {
        fun carriesOn(a: ByteArray, b: ByteArray) = FilterHeaderStore.carriesOn(b, FilterHeaderStore.tip(a)!!)
        assertTrue(carriesOn(chain(5), chain(5)))
        assertTrue(carriesOn(chain(5), chain(9, branch = 1, fork = 6)))
        assertFalse(carriesOn(chain(5), chain(9, branch = 1, fork = 5)))
        assertFalse(carriesOn(chain(5), chain(4)))
        assertFalse(carriesOn(chain(5), ByteArray(10)))
        val fromSix = chain(9).let { c ->                // a chain anchored on height 5
            ByteBuffer.allocate(46 + 32*4).order(ByteOrder.LITTLE_ENDIAN).putInt(0x46434243).put(1).put(0).putInt(6)
                .put(c, 46 + 32*4, 32).putInt(4).put(c, 46 + 32*5, 32*4).array()
        }
        assertTrue(carriesOn(chain(5), fromSix))
        assertTrue(carriesOn(chain(7), fromSix))
        assertFalse(carriesOn(chain(4), fromSix))
        assertTrue("an empty chain is its anchor", carriesOn(chain(0), chain(3)))
        assertEquals(null, FilterHeaderStore.tip(ByteArray(10)))
    }

    @Test fun `the resume height is the core's`() {
        assertEquals(401L, CfScanLedgerStore.lowestNeeded(bytes(400)))
        assertEquals(900L, CfScanLedgerStore.lowestNeeded(bytes(400, abandonedBelow = 900)))
    }
}
