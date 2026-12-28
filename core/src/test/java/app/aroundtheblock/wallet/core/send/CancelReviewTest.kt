package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.send.CancelSend.State
import app.aroundtheblock.wallet.core.send.CancelSend.Why
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import app.aroundtheblock.wallet.core.sync.FakeSharedPreferences
import app.aroundtheblock.wallet.core.wallets.WalletScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** TX-QUEUE PR 8, the independent review's findings: each one driven to the answer it must give. */
class CancelReviewTest {

    @After fun reset() { SpendPreflight.clear(); app.aroundtheblock.wallet.core.WipeGuard.resetForTest() }

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val pair by lazy { filePrefsContext(tmp.newFolder()) }
    private val ctx: Context get() = pair.first
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private val marks by lazy { prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", "me"); SendMarks(ctx, scope) }

    private val x = tx('a'); private val y = tx('b'); private val c = tx('c'); private val coin = "${tx('9')}|0"
    private val wallet = FakeWalletSends().apply { row(x, sent = 10_000L, received = 2_000L); held[x] = 0L; spends[x] = listOf(coin) }
    private val send = Mark(Kind.NOTE, x, SendMarks.What.DGB, 7_900L, "dgb1qpayee", inputs = setOf(coin))

    /** The core as `BRWalletCancelPlan` answers: ASSETS_NOT_DETECTED unless the platform says the pass ran (BRWallet.c). */
    private inner class Core : CancelSend.Native {
        var mark = 1_000L
        override fun plan(txid: String, assetsHeld: Boolean) =
            longArrayOf((if (assetsHeld) Why.OK else Why.ASSETS_NOT_DETECTED).code.toLong(), 1, 8_000, 110, 110, 7_890, 0)
        override fun later(txid: String, assetsHeld: Boolean) = arrayOf<String>()
        override fun cancel(txid: String, fee: Long, amount: Long, later: Array<String>, assetsHeld: Boolean, result: IntArray, removed: Array<String?>): ByteArray? {
            if (!assetsHeld) { result[0] = Why.ASSETS_NOT_DETECTED.code; return null }
            wallet.held[txid] = HeldTx.NOT_HELD
            wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
            result[0] = 0; return c.toByteArray()
        }
        override fun txidOf(signedTx: ByteArray) = String(signedTx)
        override fun fetch(txid: String) = if (wallet.held[txid] == 0L) txid.toByteArray() else null
        override fun verifiedMark() = mark
    }
    private val core = Core()

    private inner class Saver(var answer: WalletTxPersister.Result = WalletTxPersister.Result.WRITTEN) : SendOrder.Saver {
        override fun <T> withSaveLock(block: () -> T) = block()
        override fun save() = answer
        override fun saveInFlight(txid: String, signedTx: ByteArray) = true
        override fun clearInFlight() = true
        override fun inFlightMayReplace(txid: String) = true
        override fun noteIntent(txid: String) = true
        override fun dropIntent(txid: String) = true
        override fun letGo(txid: String) = marks.blocksRepublish(txid)
    }
    private val saver = Saver()
    private val order = object : SendOrder.Native {
        override fun txidOf(signedTx: ByteArray) = String(signedTx)
        override fun registerSend(signedTx: ByteArray) = SendOrder.HELD
        override fun removeTransaction(txid: String) = true
        override fun mayHold(txid: String) = HeldTx.mayHold(wallet.heldHeight(txid))
        override fun holdsValid(txid: String) = HeldTx.heldValid(wallet.heldHeight(txid))
        override fun strandedGroup(txid: String, planned: Collection<String>) = StrandedGroup(StrandedGroup.ADDED, listOf(StrandedGroup.Step(txid, true)))
    }
    private val records by lazy { CancelSend.Records.Of(OutgoingTxStore(ctx, scope)) }
    private val published = mutableListOf<String>()
    private fun run(plan: CancelSend.Plan, assets: Boolean) = CancelSend.run(plan, assets, scope, wallet, saver, marks, records, { emptySet() },
        core, order, { false }, 5L) { published += String(it); String(it) }
    private fun tend(overLimit: Boolean = false) = CancelSend.tend(wallet, marks, records, saver, false, { null }, core, order, { false }, 6L,
        { published += String(it); String(it) }, { overLimit })
    private fun state(e: SendMarks.Cancel, mark: Long = 1_000L, acked: Boolean = false) =
        CancelSend.stateOf(e, wallet::heldHeight, CancelSend.deepSpends(wallet, mark), mark, null, acked)

    // ── H1: from the gate's state to the core's answer ──

    @Test fun `with the send gate waiting on the send, the cancel preflight runs the pass and the core makes the cancel`() = runBlocking {
        var passes = 0
        SpendPreflight.install { passes++ }
        // As AccountScan.installSendGate installs them: the send gate refuses while it waits; the cancel asks the scan only.
        val gate: () -> SendGate.State = { SendGate.State.Waiting(x, 0) }
        SpendPreflight.installSendGate { gate() is SendGate.State.Open }
        SpendPreflight.installCancelGate { true }
        assertFalse("the send gate's preflight never runs the pass here", SpendPreflight.completed())
        assertEquals(0, passes)
        val assets = CancelPreflight.run()
        assertTrue(assets); assertEquals(1, passes); assertTrue(CancelPreflight.held)
        assertEquals("the offer asks the same answer", Why.OK, CancelSend.offer(x, marks.read(), native = core))
        val ready = CancelSend.prepare(x, assets, marks.read(), wallet, { null }, core) as CancelSend.Prepared.Ready
        assertTrue(run(ready.plan, assets) is CancelSend.Outcome.Sent)
        assertEquals(listOf(c), published)
        // Without the pass the core refuses, and the offer shows no button.
        assertEquals(Why.ASSETS_NOT_DETECTED, CancelSend.offer(y, assetsHeld = false, native = core))
        // An owed account scan refuses the cancel's preflight, and so the cancel.
        SpendPreflight.installCancelGate { false }
        assertFalse(CancelPreflight.run()); assertFalse(CancelPreflight.held)
    }

    @Test fun `the process installs the cancel's gate as the account scan's rule alone`() {
        val src = java.io.File("src/main/java/app/aroundtheblock/wallet/core/sync/AccountScan.kt").readText()
        assertTrue(src.contains("SpendPreflight.installSendGate { sendAllowed(app, loadedBits = loadedBits) && sendGateOpen() }"))
        assertTrue(src.contains("SpendPreflight.installCancelGate { sendAllowed(app, loadedBits = loadedBits) }"))
    }

    @Test fun `a cancel is never offered as cancellable, so the reconcile screen removes what cannot be cancelled`() {
        marks.putCancel(y, SendMarks.Cancel(Mark(Kind.NOTE, y, inputs = setOf("q|0")), cancelTxid = c, saved = true))
        assertEquals(Why.IS_CANCEL, CancelSend.offer(c, marks.read(), true, core))
        assertEquals(Why.OK, CancelSend.offer(x, marks.read(), true, core))
    }

    // ── M1: a cancel lost to a crash holds the send back and asks ──

    @Test fun `a cancel that did not complete holds the send back and offers Try again or Cancel again`() {
        // The process died after the mark, before the save landed: the next start finds X and the mark.
        marks.putCancel(x, SendMarks.Cancel(send))
        tend()
        val e = marks.read().cancelOf(x)!!
        assertTrue(e.interrupted)
        assertEquals(State.INTERRUPTED, state(e))
        // Not republished by the sweep or the order's own publish.
        val rb = RolledBackSends(FakeSharedPreferences())
        assertEquals(SendOrder.Republish.MARKED, SendOrder.republishStranded(x, saver, rb, order, fetch = { it.toByteArray() }, publish = { true }))
        // The notice, and the two ways.
        assertEquals(listOf(SendNotice.Interrupted(e.send)), SendNotices.owed(marks.read(), emptyList(), { HeldTx.stateOf(wallet.heldHeight(it)) }))
        assertEquals(listOf(Action.TRY_AGAIN, Action.CANCEL), UnconfirmedSends.interruptedActions(Why.OK, reported = false))
        assertEquals(listOf(Action.TRY_AGAIN), UnconfirmedSends.interruptedActions(Why.NO_QUALIFYING_INPUT, reported = false))
        // Try again: the user chose to send it; the note goes and the send goes out.
        assertEquals(TryAgain.Result.SENT, TryAgain.run(x, saver, rb, { false }, { 4 }, order, { it.toByteArray() }, { published += String(it); true }, marks::releaseInterrupted))
        assertNull(marks.read().cancelOf(x)); assertEquals(listOf(x), published)
    }

    @Test fun `Cancel again after an interrupted cancel makes a new one`() {
        marks.putCancel(x, SendMarks.Cancel(send, interrupted = true))
        val ready = CancelSend.prepare(x, true, marks.read(), wallet, { null }, core) as CancelSend.Prepared.Ready
        assertEquals(c, (run(ready.plan, true) as CancelSend.Outcome.Sent).cancelTxid)
        assertFalse(marks.read().cancelOf(x)!!.interrupted)
    }

    @Test fun `a refusal the user was told about leaves no note, the start's interruption does`() {
        assertNull(SendMarks.Cancel(send).notMade(toldUser = true))
        assertTrue(SendMarks.Cancel(send).notMade(toldUser = false)!!.interrupted)
        // M11: an earlier saved cancel comes back, whoever was told what.
        val earlier = SendMarks.Cancel(send, cancelTxid = y, earlier = c).notMade(toldUser = false)!!
        assertEquals(c to true, earlier.cancelTxid to earlier.saved); assertFalse(earlier.interrupted)
        marks.putCancel(x, SendMarks.Cancel(send, cancelTxid = y, earlier = c))
        tend()
        assertEquals(c to true, marks.read().cancelOf(x)!!.let { it.cancelTxid to it.saved })
    }

    // ── M2: the survivors ──

    private fun candidate(id: String, spends: List<String>, outs: Int = 1, sent: Long = 8_000L, received: Long = 7_890L) {
        wallet.row(id, sent = sent, received = received, fee = "110"); wallet.held[id] = 0L; wallet.spends[id] = spends
        wallet.outs[id] = List(outs) { "$it|1|00" }
    }

    @Test fun `ADOPT takes only a transaction with one output, spending only the send's coins, and only one`() {
        wallet.held[x] = HeldTx.NOT_HELD
        candidate(c, listOf(coin), outs = 2)
        assertNull("M8: two outputs", CancelSend.findCancel(wallet, setOf(coin), setOf(x)))
        wallet.outs[c] = listOf("0|1|00")
        assertEquals(c, CancelSend.findCancel(wallet, setOf(coin), setOf(x)))
        wallet.spends[c] = listOf(coin, "${tx('8')}|0")
        assertNull("M9: a coin the send did not spend", CancelSend.findCancel(wallet, setOf(coin), setOf(x)))
        wallet.spends[c] = listOf(coin)
        candidate(y, listOf(coin))
        assertNull("M10: two candidates", CancelSend.findCancel(wallet, setOf(coin), setOf(x)))
    }

    @Test fun `a cancel whose height cannot be read decides nothing (M33)`() {
        wallet.held[x] = HeldTx.NOT_HELD; wallet.held[c] = HeldTx.UNKNOWN
        assertEquals(State.UNKNOWN, state(SendMarks.Cancel(send, cancelTxid = c, saved = true)))
    }

    @Test fun `a lost cancel is settled only once its card was cleared (M28), and clearing it is kept (M20)`() {
        wallet.held[x] = 990L; wallet.held[c] = HeldTx.NOT_HELD
        val e = SendMarks.Cancel(send, cancelTxid = c, saved = true)
        assertEquals(State.LOST, state(e, mark = 995L, acked = false))
        assertEquals(State.LOST_SETTLED, state(e, mark = 995L, acked = true))
        assertEquals(State.LOST, state(e, mark = 991L, acked = true))
        marks.putCancel(x, e)
        val held: (String) -> HeldTx.State = { HeldTx.stateOf(wallet.heldHeight(it)) }
        val lost = SendNotices.owed(marks.read(), emptyList(), held, { wallet.heldHeight(it) > 0 }).single()
        assertTrue(lost is SendNotice.Lost)
        assertTrue(SendNotices.clearCard(ctx, scope, lost))
        assertTrue(marks.read().lostAcknowledged(x))
        assertEquals(emptyList<SendNotice>(), SendNotices.owed(marks.read(), emptyList(), held, { wallet.heldHeight(it) > 0 }))
    }

    @Test fun `a send in a block is LOST even when another spend of its coins looks deep (M3)`() {
        wallet.held[x] = 990L
        val deep = mapOf(coin to setOf(y))
        assertEquals(State.LOST, CancelSend.stateOf(SendMarks.Cancel(send, cancelTxid = c, saved = true), wallet::heldHeight, deep, 1_000L, null, false))
    }

    @Test fun `the in-flight record holds a cancel only in place of a send it replaces (M44)`() {
        val native = object : InFlightSend.Native {
            var held = 0L
            override fun heldHeight(txid: String) = held
            override fun place(signedTx: ByteArray, timestampSec: Long) = -1
            override fun verifiedMark() = 1_000L
        }
        val stored = InFlightSend.Record(y, byteArrayOf(1), 1L)
        assertTrue(InFlightSend.mayReplaceWithCancel(null, setOf(x), InFlightSend.Placement.NONE, native))
        assertTrue(InFlightSend.mayReplaceWithCancel(InFlightSend.Record(x, byteArrayOf(1), 1L), setOf(x), InFlightSend.Placement.PLACED, native))
        assertFalse("another send still confirming", InFlightSend.mayReplaceWithCancel(stored, setOf(x), InFlightSend.Placement.PLACED, native))
        assertFalse("not placed", InFlightSend.mayReplaceWithCancel(stored, setOf(x), InFlightSend.Placement.PENDING, native))
        native.held = HeldTx.NOT_HELD
        assertTrue("that send is gone", InFlightSend.mayReplaceWithCancel(stored, setOf(x), InFlightSend.Placement.PLACED, native))
    }

    // ── L4: over the limit the stopped send stays out after its card is cleared ──

    @Test fun `clearing the cancelled card keeps the mark while a frozen checkpoint could bring the send back`() {
        marks.putCancel(x, null, add = listOf(send.copy(kind = Kind.CANCELLED)))
        val card = SendNotices.owed(marks.read(), emptyList(), { HeldTx.State.NOT_HELD }).single()
        assertTrue(SendNotices.clearCard(ctx, scope, card))
        assertEquals(emptyList<SendNotice>(), SendNotices.owed(marks.read(), emptyList(), { HeldTx.State.NOT_HELD }))
        // Frozen checkpoint brought it back: the mark stays, so nothing republishes it.
        wallet.held[x] = 0L
        tend(overLimit = true)
        assertTrue(marks.read().blocksRepublish(x))
        // N4: below the limit too, the mark stays while the wallet still holds the send.
        tend(overLimit = false)
        assertTrue(marks.read().has(Kind.CANCELLED, x))
        wallet.held[x] = HeldTx.NOT_HELD
        tend(overLimit = true)
        assertTrue("above the limit it may come back at the next load", marks.read().has(Kind.CANCELLED, x))
        tend(overLimit = false)
        assertFalse(marks.read().has(Kind.CANCELLED, x))
    }

    // ── L6 and the way out of ONE_OF_TWO ──

    @Test fun `"Cannot check yet" offers Cancel only on a send seen long enough, and a lost saved cancel keeps a way out`() {
        assertFalse(UnconfirmedSends.cancelOffered(UnconfirmedSendState.CANNOT_CHECK, Why.OK, false, false, false, oldEnough = false))
        assertTrue(UnconfirmedSends.cancelOffered(UnconfirmedSendState.CANNOT_CHECK, Why.OK, false, false, false, oldEnough = true))
        assertTrue(UnconfirmedSends.cancelOffered(UnconfirmedSendState.NOT_CONFIRMED, Why.OK, false, false, false, oldEnough = false))
        assertTrue(UnconfirmedSends.cancelOffered(UnconfirmedSendState.CANNOT_CHECK, Why.OK, false, blocked = true, oneOfTwo = true, oldEnough = true))
    }
}
