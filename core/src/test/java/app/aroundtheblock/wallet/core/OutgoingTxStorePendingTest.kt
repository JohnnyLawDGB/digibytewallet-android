package app.aroundtheblock.wallet.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The store's two views of its keys: every recorded send, and the ones the stranded-send sweep
 * still looks after. A settled send keeps its record (the activity list reads it) but leaves the
 * sweep's set. Pure — the key layout is the contract, no Context needed.
 */
class OutgoingTxStorePendingTest {

    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)

    private val keys = listOf(
        "$a.sent", "$a.fee", "$a.to", "$a.self",
        "$b.sent", "$b.fee", "$b.to", "$b.self", "$b.settled", "$b.sweeps", "$b.sweptAt",
        "$c.sent", "$c.sweeps", "$c.sweptAt",
        "$a.settled".removeSuffix(".settled") + ".sentinel", // a stray key that ends in neither suffix
    )

    @Test fun `every recorded send is listed, settled or not`() {
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys))
    }

    @Test fun `a settled send leaves the pending set but keeps its record`() {
        assertEquals(setOf(a, c), OutgoingTxStore.pendingTxidsOf(keys))
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys))
    }

    @Test fun `a settled mark without a record lists nothing`() {
        assertEquals(emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$b.settled")))
        assertEquals(emptySet<String>(), OutgoingTxStore.recordedTxidsOf(listOf("$b.settled")))
    }

    @Test fun `attempt counters alone are not a record`() {
        assertEquals(emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$c.sweeps", "$c.sweptAt")))
    }

    // ── TX-QUEUE (design 5.6): the send order's intent ────────────────

    @Test fun `an intent is pending for the sweep but is not a record`() {
        val d = "d".repeat(64)
        assertEquals(setOf(a, c, d), OutgoingTxStore.pendingTxidsOf(keys + "$d.intent"))
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys + "$d.intent"))
        assertEquals("a settled intent is not pending", emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$d.intent", "$d.settled")))
    }

    @Test fun `an intent is durable, dropped on a take-back, and settled whole when there is no record`() {
        val ctx = app.aroundtheblock.wallet.core.sync.fakeContext()
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        val store = OutgoingTxStore(ctx, scope)
        assertEquals(true, store.noteIntent(a))
        assertEquals(setOf(a), store.pendingTxids())
        assertEquals(emptySet<String>(), store.allTxids())
        store.dropIntent(a)
        assertEquals(emptySet<String>(), store.pendingTxids())
        // Settled with no record: every key goes, the activity list has nothing to keep.
        store.noteIntent(b)
        store.noteSweepAttempt(b, 1L)
        store.markSettled(b)
        assertEquals(emptySet<String>(), store.pendingTxids())
        assertEquals(0, store.sweepAttempts(b).count)
        // With a record the record stays, and the intent goes.
        store.noteIntent(c)
        store.record(c, sentSats = 5L, feeSats = 1L, toAddress = "D")
        assertEquals(setOf(c), store.pendingTxids())
        store.markSettled(c)
        assertEquals(emptySet<String>(), store.pendingTxids())
        assertEquals(setOf(c), store.allTxids())
    }
}
