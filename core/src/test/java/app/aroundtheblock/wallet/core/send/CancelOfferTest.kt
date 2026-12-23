package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.send.CancelSend.Why
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import app.aroundtheblock.wallet.core.sync.FakeSharedPreferences
import app.aroundtheblock.wallet.core.wallets.WalletScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** TX-QUEUE PR 8: where Cancel is offered, what a row says, the dialog's steps, and a cancel's in-flight record. */
@OptIn(ExperimentalCoroutinesApi::class)
class CancelOfferTest {

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val pair by lazy { filePrefsContext(tmp.newFolder()) }
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private val marks by lazy { prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", "me"); SendMarks(pair.first, scope) }

    private val a = tx('a'); private val c = tx('c')
    private val wallet = FakeWalletSends()
    private var tip = 1_000L
    private var now = 0L
    private var offer: Why? = Why.OK
    private val sends by lazy {
        UnconfirmedSends(wallet, marks, { emptySet() }, { SendGate.State.Waiting(a, 0) }, { UnconfirmedSends.Tip(true, tip, tip, 10_000L) },
            cancelOffer = { offer })
    }
    private fun hold(txid: String) { wallet.row(txid); wallet.held[txid] = 0L }
    private fun step() { now += 10_000L; sends.look(now); sends.tick(now, true) }
    private fun blocks(n: Int) = repeat(n) { tip++; step() }
    private fun shown(t: String = a) = sends.shown.value[t]

    @Test fun `Cancel is offered with Try again after 20 blocks at the tip, and not before`() {
        hold(a); step(); blocks(19)
        assertNull(shown())
        blocks(1)
        assertEquals(listOf(Action.TRY_AGAIN, Action.CANCEL), shown()!!.actions)
    }

    @Test fun `Cannot check yet offers Cancel too`() {
        assertEquals(listOf(Action.TRY_AGAIN, Action.RESCAN, Action.CANCEL),
            UnconfirmedSendState.CANNOT_CHECK.actions(mayPublish = true, reported = false, fetching = false, mayCancel = true))
    }

    @Test fun `a server's answer hides Cancel as it hides Try again, for as long as it counts`() {
        hold(a); step(); blocks(20)
        assertTrue(ReportedConfirmations.keep(marks, a, 990L, 0L, 4, 10_000L))
        step()
        assertEquals(listOf(Action.CHECK_AGAIN), shown()!!.actions)
        assertEquals(emptyList<Action>(), UnconfirmedSendState.NOT_CONFIRMED.actions(true, reported = true, fetching = false, mayCancel = true))
        // PR 7's cap: 60 blocks at the tip, then the answer no longer counts and Cancel comes back.
        blocks(61)
        assertTrue(Action.CANCEL in shown()!!.actions)
    }

    @Test fun `a send that cannot be cancelled says why, with no button`() {
        offer = Why.NO_QUALIFYING_INPUT
        hold(a); step(); blocks(20)
        assertEquals(listOf(Action.TRY_AGAIN), shown()!!.actions)
        assertEquals(Why.NO_QUALIFYING_INPUT, shown()!!.cannotCancel)
        offer = Why.NO_MANAGER   // a moment's refusal: no button and no line
        step()
        assertEquals(listOf(Action.TRY_AGAIN), shown()!!.actions); assertNull(shown()!!.cannotCancel)
    }

    @Test fun `a cancel is never offered a cancel, and its row says what it cancels`() {
        hold(c)
        val about = Mark(Kind.NOTE, a, SendMarks.What.DGB, 5L, "dgb1qp", inputs = setOf("x|0"))
        marks.putCancel(a, SendMarks.Cancel(about, cancelTxid = c, saved = false))
        step()
        assertEquals(UnconfirmedSends.CancelNote.SAVING, shown(c)!!.cancel)
        assertEquals(UnconfirmedSendState.CONFIRMING, shown(c)!!.state)
        marks.putCancel(a, SendMarks.Cancel(about, cancelTxid = c, saved = true))
        step(); blocks(20)
        assertEquals(UnconfirmedSends.CancelNote.CANCELLING, shown(c)!!.cancel)
        assertEquals(about, shown(c)!!.about)
        assertEquals(listOf(Action.TRY_AGAIN), shown(c)!!.actions)
        sends.cancelRefused(c); step()
        assertEquals(UnconfirmedSends.CancelNote.REFUSED, shown(c)!!.cancel)
    }

    @Test fun `a send whose saved cancel was lost is offered a new one only after 20 blocks, and never Try again`() {
        val oneOfTwo = { s: UnconfirmedSendState -> UnconfirmedSends.cancelOffered(s, Why.OK, isCancel = false, blocked = true, oneOfTwo = true) }
        assertTrue(oneOfTwo(UnconfirmedSendState.NOT_CONFIRMED))
        // Review L6 and the way out: from "Cannot check yet" too, once the send is old enough.
        assertFalse(UnconfirmedSends.cancelOffered(UnconfirmedSendState.CANNOT_CHECK, Why.OK, false, true, true, oldEnough = false))
        assertTrue(UnconfirmedSends.cancelOffered(UnconfirmedSendState.CANNOT_CHECK, Why.OK, false, true, true, oldEnough = true))
        assertFalse(oneOfTwo(UnconfirmedSendState.CATCHING_UP))
        assertFalse("blocked otherwise", UnconfirmedSends.cancelOffered(UnconfirmedSendState.NOT_CONFIRMED, Why.OK, false, blocked = true, oneOfTwo = false))
        assertFalse(UnconfirmedSends.cancelOffered(UnconfirmedSendState.NOT_CONFIRMED, Why.OK, isCancel = true, blocked = false, oneOfTwo = false))
        hold(a)
        marks.putCancel(a, SendMarks.Cancel(Mark(Kind.NOTE, a, inputs = setOf("x|0")), cancelTxid = c, saved = true))
        step()
        assertEquals(UnconfirmedSends.CancelNote.ONE_OF_TWO, shown()!!.cancel)
        blocks(20)
        assertEquals(listOf(Action.CANCEL), shown()!!.actions)
    }

    // ── "Try again" and the sweep (PR 7's reviewer: whyNot) ──

    private class Saver(val marks: SendMarks) : SendOrder.Saver {
        override fun <T> withSaveLock(block: () -> T) = block()
        override fun save() = WalletTxPersister.Result.WRITTEN
        override fun saveInFlight(txid: String, signedTx: ByteArray) = true
        override fun clearInFlight() = true
        override fun inFlightMayReplace(txid: String) = true
        override fun noteIntent(txid: String) = true
        override fun dropIntent(txid: String) = true
        override fun letGo(txid: String) = marks.blocksRepublish(txid)
    }
    private val native = object : SendOrder.Native {
        override fun txidOf(signedTx: ByteArray) = String(signedTx)
        override fun registerSend(signedTx: ByteArray) = SendOrder.HELD
        override fun removeTransaction(txid: String) = true
        override fun mayHold(txid: String) = true
        override fun holdsValid(txid: String) = true
        override fun strandedGroup(txid: String, planned: Collection<String>) = StrandedGroup(StrandedGroup.ADDED, listOf(StrandedGroup.Step(txid, true)))
    }
    private fun republish(t: String) = SendOrder.republishStranded(t, Saver(marks), RolledBackSends(FakeSharedPreferences()), native, fetch = { it.toByteArray() }, publish = { true })

    @Test fun `Try again and the sweep never publish a send a cancel was asked for, nor a cancel not saved yet`() {
        val about = Mark(Kind.NOTE, a, inputs = setOf("x|0"))
        marks.putCancel(a, SendMarks.Cancel(about))
        assertEquals(SendOrder.Republish.MARKED, republish(a))
        marks.putCancel(a, SendMarks.Cancel(about, cancelTxid = c))
        assertEquals(SendOrder.Republish.MARKED, republish(a))
        assertEquals(SendOrder.Republish.MARKED, republish(c))
        marks.putCancel(a, SendMarks.Cancel(about, cancelTxid = c, saved = true))
        assertEquals(SendOrder.Republish.MARKED, republish(a))
        assertEquals("the cancel itself is republished like any own send", SendOrder.Republish.PUBLISHED, republish(c))
        assertEquals(TryAgain.Result.NOT_NOW, TryAgain.run(a, Saver(marks), RolledBackSends(FakeSharedPreferences()), { false }, { 4 }, native, { it.toByteArray() }, { true }))
    }

    @Test fun `a cancel's mark round trips, and one that cannot be read keeps its send out`() {
        val e = SendMarks.Cancel(Mark(Kind.NOTE, a, SendMarks.What.DGB, 5L, "dgb1q|odd", 3L, inputs = setOf("x|0", "y|1")), c, true, setOf(tx('d')), tx('e'))
        assertTrue(marks.putCancel(a, e))
        assertEquals(e, marks.read().cancelOf(a))
        assertEquals(e, marks.read().cancelMadeBy(tx('e')))
        prefs("dgb_send_marks").seed("cancel.${tx('f')}", "9|later")
        assertTrue(marks.read().blocksRepublish(tx('f')))
        assertTrue("pruning leaves what belongs to a cancel", marks.prune { true })
        assertEquals(e, marks.read().cancelOf(a))
    }

    // ── the dialog's steps ──

    @Test fun `the dialog's steps, figures, approval of exactly those, then the outcome`() {
        val time = TestCoroutineScheduler()
        val plan = CancelSend.Plan(Mark(Kind.NOTE, a), 110L, 7_890L, emptyList())
        val ran = mutableListOf<CancelSend.Plan>()
        val flow = CancelSendFlow(CoroutineScope(StandardTestDispatcher(time)), { CancelSend.Prepared.Ready(plan) }, { ran += it; CancelSend.Outcome.Sent(c, true) })
        assertTrue(flow.ask(a, cannotCheck = true))
        assertFalse("a second tap while preparing", flow.ask(a, false))
        time.runCurrent()
        assertEquals(CancelSendFlow.Step.Ask(plan, true), flow.step.value)
        assertFalse("other figures than the ones shown", flow.approve(plan.copy(fee = 111L)))
        assertTrue(flow.approve(plan))
        assertFalse(flow.approve(plan))
        time.runCurrent()
        assertEquals(listOf(plan), ran)
        assertEquals(CancelSendFlow.Step.Done(a, CancelSend.Outcome.Sent(c, true)), flow.step.value)
        flow.dismiss(); assertNull(flow.step.value)
        val refused = CancelSendFlow(CoroutineScope(StandardTestDispatcher(time)), { error("no wallet") }, { error("not run") })
        refused.ask(a, false); time.runCurrent()
        assertEquals(CancelSendFlow.Step.Refused(a, Why.NOT_NOW), refused.step.value)
    }

    // ── above the checkpoint limit ──

    @Test fun `a cancel's in-flight record names what it replaced, and the load leaves those out first`() {
        val rec = InFlightSend.Record(c, byteArrayOf(9, 9), 7L, setOf(a))
        val back = InFlightSend.decode(InFlightSend.encode(rec))!!
        assertEquals(c to setOf(a), back.txid to back.replaced)
        assertArrayEquals(byteArrayOf(9, 9), back.signedTx())
        val plain = InFlightSend.decode(InFlightSend.encode(InFlightSend.Record(c, byteArrayOf(1), 7L)))!!
        assertTrue(plain.replaced.isEmpty())
        // A checkpoint of two records, X (bytes 1) and Z (bytes 2): X is left out, the cancel goes last.
        fun rec(b: Byte) = byteArrayOf(1, 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f, 0, 0, 0, 0, b)
        val cp = byteArrayOf(2, 0, 0, 0) + rec(1) + rec(2)
        val name: (ByteArray) -> String? = { if (it.single() == 1.toByte()) a else tx('z') }
        val without = InFlightSend.withoutRecords(cp, setOf(a), name)!!
        assertArrayEquals(byteArrayOf(1, 0, 0, 0) + rec(2), without)
        assertNull("a record that cannot be named stops the load from leaving anything out", InFlightSend.withoutRecords(cp, setOf(a)) { null })
        val loads = mutableListOf<ByteArray>()
        val did = InFlightSend.loadWith(cp, 2, rec, emptySet(), { loads += it; app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint.declaredCount(it)!!.toInt() }, {}, name)
        assertEquals(InFlightSend.Loaded.APPENDED, did)
        assertArrayEquals(InFlightSend.appendLast(without, rec), loads.single())
    }
}
