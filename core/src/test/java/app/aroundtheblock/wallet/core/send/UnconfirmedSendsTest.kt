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
    private var mark = 1_000L
    private var peerHeight = 10_000L
    private var manager: Long? = 7L
    private val sends by lazy { UnconfirmedSends(wallet, marks, { rolledBack!! }, { gate }, { onTip(); UnconfirmedSends.Tip(atTip, tip, mark, peerHeight, manager) }) }
    private var onTip: () -> Unit = {}
    private fun answer(height: Long, txid: String = a) = ReportedConfirmations.keep(marks, txid, height, 0L, 4, 10_000L)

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

    @Test fun `a server's answer hides try again, offers the block check, and survives a restart`() {
        peerHeight = mark + 5   // no headers to fetch: a rescan would be offered if any state offered it here
        hold(a); step(); run(20)
        assertTrue(answer(tip + 5))
        step(); assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, state())
        assertEquals(listOf(Action.CHECK_AGAIN), actions())
        val again = UnconfirmedSends(wallet, SendMarks(pair.first, scope), { emptySet() }, { gate }, { UnconfirmedSends.Tip(false, 0L) })
        again.look(1L)
        assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, again.shown.value[a]?.state)
    }

    /** A stalled wallet can check neither the send nor the answer: it needs the rescan, and still no "Try again". */
    @Test fun `a stalled wallet with an answer is offered the rescan and not try again`() {
        hold(a); step(); answer(2_000L); minutes(20)
        assertEquals(UnconfirmedSendState.CANNOT_CHECK, state())
        assertEquals(listOf(Action.RESCAN), actions())
        assertTrue(sends.shown.value.getValue(a).reported)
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
        assertFalse("no peer to hold it against", keep(990L, peers = 0)); assertFalse("peers that say nothing", keep(990L, peerHeight = 0L))
        assertTrue(marks.read().reported.isEmpty())
        assertTrue(keep(1_020L)); assertTrue("held, beaten for now", keep(990L, held = HeldTx.INVALID))
    }

    @Test fun `an answer counts for 60 blocks at the tip and no more`() {
        hold(a); step(); answer(tip); step()
        run(59); assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, state())
        run(1); assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state()); assertEquals(listOf(Action.TRY_AGAIN), actions())
        val used = marks.read().reported.single()
        answer(tip); answer(tip + 3); step()
        assertEquals("nothing more is written for it", used, marks.read().reported.single())
        assertEquals("its time is up, whatever height comes next", UnconfirmedSendState.NOT_CONFIRMED, state())
        assertNull("Try again itself asks the same", marks.read().reportedHeight(a))
    }

    @Test fun `answers that keep changing share one send's time`() {
        hold(a); step()
        repeat(12) { i -> answer(9_000L + i); run(5) }
        assertEquals(UnconfirmedSendState.NOT_CONFIRMED, state())
        hold(b); answer(9_000L, b); step()
        assertEquals("another send has its own", UnconfirmedSendState.REPORTED_CONFIRMED, state(b))
    }

    @Test fun `the time used is kept over a restart`() {
        hold(a); step(); answer(tip); step(); run(55)
        val again = UnconfirmedSends(wallet, SendMarks(pair.first, scope), { emptySet() }, { gate }, { UnconfirmedSends.Tip(true, tip) })
        fun more(n: Int) = repeat(n) { tip++; now += 10_000L; again.look(now) }
        more(1); assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, again.shown.value[a]?.state)
        more(5); assertNull("5 more and it is over", again.shown.value[a])
    }

    @Test fun `a stalled wallet charges the time it was open instead of blocks`() {
        hold(a); step(); answer(9_000L); minutes(20)
        assertEquals(listOf(Action.RESCAN), actions())
        minutes(14); assertEquals(listOf(Action.RESCAN), actions())
        minutes(60, open = false); assertEquals("not while closed", listOf(Action.RESCAN), actions())
        minutes(2); assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN), actions())
    }

    @Test fun `an answer is held against the peers again at each look`() {
        hold(a); step(); answer(9_000L)
        peerHeight = 0L; step(); assertEquals("no peer says anything", UnconfirmedSendState.REPORTED_CONFIRMED, state())
        peerHeight = 8_980L; step(); assertEquals(UnconfirmedSendState.REPORTED_CONFIRMED, state())
        peerHeight = 8_979L; step(); assertNull(state())
        peerHeight = 10_000L; step(); assertNull("set aside for good", state())
    }

    @Test fun `an answer goes when the wallet has the height or no longer holds the send, not when it cannot say`() {
        marks.noteReported(a, 50L, 1L)
        wallet.held[a] = HeldTx.UNKNOWN; step(); assertEquals(1, marks.read().reported.size)
        wallet.held[a] = HeldTx.INVALID; step(); assertEquals(1, marks.read().reported.size)
        wallet.held[a] = 50L; step(); assertTrue(marks.read().reported.isEmpty())
        marks.noteReported(b, 50L, 1L); step(); assertTrue("not held", marks.read().reported.isEmpty())
    }

    @Test fun `check again hands the kept height to the core, and only when the core can use it`() {
        val asked = mutableListOf<String>(); var core = ReportedConfirmations.RECHECKING
        fun check(height: Long?, peers: Int = 3, mark: Long = 100L) =
            ReportedConfirmations.checkAgain(a, { if (it == a) height else null }, { peers }, { mark }, { t, h -> asked += "$t $h"; core }, held = { 0L })
        assertEquals(ReportedConfirmations.Check.NO_ANSWER, check(null))
        assertEquals(ReportedConfirmations.Check.NO_PEER, check(90L, peers = 0))
        assertEquals(ReportedConfirmations.Check.NOT_REACHED, check(101L))
        assertTrue(asked.isEmpty())
        assertEquals(ReportedConfirmations.Check.ASKED, check(100L)); assertEquals(listOf("$a 100"), asked)
        core = ReportedConfirmations.REFUSED; assertEquals("the core's own answer", ReportedConfirmations.Check.NOT_ON_CHAIN, check(100L))
        fun checkHeld(now: Long) = ReportedConfirmations.checkAgain(a, { 100L }, { 3 }, { 100L }, { _, _ -> ReportedConfirmations.REFUSED }, held = { now })
        assertEquals("confirmed since the tap: nothing about the server", ReportedConfirmations.Check.CONFIRMED, checkHeld(100L))
        assertEquals("gone since the tap: nothing either", ReportedConfirmations.Check.NO_ANSWER, checkHeld(HeldTx.NOT_HELD))
        assertEquals(ReportedConfirmations.Check.NO_ANSWER, checkHeld(HeldTx.UNKNOWN))
        assertEquals("still pending: then it is the server's block", ReportedConfirmations.Check.NOT_ON_CHAIN, checkHeld(0L))
        core = ReportedConfirmations.UNPROVABLE; assertEquals(ReportedConfirmations.Check.UNPROVABLE, check(100L))
        core = ReportedConfirmations.NOT_ASKED; assertEquals(ReportedConfirmations.Check.NO_ANSWER, check(100L))
        core = ReportedConfirmations.TAKEN; assertEquals(ReportedConfirmations.Check.ASKED, check(100L))
    }

    // ── the rescan ──

    private fun start(peers: Int = 3, marks: List<Long> = listOf(1_000L, 400L), running: Boolean = false): Pair<Rescan.Start, List<String>> {
        val log = mutableListOf<String>(); val reads = marks.iterator()
        return Rescan.start({ peers }, { reads.next() }, { running }, { log += "rescan" }, { log += "reconnect" }, { log += "from $it" }) to log
    }

    @Test fun `a rescan is called started only when the mark went down`() {
        assertEquals(Rescan.Start.STARTED to listOf("rescan", "from 1000"), start())
        assertEquals(Rescan.Start.NOT_STARTED to listOf("rescan"), start(marks = listOf(1_000L, 1_000L)))
        assertEquals(Rescan.Start.NOT_STARTED to listOf("rescan"), start(marks = listOf(1_000L, 1_001L)))
        assertEquals(Rescan.Start.NOT_CONNECTED to listOf("reconnect"), start(peers = 0))
        assertEquals(Rescan.Start.ALREADY_RUNNING to emptyList<String>(), start(running = true))
    }

    @Test fun `while a rescan runs it is shown with what is left, and no other is offered`() {
        hold(a); step(); minutes(20); assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN), actions())
        assertNull(sends.shown.value.getValue(a).headersLeft)
        atTip = false; mark = 200L; sends.rescanStarted(1_000L, manager, now); step()
        assertEquals(9_800L, sends.shown.value.getValue(a).headersLeft); assertEquals(listOf(Action.TRY_AGAIN), actions())
        assertTrue(sends.fetchingHeaders(now))
        repeat(20) { mark += 30; step() }; assertTrue("climbing", sends.fetchingHeaders(now)); assertEquals(listOf(Action.TRY_AGAIN), actions())
        mark = 1_000L; step(); minutes(3)
        assertFalse("back where it stood, and no longer climbing", sends.fetchingHeaders(now))
        assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN), actions())
    }

    @Test fun `a tip that climbs needs no rescan, and one that stands still below the peers does`() {
        hold(a); atTip = false; step()
        repeat(21 * 6) { mark += 10; step() }
        assertEquals(UnconfirmedSendState.CANNOT_CHECK, state()); assertEquals(listOf(Action.TRY_AGAIN), actions())
        assertEquals(10_000L - mark, sends.shown.value.getValue(a).headersLeft)
        minutes(3); assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN), actions()); assertNull(sends.shown.value.getValue(a).headersLeft)
    }

    @Test fun `a rescan ends at the tip, on another manager, or when its headers stop`() {
        fun begin() { hold(a); peerHeight = 0L; atTip = false; mark = 200L; manager = 7L; sends.rescanStarted(1_000L, manager, now); step(); assertTrue(sends.fetchingHeaders(now)) }
        begin(); atTip = true; step(); assertFalse("at the tip", sends.fetchingHeaders(now))
        begin(); manager = 8L; step(); assertFalse("another manager", sends.fetchingHeaders(now))
        begin(); manager = null; step(); assertFalse("a manager that cannot be named", sends.fetchingHeaders(now))
        begin(); minutes(5); assertTrue("five minutes still", sends.fetchingHeaders(now)); minutes(1); assertFalse("then it has stopped", sends.fetchingHeaders(now))
    }

    @Test fun `the paced convoy holding its headers while the scan moves is not stuck`() {
        hold(a); atTip = false; mark = 5_000L; step()
        repeat(13) { tip += 10; step() }   // the scan moves, the headers wait for it
        assertEquals(10_000L - mark, sends.shown.value[a]?.headersLeft ?: (10_000L - mark))
        assertTrue(sends.fetchingHeaders(now))
        repeat(13) { step() }; assertFalse("neither moved for two minutes", sends.fetchingHeaders(now))
    }

    @Test fun `the headers a rescan fetches`() {
        assertEquals(900L, HeaderClimb.rescanHeaders(100L, 1_000L))
        assertEquals(0L, HeaderClimb.rescanHeaders(0L, 1_000L)); assertEquals(0L, HeaderClimb.rescanHeaders(100L, 0L))
    }

    @Test fun `a second look while one is under way does nothing`() {
        hold(a); var looks = 0
        onTip = { looks++; if (looks == 1) sends.look(now) }
        step(); assertEquals(1, looks)
        step(); assertEquals("and the next one runs", 2, looks)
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
        fun tip(frontier: Long, peers: Int = 2) = UnconfirmedSends.Tip.of(true, 100L, frontier, 99L, peers, 120L, 3L)
        assertEquals(UnconfirmedSends.Tip(true, 95L, 99L, 120L, 3L), tip(96L))
        assertEquals(UnconfirmedSends.Tip(true, 100L, 99L, 120L, 3L), tip(101L))
        assertFalse(tip(0L).atTip)
        assertEquals("without a peer its height is nobody's", 0L, tip(101L, peers = 0).peerHeight)
    }
}
