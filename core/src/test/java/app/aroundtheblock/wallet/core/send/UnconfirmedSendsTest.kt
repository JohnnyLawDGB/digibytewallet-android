package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.reconcile.PendingTx
import app.aroundtheblock.wallet.core.reconcile.TxConfirmation
import app.aroundtheblock.wallet.core.reconcile.confirmEach
import app.aroundtheblock.wallet.core.reconcile.pendingOf
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import app.aroundtheblock.wallet.core.wallets.WalletScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** TX-QUEUE PR 7 (design 6.2): the states of a send with no confirmation, their two clocks, and the endpoint's answer. */
class UnconfirmedSendsTest {

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val pair by lazy { filePrefsContext(tmp.newFolder()) }
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private val marks by lazy { prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", "me"); SendMarks(pair.first, scope) }

    private val a = tx('a'); private val b = tx('b')
    private val wallet = FakeWalletSends()
    private var atTip = true
    private var tip = 1_000L
    private var now = 0L
    private var gate: SendGate.State = SendGate.State.Waiting(a, 0)
    private var rolledBack: Set<String>? = emptySet()
    private val sends by lazy { UnconfirmedSends(wallet, marks, { rolledBack!! }, { gate }, { UnconfirmedSends.Tip(atTip, tip) }) }

    private fun hold(txid: String, sent: Long = 1_000L) { wallet.row(txid, sent = sent); wallet.held[txid] = 0L }
    private fun state(txid: String = a) = sends.shown.value[txid]?.state
    private fun actions(txid: String = a) = sends.shown.value[txid]?.actions

    /** The app, open or not, looking every 10 s while [blocks] blocks arrive, one per look. */
    private fun run(blocks: Int, open: Boolean = true) = repeat(blocks) { tip++; step(open) }
    private fun step(open: Boolean = true, ms: Long = 10_000L) { now += ms; sends.look(now); sends.tick(now, open) }
    private fun minutes(n: Int, open: Boolean = true) = repeat(n * 6) { step(open) }

    // ── "Not confirmed yet" ──

    @Test fun `a send with no record is late after 20 blocks at the tip, and not one block sooner`() {
        hold(a); step()
        run(19); assertNull(state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
        assertEquals(listOf(Action.TRY_AGAIN), actions())
    }

    @Test fun `each send counts from when it was first seen`() {
        hold(a); step(); run(15)
        hold(b); step(); run(5)
        assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state(a)); assertNull(state(b))
        run(15); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state(b))
    }

    @Test fun `behind the tip nothing is late, and the count starts again at the tip`() {
        hold(a); step(); run(19)
        atTip = false; run(50); assertNull(state())
        atTip = true; run(20); assertNull("the block that reached the tip was counted", state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
    }

    @Test fun `blocks caught up after a pause or in a burst are not blocks at the tip`() {
        hold(a); step(); run(15)
        tip += 5; step(ms = 8 * 3_600_000L)          // frozen, then thawed still reading "at the tip"
        run(19); assertNull(state())
        tip += 11; step(); run(19); assertNull("a burst counted", state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
    }

    @Test fun `a reorg's blocks are counted once`() {
        hold(a); step(); run(10)
        tip -= 3; step(); run(3); run(9); assertNull(state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
    }

    @Test fun `a height, a conflict or a receive is not an unconfirmed send`() {
        hold(a); hold(b, sent = 0L); step(); run(25)
        assertEquals(setOf(a), sends.shown.value.keys)
        wallet.held[a] = HeldTx.INVALID; step(); assertNull(state())
        wallet.held[a] = 0L; step(); assertNull("it counts anew", state())
        run(20); wallet.held[a] = 1_010L; gate = SendGate.State.Open; step(); assertNull(state())
    }

    // ── "Cannot check yet" ──

    @Test fun `twenty minutes open with no new block is a wallet that cannot check`() {
        hold(a); step()
        minutes(19); assertNull(state())
        minutes(1); assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
        assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN), actions())
        run(1); assertNull("a block at the tip", state())
    }

    @Test fun `a late send whose wallet then sees no block cannot be checked any more`() {
        hold(a); step(); run(20); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
        minutes(20); assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
        ReportedConfirmations.keep(marks, a, 5_000L, 0L, 0, 0L); step()
        assertEquals("the endpoint's answer stands above both clocks", UnconfirmedSendState.REPORTED_CONFIRMED, state())
    }

    @Test fun `time in the background or frozen is not time the app was open`() {
        hold(a); step()
        minutes(19)
        minutes(60, open = false); step(); assertNull(state())
        step(ms = 8 * 3_600_000L); assertNull("a frozen process read as stalled", state())
        minutes(1); assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
    }

    @Test fun `blocks below the tip do not reset the clock, and a wallet that cannot be asked still runs it`() {
        hold(a); step()
        atTip = false
        repeat(60) { tip += 100; step() }
        repeat(60) { now += 10_000L; sends.tick(now, true) }   // every look is stuck on a lock
        assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
        atTip = true; step(); assertNull("the tip was reached again", state())
    }

    @Test fun `a wallet back at the tip without a new block has still verified nothing`() {
        hold(a); step(); minutes(10)
        atTip = false; step(); atTip = true; step()
        minutes(10); assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
    }

    @Test fun `with no send to check there is no clock`() {
        step(); minutes(30)
        hold(a); step(); minutes(19); assertNull(state())
    }

    // ── "Reported confirmed, not verified" ──

    @Test fun `the endpoint's answer hides try again whatever the clocks say, and survives a restart`() {
        hold(a); step(); run(20)
        assertTrue(ReportedConfirmations.keep(marks, a, tip + 5, held = 0L, peers = 0, peerHeight = 0L))
        step(); assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, state())
        assertEquals(listOf(Action.RESCAN), actions())
        val again = UnconfirmedSends(wallet, SendMarks(pair.first, scope), { emptySet() }, { gate }, { UnconfirmedSends.Tip(false, 0L) })
        again.look(1L)
        assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, again.shown.value[a]?.state)
    }

    @Test fun `the answer is kept before the core is asked, for sends only, whatever the core says`() = runBlocking {
        val log = mutableListOf<String>()
        val list = "$a|-1|1|${Int.MAX_VALUE}|0|10|3\n$b|5|1|${Int.MAX_VALUE}|0|0|5\n${tx('c')}|5|1|77|0|9|5"
        assertEquals(listOf(PendingTx(a, true), PendingTx(b, false)), pendingOf(list))
        val n = confirmEach(pendingOf(list), { TxConfirmation(90L, 1L) }, { t, h -> log += "keep ${t[0]} $h"; error("the store threw") },
            { t, _ -> log += "core ${t[0]}"; false })
        assertEquals(0, n)
        assertEquals(listOf("keep a 90", "core a", "core b"), log)
    }

    @Test fun `answers not worth keeping`() {
        fun keep(height: Long, held: Long = 0L, peers: Int = 4, peerHeight: Long = 1_000L) = ReportedConfirmations.keep(marks, a, height, held, peers, peerHeight)
        assertFalse("not held", keep(990L, held = HeldTx.NOT_HELD)); assertFalse("cannot be asked", keep(990L, held = HeldTx.UNKNOWN))
        assertFalse("has a height", keep(990L, held = 900L)); assertFalse(keep(0L)); assertFalse(keep(InFlightSend.TX_UNCONFIRMED))
        assertFalse("above the peers", keep(1_021L))
        assertTrue(marks.read().reported.isEmpty())
        assertTrue(keep(1_020L)); assertTrue("no peers to compare with", keep(5_000L, peers = 0))
        assertTrue("held, beaten for now", keep(990L, held = HeldTx.INVALID))
    }

    @Test fun `an answer the scan went past is set aside, and the same height does not come back`() {
        hold(a); step()
        ReportedConfirmations.keep(marks, a, tip, 0L, 0, 0L)
        step(); run(19)
        assertEquals("the core may still be asking for that block", UnconfirmedSendState.REPORTED_CONFIRMED, state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
        assertTrue(ReportedConfirmations.keep(marks, a, 1_001L, 0L, 0, 0L)); step()
        assertEquals("another height is news", UnconfirmedSendState.REPORTED_CONFIRMED, state())
    }

    @Test fun `the same height is not kept again once refuted`() {
        marks.noteReported(a, 50L, 1L); marks.refuteReported(marks.read().reported.single())
        marks.noteReported(a, 50L, 2L); assertNull(marks.read().reportedHeight(a))
        assertEquals(1L, marks.read().reported.single().timeMs)
    }

    @Test fun `an answer above what was scanned stands however many blocks pass`() {
        hold(a); step()
        ReportedConfirmations.keep(marks, a, 9_000L, 0L, 0, 0L); step(); run(60)
        assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, state())
    }

    @Test fun `an answer goes when the wallet has the height or no longer holds the send, not when it cannot say`() {
        marks.noteReported(a, 50L, 1L)
        wallet.held[a] = HeldTx.UNKNOWN; step(); assertEquals(1, marks.read().reported.size)
        wallet.held[a] = HeldTx.INVALID; step(); assertEquals(1, marks.read().reported.size)
        wallet.held[a] = 50L; step(); assertTrue(marks.read().reported.isEmpty())
        marks.noteReported(b, 50L, 1L); step(); assertTrue("not held", marks.read().reported.isEmpty())
    }

    @Test fun `an answer that cannot be read stops a republish, and another wallet's is not shown`() {
        marks.noteReported(a, 50L, 1L)
        prefs("dgb_send_marks").edit().putString("reported.$b", "1|x|1|").commit()
        assertTrue(marks.blocksRepublish(b)); assertFalse(marks.blocksRepublish(a))
        prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", "other")
        assertTrue(SendMarks(pair.first, scope).read().reported.isEmpty())
    }

    // ── the rest ──

    @Test fun `try again is not offered where it would be refused`() {
        hold(a); step(); run(20)
        rolledBack = setOf(a); step(); assertEquals(emptyList<Action>(), actions())
        rolledBack = null; step(); assertEquals("marks that cannot be read", emptyList<Action>(), actions())
        rolledBack = emptySet(); marks.add(listOf(SendMarks.Mark(SendMarks.Kind.REMOVED, a))); step()
        assertEquals(emptyList<Action>(), actions())
        assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
    }

    @Test fun `a missing send held again gets try again from the wallet's own copy`() {
        marks.add(listOf(SendMarks.Mark(SendMarks.Kind.NOTE, a)))
        hold(a); step(); run(20)
        assertEquals(listOf(Action.TRY_AGAIN), actions())
    }

    @Test fun `a send in a block that reads 0 is catching up, with nothing to press`() {
        wallet.row(a, height = 990L); wallet.held[a] = 990L
        step(); assertEquals(UnconfirmedSendState.CATCHING_UP, state()); assertEquals(emptyList<Action>(), actions())
        gate = SendGate.State.Waiting(a, 1); step(); assertNull("it has a count again", state())
    }

    @Test fun `a list that cannot be read changes nothing`() {
        hold(a); step(); run(20)
        wallet.list = null; step(); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
    }

    @Test fun `a block counts once it is scanned, not when its header arrives`() {
        assertEquals(UnconfirmedSends.Tip(true, 95L), UnconfirmedSends.Tip.of(true, 100L, 96L))
        assertEquals(UnconfirmedSends.Tip(true, 100L), UnconfirmedSends.Tip.of(true, 100L, 101L))
        assertFalse(UnconfirmedSends.Tip.of(true, 100L, 0L).atTip)
    }
}
