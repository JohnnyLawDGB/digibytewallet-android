package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.send.CancelSend.State
import app.aroundtheblock.wallet.core.send.CancelSend.Why
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.SendMarks.What
import app.aroundtheblock.wallet.core.wallets.WalletScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TX-QUEUE PR 8 (design 6.4): "Cancel this send": the order of what is written, the death at each point against the
 * start table, the refusals that change nothing, and what the user is told.
 */
class CancelSendTest {

    @After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val pair by lazy { filePrefsContext(tmp.newFolder()) }
    private val ctx: Context get() = pair.first
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private val marks by lazy { prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", "me"); SendMarks(ctx, scope) }

    private val x = tx('a'); private val y = tx('b'); private val c = tx('c'); private val coin = "${tx('9')}|0"
    private val events = mutableListOf<String>()
    private val wallet = FakeWalletSends().apply {
        row(x, sent = 10_000L, received = 2_000L); held[x] = 0L; spends[x] = listOf(coin)
    }

    /** The core, as `BRPeerManagerCancelSend` answers: on 0 the send and its later sends leave, the cancel comes in. */
    private inner class FakeNative : CancelSend.Native {
        var answer = 0
        var bytes = true
        var throwAfterSwap = false
        var mark = 1_000L
        val fetched = mutableListOf<String>()
        var onCancel: () -> Unit = {}
        override fun plan(txid: String, assetsHeld: Boolean) = longArrayOf(planAnswer.toLong(), 1, 8_000, 110, 110, 7_890, (planLater ?: laterIds.size).toLong())
        var planLater: Int? = null
        var planAnswer = 0
        var laterIds = arrayOf<String>()
        override fun later(txid: String, assetsHeld: Boolean) = laterIds
        override fun cancel(txid: String, fee: Long, amount: Long, later: Array<String>, assetsHeld: Boolean, result: IntArray, removed: Array<String?>): ByteArray? {
            onCancel()
            events += "native lock=${saver.depth} mark=${marks.read().cancelOf(txid)?.let { it.cancelTxid.isEmpty() && txid in it.send.txid }}"
            if (answer != 0) { result[0] = answer; return null }
            (listOf(txid) + later).forEach { wallet.held[it] = HeldTx.NOT_HELD }
            wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
            if (throwAfterSwap) throw IllegalStateException("the call died after the swap")
            result[0] = 0
            removed[0] = (later.toList() + txid).joinToString(",")
            return if (bytes) c.toByteArray() else null
        }
        override fun txidOf(signedTx: ByteArray) = String(signedTx).takeIf { it.length == 64 }
        override fun fetch(txid: String): ByteArray? { fetched += txid; return if (wallet.held[txid] == 0L) txid.toByteArray() else null }
        override fun verifiedMark() = mark
    }
    private val native = FakeNative()

    private inner class FakeSaver : SendOrder.Saver {
        var depth = 0
        var answers = ArrayDeque(listOf(WalletTxPersister.Result.WRITTEN))
        var mayHold = true
        var inFlight: Pair<String, Set<String>>? = null
        override fun <T> withSaveLock(block: () -> T): T { depth++; try { return block() } finally { depth-- } }
        override fun save(): WalletTxPersister.Result {
            val r = if (answers.size > 1) answers.removeFirst() else answers.first()
            events += "save $r lock=$depth saved=${marks.read().cancels.firstOrNull()?.let { it.cancelTxid + ":" + it.saved }}"
            onSave()
            disk?.let { d -> d.snap("before the checkpoint"); if (r == WalletTxPersister.Result.WRITTEN) { d.checkpoint = d.atSave; d.snap("after the checkpoint") } }
            return r
        }
        override fun saveInFlight(txid: String, signedTx: ByteArray) = error("a cancel names what it replaced")
        override fun saveCancelInFlight(txid: String, signedTx: ByteArray, replaced: Set<String>): Boolean {
            inFlight = txid to replaced
            onRecord()
            val d = disk ?: return true
            d.snap("before the record"); inFlightWrites++
            return InFlightSend.write(ctx, InFlightSend.Record(txid, signedTx, 7L, replaced), scope).also { d.snap("after the record") }
        }
        override fun mayHoldCancel(replaced: Set<String>) = mayHold
        /** #358 Codex P2: with [disk], the in-flight record is the real file and the checkpoint is [Disk.checkpoint]. */
        var disk: Disk? = null
        var inFlightWrites = 0
        var inFlightUnreadable = false
        /** Runs as the checkpoint is written: what the wallet held then is what it holds. */
        var onSave: () -> Unit = {}
        var onRecord: () -> Unit = {}
        override fun inFlightTxid(): String? {
            if (inFlightUnreadable) throw InFlightSend.UnreadableRecord(null)
            return if (disk == null) null else InFlightSend.load(ctx, scope)?.txid
        }
        override fun clearInFlightOf(txid: String): Boolean {
            val d = disk ?: return true
            d.snap("before the delete")
            return InFlightSend.deleteIf(ctx, txid, scope).also { d.snap("after the delete") }
        }
        override fun clearInFlight() = true
        override fun inFlightMayReplace(txid: String) = true
        override fun noteIntent(txid: String) = true
        override fun dropIntent(txid: String) = true
        override fun letGo(txid: String) = marks.read().blocksRepublish(txid)
    }
    private val saver = FakeSaver()

    private val orderNative = object : SendOrder.Native {
        override fun txidOf(signedTx: ByteArray) = String(signedTx)
        override fun registerSend(signedTx: ByteArray) = error("a cancel registers nothing")
        override fun removeTransaction(txid: String) = error("a cancel removes nothing itself")
        override fun mayHold(txid: String) = HeldTx.mayHold(wallet.heldHeight(txid))
        override fun holdsValid(txid: String) = HeldTx.heldValid(wallet.heldHeight(txid))
        override fun strandedGroup(txid: String, planned: Collection<String>) = null
    }

    private val store by lazy { OutgoingTxStore(ctx, scope) }
    private val records by lazy { CancelSend.Records.Of(store) }
    private val published = mutableListOf<String>()
    private val publish: (ByteArray) -> String? = { String(it).also { t -> published += t; events += "publish $t lock=${saver.depth}" } }

    private val send = Mark(Kind.NOTE, x, What.DGB, 7_900L, "dgb1qpayee", inputs = setOf(coin))
    private fun plan(later: List<Mark> = emptyList()) = CancelSend.Plan(send, fee = 110, amount = 7_890, later = later)
    private fun run(p: CancelSend.Plan = plan(), key: Any = scope, stop: () -> Boolean = { false }) = CancelSend.run(
        p, true, key, wallet, saver, marks, records, rolledBack = { emptySet() }, native = native, orderNative = orderNative, stop = stop, nowMs = 5L, publish = publish,
    )
    private fun tend(atLoad: Boolean = false, inFlight: CancelSend.InFlightRef? = null) =
        CancelSend.tend(wallet, marks, records, saver, atLoad, { inFlight }, native, orderNative, { false }, 6L, publish)
    private fun entry() = marks.read().cancelOf(x)

    // ── the parity of the core's answers ──

    @Test fun `the core's answers are the same numbers in C and in Kotlin`() {
        val header = File("../native/src/main/jni/digibytewallet-core/BRCancelSend.h").readText()
        val body = header.substringAfter("typedef enum {").substringBefore("} BRCancelSendResult;")
        val names = Regex("""\bBR_CANCEL_([A-Z_]+)""").findAll(body).map { it.groupValues[1] }.toList()
        assertEquals("BR_CANCEL_OK = 0 and in order from there", "OK", names.first())
        assertTrue(body.contains("BR_CANCEL_OK = 0,"))
        assertEquals(names, Why.entries.filter { it.code >= 0 }.sortedBy { it.code }.map { it.name })
        names.forEachIndexed { i, n -> assertEquals(n, i, Why.valueOf(n).code) }
        assertTrue("the app's own answers are never a core number", Why.entries.filter { it.code < 0 }.none { Why.of(it.code) != null })
    }

    // ── the dialog ──

    @Test fun `the figures are the core's, exactly, and a cancel or a reported send is refused`() {
        wallet.row(y); wallet.held[y] = 0L; wallet.spends[y] = listOf("$x|1")
        native.laterIds = arrayOf(y)
        val ready = CancelSend.prepare(x, true, marks.read(), wallet, { null }, native, 5L) as CancelSend.Prepared.Ready
        assertEquals(110L to 7_890L, ready.plan.fee to ready.plan.amount)
        assertEquals(listOf(y), ready.plan.later.map { it.txid })
        assertEquals(setOf(coin), ready.plan.send.inputs)
        native.planLater = 1; native.laterIds = arrayOf()
        assertEquals("the later sends changed between the two reads", CancelSend.Prepared.Refused(Why.CHANGED), CancelSend.prepare(x, true, marks.read(), wallet, { null }, native))
        native.planLater = null; native.laterIds = arrayOf(y)
        native.planAnswer = Why.NOT_OLDEST.code
        assertEquals(CancelSend.Prepared.Refused(Why.NOT_OLDEST), CancelSend.prepare(x, true, marks.read(), wallet, { null }, native))
        native.planAnswer = 0
        assertTrue(ReportedConfirmations.keep(marks, x, 900L, 0L, 4, 1_000L))
        assertEquals(CancelSend.Prepared.Refused(Why.REPORTED), CancelSend.prepare(x, true, marks.read(), wallet, { null }, native))
    }

    // ── the order of what is written ──

    @Test fun `mark, native call, txid and record, save, saved, publish, in one hold of the save lock, and only the cancel goes out`() {
        val out = run()
        assertEquals(CancelSend.Outcome.Sent(c, true, mapOf(x to listOf("0|100000|00"))), out)
        assertEquals(listOf("native lock=1 mark=true", "save WRITTEN lock=1 saved=$c:false", "publish $c lock=2"), events)
        assertEquals(listOf(c), published)
        val e = entry()!!
        assertEquals(c to true, e.cancelTxid to e.saved)
        assertEquals(setOf(coin), e.send.inputs)
        assertTrue("the cancel is looked after by the sweep", c in store.pendingTxids())
        assertTrue(store.lookup(c)!!.isSelfTransfer)
        assertTrue("nothing publishes the send it replaced", marks.read().blocksRepublish(x))
        assertFalse("a saved cancel is republished like any send", marks.read().blocksRepublish(c))
    }

    @Test fun `a refusal changes nothing, the mark this run wrote goes, an earlier saved cancel comes back`() {
        native.answer = Why.NOT_APPROVED.code
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_APPROVED), run())
        assertNull(entry()); assertTrue(events.none { it.startsWith("save") } && published.isEmpty())
        // An earlier cancel, saved and lost from the disk: either may confirm. A refused new one leaves it as it was.
        val before = SendMarks.Cancel(send, cancelTxid = tx('e'), saved = true)
        assertTrue(marks.putCancel(x, before))
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_APPROVED), run())
        assertEquals(before, entry())
    }

    @Test fun `a mark that does not land makes no cancel`() {
        marks.read()
        prefs("dgb_send_marks").refuseWrites = true
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_NOTED), run())
        assertTrue(events.isEmpty())
    }

    @Test fun `a cancel above the checkpoint limit that could not be saved is not made`() {
        saver.mayHold = false
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_NOW), run())
        assertTrue(events.isEmpty()); assertNull(entry())
    }

    @Test fun `above the limit the cancel is saved in the in-flight record with what it replaced`() {
        saver.answers = ArrayDeque(listOf(WalletTxPersister.Result.REFUSED_OVER_LIMIT))
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertEquals(c to setOf(x), saver.inFlight)
    }

    @Test fun `OK with no bytes is replaced, the cancel is read from the wallet, saved and published`() {
        native.bytes = false
        assertEquals(c, (run() as CancelSend.Outcome.Sent).cancelTxid)
        assertEquals(listOf(c), published)
    }

    @Test fun `a call with no answer is asked of the wallet`() {
        native.answer = -1   // as a call that threw before it answered
        native.onCancel = { throw IllegalStateException("died") }
        assertEquals("the send is still held: nothing changed", CancelSend.Outcome.Refused(Why.NOT_NOW), run())
        assertNull(entry())
        native.onCancel = {}; native.answer = 0; native.throwAfterSwap = true
        assertEquals("the send is gone: the cancel replaced it", c, (run() as CancelSend.Outcome.Sent).cancelTxid)
        native.throwAfterSwap = false
        wallet.held[x] = HeldTx.UNKNOWN; wallet.held.remove(c)
        marks.putCancel(x, null)
        native.onCancel = { throw IllegalStateException("died") }; native.answer = -1
        assertEquals(CancelSend.Outcome.Unclear, run())
        assertEquals("the mark stays for the start table", "", entry()!!.cancelTxid)
    }

    @Test fun `a save that does not land rolls forward, never back, and publishes only once it lands`() {
        saver.answers = ArrayDeque(listOf(WalletTxPersister.Result.FAILED))
        assertEquals(CancelSend.Outcome.Saving(c, mapOf(x to listOf("0|100000|00"))), run())
        assertTrue(published.isEmpty())
        assertEquals(c to false, entry()!!.let { it.cancelTxid to it.saved })
        assertTrue("an unsaved cancel is not republished by the sweep", marks.read().blocksRepublish(c))
        assertEquals("at a load nothing is saved or published", emptyList<String>(), tend(atLoad = true))
        assertEquals(emptyList<String>(), tend())   // the save fails again
        saver.answers = ArrayDeque(listOf(WalletTxPersister.Result.WRITTEN))
        assertEquals(listOf(c), tend())
        assertTrue(entry()!!.saved)
    }

    @Test fun `one cancel at a time per wallet, and a wipe stops it before anything is written`() {
        native.onCancel = { assertEquals(CancelSend.Outcome.Refused(Why.NOT_NOW), run()) }
        assertTrue(run() is CancelSend.Outcome.Sent)
        marks.putCancel(x, null); wallet.held[x] = 0L
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_NOW), run(stop = { true }))
        assertNull(entry())
    }

    @Test fun `a cancel of a cancel, a send a server reports confirmed, and one marked removed are refused after the PIN too`() {
        assertTrue(marks.putCancel(y, SendMarks.Cancel(Mark(Kind.NOTE, y, inputs = setOf("q|0")), cancelTxid = x)))
        assertEquals(CancelSend.Outcome.Refused(Why.IS_CANCEL), run())
        marks.putCancel(y, null)
        ReportedConfirmations.keep(marks, x, 900L, 0L, 4, 1_000L)
        assertEquals(CancelSend.Outcome.Refused(Why.REPORTED), run())
        marks.dropReported(listOf(x)); marks.add(listOf(Mark(Kind.REMOVED, x)))
        assertEquals(CancelSend.Outcome.Refused(Why.NOT_NOW), run())
        assertTrue(events.isEmpty())
    }

    // ── a death at each point, against the start table ──

    private fun state(e: SendMarks.Cancel, inFlight: String? = null, mark: Long = 1_000L, acked: Boolean = false, replaced: Set<String> = emptySet()) =
        CancelSend.stateOf(e, wallet::heldHeight, CancelSend.deepSpends(wallet, mark), mark, inFlight?.let { CancelSend.InFlightRef(it, replaced) }, acked)

    @Test fun `every death of the order leaves exactly one of the two in the wallet, and only the cancel is ever published`() {
        val noTxid = SendMarks.Cancel(send)
        // Died after the mark, before or inside the call: the disk has X. X is held back and the user asked (M1).
        assertEquals(State.NOT_MADE, state(noTxid))
        // Died after the txid, before the save landed: the disk still has X.
        assertEquals(State.NOT_MADE, state(noTxid.copy(cancelTxid = c)))
        // The save landed, "saved" did not: the disk has the cancel. Roll forward.
        wallet.held[x] = HeldTx.NOT_HELD; wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
        assertEquals(State.ROLL_FORWARD, state(noTxid.copy(cancelTxid = c)))
        // The swap reached the disk, the txid did not: adopt the cancel by the coins it spends.
        assertEquals(State.ADOPT, state(noTxid))
        // Normal.
        assertEquals(State.WAITING, state(noTxid.copy(cancelTxid = c, saved = true)))
        // A save that landed was lost afterwards: X is back, either may confirm.
        wallet.held[x] = 0L; wallet.held[c] = HeldTx.NOT_HELD
        assertEquals(State.ONE_OF_TWO, state(noTxid.copy(cancelTxid = c, saved = true)))
        // Neither: the history was cleared since.
        wallet.held[x] = HeldTx.NOT_HELD
        assertEquals(State.GONE, state(noTxid.copy(cancelTxid = c, saved = true)))
        // A cancel above the limit that is not placed yet counts as held.
        assertEquals(State.ROLL_FORWARD, state(noTxid.copy(cancelTxid = c), inFlight = c))
        // A wallet that cannot be asked decides nothing.
        wallet.held[x] = HeldTx.UNKNOWN
        assertEquals(State.UNKNOWN, state(noTxid.copy(cancelTxid = c)))
    }

    @Test fun `the start table acts, an unfinished cancel goes with its record, an adopted one is saved and published`() {
        // Died inside the call (M1): X is held back, nothing new went out, and the user is asked.
        marks.putCancel(x, SendMarks.Cancel(send, later = setOf(y)), add = listOf(Mark(Kind.LATER, y)))
        tend(atLoad = true)
        assertTrue(entry()!!.interrupted)
        assertEquals(State.INTERRUPTED, state(entry()!!))
        assertTrue("X is not republished", marks.read().blocksRepublish(x))
        marks.putCancel(x, null, dropLater = setOf(y))
        // Died after the txid, before the save: the cancel's record goes too.
        marks.putCancel(x, SendMarks.Cancel(send, cancelTxid = c)); records.recordCancel(c, 1, 1)
        tend(atLoad = true)
        assertEquals("", entry()!!.cancelTxid); assertTrue(entry()!!.interrupted); assertNull(store.lookup(c))
        marks.putCancel(x, null)
        // The swap is on disk, the txid is not.
        wallet.held[x] = HeldTx.NOT_HELD; wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
        marks.putCancel(x, SendMarks.Cancel(send))
        assertEquals(emptyList<String>(), tend(atLoad = true))
        assertEquals(c to false, entry()!!.let { it.cancelTxid to it.saved })
        assertEquals(listOf(c), tend())
        assertTrue(entry()!!.saved)
    }

    @Test fun `a transaction that pays elsewhere is never adopted as the cancel`() {
        wallet.held[x] = HeldTx.NOT_HELD
        wallet.row(c, sent = 8_000L, received = 2_000L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
        assertNull(CancelSend.findCancel(wallet, setOf(coin), setOf(x)))
        marks.putCancel(x, SendMarks.Cancel(send))
        tend()
        assertEquals("", entry()!!.cancelTxid)
        assertTrue(published.isEmpty())
    }

    // ── what decides the outcome, and what the user is told ──

    @Test fun `the cancel wins at 3 confirmations by the gate's mark, and not one sooner`() {
        run()
        wallet.list = ""; wallet.row(c, height = 999L, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 999L
        native.mark = 1_000L
        assertEquals(State.WAITING, state(entry()!!, mark = 1_000L))
        native.mark = 1_001L
        tend()
        assertNull(entry())
        val v = marks.read()
        assertEquals(listOf(x), v.of(Kind.CANCELLED).map { it.txid })
        assertEquals(listOf(SendNotice.Cancelled(v.of(Kind.CANCELLED).single())),
            SendNotices.owed(v, emptyList(), { HeldTx.stateOf(wallet.heldHeight(it)) }, { wallet.heldHeight(it) > 0 }))
        assertFalse("a card, not a notice before a send", SendNotices.owed(v, emptyList(), { HeldTx.State.NOT_HELD }).any { it.beforeSend })
    }

    /**
     * The coordinator's sequence (PR 7's second review): a server's 60 blocks are used up and Cancel is offered for a
     * payment that is really in a block. The core cannot know and builds the cancel; no node takes it. The app must not
     * say anything was cancelled, must not keep publishing the cancel, and must say the payment went through.
     */
    @Test fun `a cancel of a payment that had already confirmed, nothing says cancelled, the cancel is not sent for ever, the payment is named`() {
        val asked = (run() as CancelSend.Outcome.Sent).cancelTxid
        // The wallet's scan reaches X's block: X sorts before the cancel, which is invalid (cancel_send_kat).
        wallet.held[x] = 990L; wallet.held[c] = HeldTx.INVALID
        wallet.list = ""; wallet.row(x, height = 990L, sent = 10_000L, received = 2_000L); wallet.row(asked, sent = 8_000L, received = 7_890L, fee = "110")
        assertEquals(State.LOST, state(entry()!!))
        tend()
        val v = marks.read()
        val owed = SendNotices.owed(v, emptyList(), { HeldTx.stateOf(wallet.heldHeight(it)) }, { wallet.heldHeight(it) > 0 })
        assertEquals(listOf(SendNotice.Lost(entry()!!.send)), owed)
        assertTrue("it is said before the next send", owed.single().beforeSend)
        assertTrue(v.of(Kind.CANCELLED).isEmpty())
        assertFalse("an invalid cancel is never published", HeldTx.heldValid(wallet.heldHeight(asked)))
        // A cancel the network refuses on evidence that held is not published again by the sweep.
        assertTrue(CancelSend.sweepGivesUp(isCancel = true, terminal = true, refusedHeld = true))
        assertFalse(CancelSend.sweepGivesUp(isCancel = true, terminal = true, refusedHeld = false))
        assertFalse(CancelSend.sweepGivesUp(isCancel = false, terminal = true, refusedHeld = true))
        // Cleared and 3 deep, the cancel gone: nothing more is said or kept.
        assertTrue(marks.acknowledgeLost(x))
        wallet.held[c] = HeldTx.NOT_HELD; native.mark = 993L
        tend()
        assertNull(entry())
        assertEquals(emptyList<SendNotice>(), SendNotices.owed(marks.read(), emptyList(), { HeldTx.stateOf(wallet.heldHeight(it)) }, { wallet.heldHeight(it) > 0 }))
    }

    @Test fun `when the original wins, the later sends cancelled with it become sends that may still confirm`() {
        wallet.row(y); wallet.held[y] = 0L; wallet.spends[y] = listOf("$x|1")
        run(plan(later = listOf(Mark(Kind.LATER, y, What.DGB, 5L, "dgb1qy"))))
        val v0 = marks.read()
        assertEquals(listOf(SendNotice.Later(v0.of(Kind.LATER).single())),
            SendNotices.owed(v0, emptyList(), { HeldTx.stateOf(wallet.heldHeight(it)) }).filterIsInstance<SendNotice.Later>())
        assertTrue(v0.blocksRepublish(y))
        wallet.held[x] = 990L; wallet.held[c] = HeldTx.INVALID
        tend()
        val v = marks.read()
        assertEquals(listOf(y), v.of(Kind.REMOVED).map { it.txid })
        assertTrue(v.of(Kind.LATER).isEmpty())
    }

    @Test fun `a fresh send of the same bytes never ends an undecided cancel`() {
        run()
        assertFalse(marks.forget(x))
        assertTrue(entry() != null)
    }

    @Test fun `a cancel removed by hand is marked for the send it cancelled, never for itself`() {
        run()
        val removal = SendRemoval.remove(c, wallet, marks, { null }, saver, { true }, { false }, nowMs = 9L)
        assertTrue(removal is SendRemoval.Outcome.Done)
        val removed = marks.read().of(Kind.REMOVED)
        assertEquals(listOf(x), removed.map { it.txid })
        assertEquals("dgb1qpayee", removed.single().payee)
    }

    @Test fun `the rebuild notes no send a cancel speaks for`() {
        run()
        val notes = SendsInFlightNote.of(wallet, setOf(x, c), { null }, emptySet(), emptySet(), 1L, marks.read()::inACancel)
        assertEquals(emptyList<String>(), notes!!.map { it.txid })
    }

    @Test fun `only CancelSend calls the native cancel`() {
        val roots = listOf(File("src/main/java/app/aroundtheblock/wallet"), File("../app/src/main/java/app/aroundtheblock/wallet"))
        val callers = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { f -> f.readLines().any { l -> !l.trimStart().startsWith("*") && !l.trimStart().startsWith("//") && "NativeBridge.cancelSend(" in l } }
            .map { it.name }
        assertEquals(listOf("CancelSend.kt"), callers)
    }

    @Test fun `the sweep reads the hold's last verdict without observing a second time`() {
        var t = 0L
        val hold = app.aroundtheblock.wallet.core.sync.RefusalHold({ t }, { 1L }, holdMs = 10L)
        assertFalse(hold.lastVerdict(c))
        hold.observe(c) { true }
        assertFalse("one sighting is no verdict", hold.lastVerdict(c))
        t = 10L; hold.observe(c) { true }
        assertTrue(hold.lastVerdict(c)); assertTrue("reading it changes nothing", hold.lastVerdict(c))
        hold.observe(c) { false }; assertFalse(hold.lastVerdict(c))
        hold.forget(c); assertFalse(hold.lastVerdict(c))
    }

    // ── the second review ──

    @Test fun `a txid that cannot be written into the mark stops before the save`() {
        native.onCancel = { prefs("dgb_send_marks").refuseWrites = true }
        assertEquals(CancelSend.Outcome.Saving(c, mapOf(x to listOf("0|100000|00"))), run())
        assertTrue("nothing was saved without the txid in the mark", events.none { it.startsWith("save") })
        assertTrue(published.isEmpty())
        prefs("dgb_send_marks").refuseWrites = false
        assertEquals("the mark has no txid: the next pass adopts the cancel", "", entry()!!.cancelTxid)
        assertEquals(listOf(c), tend())
    }

    @Test fun `an in-flight record whose cancel replaced the send is a cancel, never an interruption`() {
        // Above the limit: the record holding the cancel landed, the mark lacks its txid, and the wallet built at the
        // load holds X (the record could not be placed).
        marks.putCancel(x, SendMarks.Cancel(send))
        assertEquals(State.ROLL_FORWARD, state(entry()!!, inFlight = c, replaced = setOf(x)))
        assertEquals("a record of another send says nothing of this one", State.NOT_MADE, state(entry()!!, inFlight = c, replaced = setOf(y)))
        tend(atLoad = true, inFlight = CancelSend.InFlightRef(c, setOf(x)))
        val e = entry()!!
        assertEquals(c to false, e.cancelTxid to e.interrupted)
        assertTrue("Try again finds no interruption to release, so it publishes nothing", marks.read().blocksRepublish(x))
        assertTrue(marks.releaseInterrupted(x)); assertTrue(marks.read().blocksRepublish(x))
    }

    /**
     * Third review, T3: the record is read as naming its cancel only while the mark is not saved. A saved mark that names
     * one cancel is never overwritten by an in-flight record of another, even one that names this send as replaced.
     */
    @Test fun `an in-flight record of another cancel never overwrites a saved mark`() {
        val z = tx('d')
        val saved = SendMarks.Cancel(send, cancelTxid = c, saved = true)
        marks.putCancel(x, saved)
        wallet.held[x] = HeldTx.NOT_HELD; wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
        wallet.held[z] = HeldTx.NOT_HELD
        assertEquals("the saved mark's cancel is held: the sweep looks after it", State.WAITING, state(entry()!!, inFlight = z, replaced = setOf(x)))
        tend(atLoad = true, inFlight = CancelSend.InFlightRef(z, setOf(x)))
        assertEquals("the mark still names its own cancel, saved", saved, entry())
        assertTrue("nothing rolled forward to the record's cancel", published.none { it == z } && events.none { it.startsWith("save") })
    }

    // ── #358, Codex P2: the in-flight record of a replaced send is retired by the save itself ──

    /** What a death would leave on disk: the checkpoint and the in-flight file's bytes, at each step of the save. */
    inner class Disk(var checkpoint: ByteArray, val atSave: ByteArray) {
        val snaps = mutableListOf<Triple<String, ByteArray, ByteArray?>>()
        fun snap(label: String) {
            val f = InFlightSend.file(ctx, scope)
            snaps += Triple(label, checkpoint.copyOf(), if (f.exists()) f.readBytes() else null)
        }
    }

    /** A checkpoint of unconfirmed records, each the txid's ASCII (the fakes' txidOf). */
    private fun checkpoint(vararg ids: String): ByteArray = checkpointAt(*ids.map { it to InFlightSend.TX_UNCONFIRMED }.toTypedArray())

    /** A checkpoint with real heights: [InFlightSend.TX_UNCONFIRMED] for an unconfirmed record. */
    private fun checkpointAt(vararg records: Pair<String, Long>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u32(v: Long) = (0 until 4).forEach { out.write(((v shr (8 * it)) and 0xff).toInt()) }
        u32(records.size.toLong())
        for ((id, h) in records) { u32(id.length.toLong()); u32(h); u32(0L); out.write(id.toByteArray()) }
        return out.toByteArray()
    }

    /** [InFlightSend.loadWith] over [cp], with the wallet it leaves, what it answered, the loads and the deletion. */
    private data class Start(val wallet: List<String>, val did: InFlightSend.Loaded, val loads: Int, val deleted: Boolean)
    private fun start(cp: ByteArray, record: InFlightSend.Record?, short: (ByteArray) -> Boolean = { false }): Start {
        var wallet = idsOf(cp); var loads = 0; var deleted = false
        val did = InFlightSend.loadWith(cp, wallet.size, record, emptySet(),
            { b -> loads++; idsOf(b).also { wallet = it }.size - (if (short(b)) 1 else 0) }, { deleted = true }, { String(it) })
        return Start(wallet, did, loads, deleted)
    }

    private fun idsOf(cp: ByteArray): List<String> {
        fun u32(at: Int) = (0 until 4).fold(0L) { v, i -> v or ((cp[at + i].toLong() and 0xff) shl (8 * i)) }
        var pos = 4
        return (0 until u32(0).toInt()).map { val len = u32(pos).toInt(); String(cp, pos + 12, len).also { pos += 12 + len } }
    }

    /** The next start's wallet, from what is on disk: WalletManager's load, the checkpoint then [InFlightSend.loadWith]. */
    private fun nextLoad(cp: ByteArray, record: ByteArray?): List<String> {
        var wallet = idsOf(cp)
        InFlightSend.loadWith(cp, wallet.size, record?.let(InFlightSend::decode), emptySet(), { b -> idsOf(b).also { wallet = it }.size }, {}, { String(it) })
        return wallet
    }

    private fun assertEveryDeathLeavesOne(d: Disk) {
        d.snap("the end")
        var recordWritten = false
        for ((at, cp, rec) in d.snaps) {
            if (at == "after the record") recordWritten = true
            val w = nextLoad(cp, rec)
            assertFalse("a death $at: the payment beside its cancel ($w)", x in w && c in w)
            if (recordWritten) assertEquals("a death $at: the cancel, once, and not the payment ($w)", 1, w.count { it == c })
            else assertTrue("a death $at, before the cancel reached the disk: the payment ($w)", x in w && c !in w)
        }
    }

    @Test fun `a save that brings the wallet below the limit retires the payment's in-flight record with it`() {
        val z = tx('e')
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(x, x.toByteArray(), 7L), scope))   // above the limit, X was saved here
        val d = Disk(checkpoint(z), checkpoint(z, c)); saver.disk = d
        val sent = run()
        assertTrue("$sent", sent is CancelSend.Outcome.Sent && sent.cancelTxid == c)
        assertEquals(c to true, entry()!!.cancelTxid to entry()!!.saved)
        assertEveryDeathLeavesOne(d)
        assertEquals(listOf("before the record", "after the record", "before the checkpoint", "after the checkpoint", "before the delete", "after the delete", "the end"), d.snaps.map { it.first })
        assertNull("the cancel is in the checkpoint: no record is left", InFlightSend.load(ctx, scope))
    }

    @Test fun `a death after the checkpoint and before the record's deletion loads the cancel once`() {
        // The disk at that point: the checkpoint holds the cancel, the record is the cancel's (naming X).
        val cp = checkpoint(tx('e'), c)
        val rec = InFlightSend.encode(InFlightSend.Record(c, c.toByteArray(), 7L, setOf(x)))
        assertEquals(listOf(tx('e'), c), nextLoad(cp, rec))
        var did: InFlightSend.Loaded? = null
        InFlightSend.loadWith(cp, 2, InFlightSend.decode(rec), emptySet(), { idsOf(it).size }, {}, { String(it) }).also { did = it }
        assertEquals(InFlightSend.Loaded.IN_CHECKPOINT, did)
        // And one that still held X as well: X is left out.
        assertEquals(listOf(tx('e'), c), nextLoad(checkpoint(tx('e'), x, c), rec))
    }

    @Test fun `still above the limit, the payment's record becomes the cancel's, written once`() {
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(x, x.toByteArray(), 7L), scope))
        saver.answers = ArrayDeque(listOf(WalletTxPersister.Result.REFUSED_OVER_LIMIT))
        val d = Disk(checkpoint(tx('e')), checkpoint(tx('e'), c)); saver.disk = d
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertEquals(1, saver.inFlightWrites)
        val rec = InFlightSend.load(ctx, scope)!!
        assertEquals(c to setOf(x), rec.txid to rec.replaced)
        assertEveryDeathLeavesOne(d)
    }

    @Test fun `above the limit with no record, the cancel's record is written after the refusal`() {
        saver.answers = ArrayDeque(listOf(WalletTxPersister.Result.REFUSED_OVER_LIMIT))
        val d = Disk(checkpoint(tx('e')), checkpoint(tx('e'), c)); saver.disk = d
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertEquals(listOf("before the checkpoint", "before the record", "after the record"), d.snaps.map { it.first })
        assertEquals(c, InFlightSend.load(ctx, scope)!!.txid)
        assertEquals(listOf(tx('e'), c), nextLoad(d.checkpoint, InFlightSend.file(ctx, scope).readBytes()))
    }

    @Test fun `a record of another send is neither rewritten nor deleted by a cancel's save`() {
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(y, y.toByteArray(), 7L), scope))
        saver.disk = Disk(checkpoint(tx('e')), checkpoint(tx('e'), c))
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertEquals(0, saver.inFlightWrites)
        assertEquals(y, InFlightSend.load(ctx, scope)!!.txid)
    }

    // ── #358 review P1: a replaced send in a block means the cancel lost; the load never drops it ──

    private val rc get() = InFlightSend.Record(c, c.toByteArray(), 7L, setOf(x))
    private val e = tx('e')
    private val unconf = InFlightSend.TX_UNCONFIRMED

    @Test fun `the payment confirmed and the checkpoint holds its cancel too - the payment is kept and nothing is added`() {
        val cp = checkpointAt(e to 50L, x to 100L, c to unconf)
        assertEquals(Start(listOf(e, x, c), InFlightSend.Loaded.CANCEL_LOST, 0, true), start(cp, rc))
    }

    @Test fun `the payment confirmed and the checkpoint has no cancel - the payment is kept and the cancel is not appended`() {
        val cp = checkpointAt(e to 50L, x to 100L)
        assertEquals(Start(listOf(e, x), InFlightSend.Loaded.CANCEL_LOST, 0, true), start(cp, rc))
    }

    @Test fun `a later send the cancel replaced in a block means the cancel lost, as the payment does`() {
        val l = tx('f')
        val rcl = InFlightSend.Record(c, c.toByteArray(), 7L, setOf(x, l))
        assertEquals(Start(listOf(e, x, l), InFlightSend.Loaded.CANCEL_LOST, 0, true), start(checkpointAt(e to 50L, x to 100L, l to 101L), rcl))
        // A checkpoint that has the later send in a block and the payment not yet: the same answer.
        assertEquals(InFlightSend.Loaded.CANCEL_LOST, start(checkpointAt(e to 50L, x to unconf, l to 101L), rcl).did)
    }

    @Test fun `the payment unconfirmed - it is left out and the cancel added, as before`() {
        assertEquals(Start(listOf(e, c), InFlightSend.Loaded.APPENDED, 1, false), start(checkpointAt(e to 50L, x to unconf), rc))
        assertEquals(Start(listOf(e, c), InFlightSend.Loaded.IN_CHECKPOINT, 1, false), start(checkpointAt(e to 50L, x to unconf, c to unconf), rc))
        assertEquals(Start(listOf(e, c), InFlightSend.Loaded.IN_CHECKPOINT, 0, false), start(checkpointAt(e to 50L, c to unconf), rc))
    }

    @Test fun `a short load of the checkpoint without the payment is undone`() {
        val cp = checkpointAt(e to 50L, x to unconf, c to unconf)
        val s = start(cp, rc, short = { idsOf(it).size == 2 })
        assertEquals(Start(listOf(e, x, c), InFlightSend.Loaded.UNDONE, 2, false), s)
    }

    @Test fun `a plain record whose send the checkpoint holds is handled as any plain record`() {
        val plain = InFlightSend.Record(c, c.toByteArray(), 7L)
        val s = start(checkpointAt(e to 50L, c to unconf), plain)
        assertEquals(InFlightSend.Loaded.APPENDED, s.did)
        assertEquals(1, s.loads)
    }

    @Test fun `an in-flight record that cannot be read stops the save and is not written over`() {
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(x, x.toByteArray(), 7L), scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e, c)); saver.inFlightUnreadable = true
        assertEquals(CancelSend.Outcome.Saving::class, run()::class)
        assertTrue("no checkpoint was written", events.none { it.startsWith("save") })
        assertEquals(0, saver.inFlightWrites)
        assertEquals(x, InFlightSend.load(ctx, scope)!!.txid)
        assertFalse(entry()!!.saved)
    }

    @Test fun `a cancel whose own record holds it rolls forward to a checkpoint that retires the record`() {
        // A death between the record's rewrite and the checkpoint, below the limit: the mark says not saved.
        marks.putCancel(x, SendMarks.Cancel(send, cancelTxid = c))
        wallet.held[x] = HeldTx.NOT_HELD; wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = 0L; wallet.spends[c] = listOf(coin)
        assertTrue(InFlightSend.write(ctx, rc, scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e, c))
        tend(inFlight = CancelSend.InFlightRef(c, setOf(x)))
        assertTrue("saved: the record held it", entry()!!.saved)
        assertTrue("the checkpoint was tried", events.any { it.startsWith("save WRITTEN") })
        assertNull("and, once it landed, the record went", InFlightSend.load(ctx, scope))
        assertEquals(0, saver.inFlightWrites)
    }

    // ── #358 review: a record is deleted only for a checkpoint that holds its cancel ──

    @Test fun `a cancel the wallet does not hold yet stays in its record, saved, and no checkpoint is tried`() {
        // The reviewer's probe: the record was rewritten, the process died, the next start left it unplaced.
        marks.putCancel(x, SendMarks.Cancel(send, cancelTxid = c))
        wallet.held[x] = HeldTx.NOT_HELD; wallet.row(c, sent = 8_000L, received = 7_890L, fee = "110"); wallet.held[c] = HeldTx.NOT_HELD
        assertTrue(InFlightSend.write(ctx, rc, scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e))
        assertEquals(State.ROLL_FORWARD, state(entry()!!, inFlight = c, replaced = setOf(x)))
        tend(inFlight = CancelSend.InFlightRef(c, setOf(x)))
        assertTrue("the record is its save", entry()!!.saved)
        assertTrue("no checkpoint is written for a cancel the wallet does not hold", events.none { it.startsWith("save") })
        assertEquals("the record, the cancel's only copy, stays", c, InFlightSend.load(ctx, scope)!!.txid)
    }

    @Test fun `a checkpoint written without the cancel never deletes its record`() {
        // The direct save, retire false: the record is already the cancel's; the wallet drops it as the checkpoint is written.
        assertTrue(InFlightSend.write(ctx, rc, scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e))
        saver.onSave = { wallet.held[c] = HeldTx.NOT_HELD }
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertTrue(events.any { it.startsWith("save WRITTEN") })
        assertEquals(c, InFlightSend.load(ctx, scope)!!.txid)
        assertTrue(entry()!!.saved)
    }

    @Test fun `a payment's record retired by a checkpoint without the cancel keeps the cancel's record`() {
        // Retire true: the payment's record is rewritten as the cancel's, then the wallet drops the cancel at the write.
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(x, x.toByteArray(), 7L), scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e))
        saver.onSave = { wallet.held[c] = HeldTx.NOT_HELD }
        assertTrue(run() is CancelSend.Outcome.Sent)
        val r = InFlightSend.load(ctx, scope)!!
        assertEquals(c to setOf(x), r.txid to r.replaced)
    }

    @Test fun `a checkpoint written before the wallet took the cancel never deletes its record`() {
        // The wallet held no cancel while the checkpoint was written, and takes it just after: that checkpoint lacks it.
        assertTrue(InFlightSend.write(ctx, InFlightSend.Record(x, x.toByteArray(), 7L), scope))
        saver.disk = Disk(checkpoint(e), checkpoint(e))
        saver.onRecord = { wallet.held[c] = HeldTx.NOT_HELD }
        saver.onSave = { wallet.held[c] = 0L }
        assertTrue(run() is CancelSend.Outcome.Sent)
        assertEquals(c, InFlightSend.load(ctx, scope)!!.txid)
    }

    @Test fun `the wired Try again releases an interrupted cancel through the marks`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/core/send/TryAgain.kt").readText()
        val wired = src.substringAfter("fun run(context: Context, scope: WalletScope, txid: String): Result {")
        assertTrue(wired.contains("release = marks::releaseInterrupted,"))
        assertTrue(src.contains("if (!saver.withSaveLock { runCatching { release(txid) }.getOrDefault(false) }) return Result.NOT_NOW"))
    }

    /**
     * PR 7's builder: once a server's 60 blocks are used up, Cancel can be offered on a send that is in a block. When the
     * wallet knows the block, the core refuses (BR_CANCEL_CONFIRMED) and nothing changes; when it does not, the cancel
     * is made, can never confirm, and the payment is named as paid ("a cancel of a payment that had already confirmed").
     */
    @Test fun `a tap on Cancel for a send the wallet holds in a block is refused and changes nothing`() {
        assertTrue(ReportedConfirmations.keep(marks, x, 900L, 0L, 4, 1_000L))
        // The 60 blocks are used up: the answer no longer hides the button.
        val used = marks.read().reported.single().copy(hidden = ReportedConfirmations.MAX_HIDDEN_BLOCKS)
        assertTrue(marks.putReported(used)); assertNull(marks.read().reportedHeight(x))
        wallet.held[x] = 900L
        native.planAnswer = Why.CONFIRMED.code; native.answer = Why.CONFIRMED.code
        assertEquals(CancelSend.Prepared.Refused(Why.CONFIRMED), CancelSend.prepare(x, true, marks.read(), wallet, { null }, native))
        // And at the call, should the block arrive between the dialog and the PIN.
        assertEquals(CancelSend.Outcome.Refused(Why.CONFIRMED), run())
        assertNull("the mark this run wrote is gone", entry())
        assertTrue(published.isEmpty()); assertTrue(events.none { it.startsWith("save") })
        assertTrue("nothing says cancelled", marks.read().of(Kind.CANCELLED).isEmpty())
        assertFalse("no interruption note either: the user saw the refusal", marks.read().cancels.any { it.interrupted })
    }
}
