package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.OutgoingTxStore.SweepAttempts
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.service.StrandedSendSelector.Action
import app.aroundtheblock.wallet.service.StrandedSendSelector.HOLD_MS
import app.aroundtheblock.wallet.service.StrandedSendSelector.MAX_ATTEMPTS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stranded-send sweep's selection (TX-QUEUE PR 5, design 6.7), from what the wallet answers for each txid.
 * It used to read the wallet's 100 newest rows: a send a full list lacked was "confirmed long ago", and one a
 * short list lacked was given up after three tries, so a wallet rebuilding its history settled the only evidence
 * of a live payment within minutes. A confirmed send is still never re-published (Note 8, 2026-09-26).
 */
class StrandedSendSelectorTest {

    private val a = "a".repeat(64); private val b = "b".repeat(64); private val c = "c".repeat(64)
    private val now = 1_790_000_000_000L

    private fun action(
        held: Long, tip: Boolean = true, tries: Int = 0, lastMs: Long = now - 90_000L,
        missing: Boolean = false, waits: Boolean = false,
    ) = StrandedSendSelector.select(
        listOf(a), { held }, { SweepAttempts(tries, lastMs) }, now, tip, if (missing) setOf(a) else emptySet(), { waits },
    ).single().action

    @Test fun `a send held at a height is settled, at the tip or not, marked missing or not`() {
        for (tip in listOf(true, false)) for (missing in listOf(true, false)) {
            assertEquals(Action.SETTLE_CONFIRMED, action(24_082_399L, tip = tip, missing = missing, tries = 9, waits = true))
        }
        val d = StrandedSendSelector.select(listOf(a), { 24_082_399L }, { SweepAttempts.NONE }, now, true).single()
        assertEquals(24_082_399L, d.height)
        assertTrue(d.settles)
    }

    @Test fun `an unconfirmed send is tried three times, held an hour, then tried again`() {
        for (tries in 0 until MAX_ATTEMPTS) assertEquals(Action.REPUBLISH, action(0L, tip = false, tries = tries))
        assertEquals(Action.HOLD, action(0L, tries = MAX_ATTEMPTS))
        assertEquals(Action.REPUBLISH, action(0L, tries = MAX_ATTEMPTS, lastMs = now - HOLD_MS))
    }

    @Test fun `a send the wallet lacks is left exactly as it is until the history is complete and at the tip`() {
        for (tries in 0..MAX_ATTEMPTS + 3) assertEquals("try $tries", Action.WAIT, action(HeldTx.NOT_HELD, tip = false, tries = tries))
        assertEquals(Action.MARK_MISSING, action(HeldTx.NOT_HELD))
        assertFalse(StrandedSendSelector.Decision(a, Action.MARK_MISSING).settles)
    }

    @Test fun `a send that may still come to be held waits, even at the tip`() {
        assertEquals(Action.WAIT, action(HeldTx.NOT_HELD, waits = true))
        // Held: decided as any other.
        assertEquals(Action.REPUBLISH, action(0L, waits = true))
    }

    @Test fun `a missing send that is held again is examined, never published, and settled at a height`() {
        for (held in listOf(HeldTx.NOT_HELD, HeldTx.UNKNOWN)) assertEquals("$held", Action.WAIT, action(held, missing = true))
        for (held in listOf(HeldTx.INVALID, 0L)) for (tries in listOf(0, MAX_ATTEMPTS)) {
            assertEquals("$held", Action.EXAMINE, action(held, missing = true, tries = tries))
        }
        assertEquals(Action.SETTLE_CONFIRMED, action(5L, missing = true))
    }

    @Test fun `an invalid send is examined at every sweep and never published`() {
        assertEquals(Action.EXAMINE, action(HeldTx.INVALID))
        assertEquals(Action.EXAMINE, action(HeldTx.INVALID, tip = false, tries = MAX_ATTEMPTS))
    }

    @Test fun `a wallet that cannot be asked decides nothing`() {
        assertEquals(Action.WAIT, action(HeldTx.UNKNOWN))
        assertEquals(Action.WAIT, StrandedSendSelector.select(listOf(a), { error("no wallet") }, { SweepAttempts.NONE }, now, true).single().action)
    }

    @Test fun `one decision per send, in txid order`() {
        val held = mapOf(a to 0L, b to 5L, c to HeldTx.NOT_HELD)
        assertEquals(
            listOf(a to Action.REPUBLISH, b to Action.SETTLE_CONFIRMED, c to Action.MARK_MISSING),
            StrandedSendSelector.select(listOf(c, a, b, a), held::getValue, { SweepAttempts.NONE }, now, true).map { it.txid to it.action },
        )
    }
}
