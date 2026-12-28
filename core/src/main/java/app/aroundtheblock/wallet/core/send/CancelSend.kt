package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.SendMarks.Cancel
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.wallets.WalletScope
import java.util.concurrent.ConcurrentHashMap

/**
 * TX-QUEUE PR 8 (design 6.4): "Cancel this send". A cancel is a payment from the wallet to itself that spends coins an
 * unconfirmed send X spends, made by the core in one call ([NativeBridge.cancelSend], `BRPeerManagerCancelSend`): it
 * builds, signs and swaps the cancel in for X and everything built on X, or refuses and changes nothing.
 *
 * **The order of what is written** ([run]), all in one hold of the wallet's save lock:
 *  0. one cancel at a time per wallet; a second request is dropped and writes nothing;
 *  1. the "cancel requested" mark for X, with its payee, amount, the coins it spends and the later sends (`commit()`);
 *  2. the native call. A refusal: the mark this run wrote is taken back (an earlier cancel's is put back) and the
 *     user is told nothing changed;
 *  3. the cancel's txid into the mark, "not saved yet", and its record;
 *  4. the save (above the checkpoint limit, the in-flight record with the cancel and what it replaced). Landed: the
 *     mark says "saved". Not landed: the mark stays "not saved yet" and [tend] saves again: the wallet rolls forward,
 *     never back, because X is gone from it;
 *  5. the publish, by the user's Dandelion setting, of a cancel whose mark says "saved" ([SendOrder.publishCancel]).
 *
 * **At every start and on the sync loop** ([tend]) each mark is read against the wallet ([stateOf], the start table of
 * 6.4). Nothing here ever publishes X: a send with a "cancel requested" mark is never republished ([SendMarks.View.blocksRepublish]).
 *
 * **What the user is told.** Never that a payment was cancelled before a cancel (or another spend of X's coins) has 3
 * confirmations by the gate's verified mark: then X can never confirm, and the mark becomes [Kind.CANCELLED]. If X
 * confirms instead, the "cancel lost" notice says the payment went through ([SendNotice.Lost]).
 *
 * **A cancel of a send that had in fact confirmed** (a wallet whose tip stalled, or a server's answer whose 60 blocks
 * are used up). The core cannot know: it builds the cancel, and no node takes it. Its coin reservation is released on
 * every way out of the call either way (`BRPeerManagerCancelSend`, step 6). When the wallet sees X's block, X sorts
 * before the cancel and the cancel is invalid (`cancel_send_kat`): the mark reads [State.LOST], the notice says the
 * payment went through, and the sweep's invalid-send removal takes the cancel out. If the wallet never sees that block,
 * peers refuse the cancel; once that refusal has held, the sweep stops publishing it for the session
 * ([sweepGivesUp]) and the row says so. Nothing ever says it was cancelled.
 */
object CancelSend {

    /** `BRCancelSendResult` (core `BRCancelSend.h`; `CancelSendParityTest` ties the numbers), then the app's own. */
    enum class Why(val code: Int) {
        OK(0), ARGUMENTS(1), NO_MANAGER(2), NOT_HELD(3), CONFIRMED(4), INVALID(5), HISTORY_INCOMPLETE(6),
        ASSETS_NOT_DETECTED(7), NOT_OWN_SEND(8), NOT_OLDEST(9), CONFLICT(10), LATER_SEND_CONFIRMED(11),
        NO_QUALIFYING_INPUT(12), DUST(13), NOT_APPROVED(14), OUTPUT_NOT_OWN(15), SIGN_FAILED(16), RESERVED(17),
        CHANGED(18), NO_MEMORY(19),

        /** The app's: a server reports the send confirmed (PR 7's answer, within its 60 blocks). */
        REPORTED(-10),
        /** The send is itself a cancel. */
        IS_CANCEL(-11),
        /** Not now: another cancel or an order of this send is running, a wipe began, or it cannot be saved now. */
        NOT_NOW(-12),
        /** The mark could not be written, so no cancel was made. */
        NOT_NOTED(-13),
        ;

        /** Nothing the user can do now makes a cancel possible: the panel says so, with no button. */
        val cannot: Boolean get() = this in setOf(CONFIRMED, NOT_OWN_SEND, NOT_OLDEST, CONFLICT, LATER_SEND_CONFIRMED, NO_QUALIFYING_INPUT, DUST)

        companion object {
            fun of(code: Int): Why? = entries.firstOrNull { it.code == code && it.code >= 0 }
        }
    }

    /** What the dialog shows, exactly what is then signed: [fee] and [amount] back. [later]: the sends cancelled with it. */
    data class Plan(val send: Mark, val fee: Long, val amount: Long, val later: List<Mark>) {
        val txid: String get() = send.txid
    }

    sealed interface Prepared {
        data class Ready(val plan: Plan) : Prepared
        data class Refused(val why: Why) : Prepared
    }

    /** What [run] did. [gone]: the outputs of the sends that left the wallet, for the asset rows' clean-up. */
    sealed interface Outcome {
        /** Nothing changed. */
        data class Refused(val why: Why) : Outcome
        /** Made and saved. [published]: handed to the network now (otherwise the sweep publishes it). Not final. */
        data class Sent(val cancelTxid: String, val published: Boolean, val gone: Map<String, List<String>> = emptyMap()) : Outcome
        /** Made, not saved yet: kept trying, nothing published meanwhile. */
        data class Saving(val cancelTxid: String, val gone: Map<String, List<String>> = emptyMap()) : Outcome
        /** The wallet could not say whether the cancel was made. The mark stays; [tend] reads it again. */
        data object Unclear : Outcome
    }

    /** The native calls; a JVM test substitutes a fake. */
    interface Native {
        fun plan(txid: String, assetsHeld: Boolean): LongArray?
        fun later(txid: String, assetsHeld: Boolean): Array<String>?
        fun cancel(txid: String, fee: Long, amount: Long, later: Array<String>, assetsHeld: Boolean, result: IntArray, removed: Array<String?>): ByteArray?
        fun txidOf(signedTx: ByteArray): String?
        fun fetch(txid: String): ByteArray?
        fun verifiedMark(): Long

        object Bridge : Native {
            override fun plan(txid: String, assetsHeld: Boolean) = NativeBridge.cancelSendPlan(txid, assetsHeld)
            override fun later(txid: String, assetsHeld: Boolean) = NativeBridge.cancelSendLater(txid, assetsHeld)
            @Suppress("UNCHECKED_CAST")
            override fun cancel(txid: String, fee: Long, amount: Long, later: Array<String>, assetsHeld: Boolean, result: IntArray, removed: Array<String?>) =
                NativeBridge.cancelSend(txid, fee, amount, later, assetsHeld, result, removed as Array<String>)
            override fun txidOf(signedTx: ByteArray) = NativeBridge.rawTransactionId(signedTx)
            override fun fetch(txid: String) = NativeBridge.getSerializedTransactionForHash(txid)
            override fun verifiedMark() = NativeBridge.getSendGateVerifiedMark()
        }
    }

    /** The app's records of sends, as a cancel uses them. */
    interface Records {
        fun lookup(txid: String): OutgoingTxStore.Record?
        /** The cancel's own record, so the stranded-send sweep looks after it like any send. */
        fun recordCancel(txid: String, amount: Long, fee: Long)
        fun remove(txid: String)
        fun settle(txid: String)

        class Of(private val store: OutgoingTxStore) : Records {
            override fun lookup(txid: String) = store.lookup(txid)
            override fun recordCancel(txid: String, amount: Long, fee: Long) =
                store.record(txid, amount, fee, toAddress = "", isSelfTransfer = true)
            override fun remove(txid: String) = store.remove(txid)
            override fun settle(txid: String) = store.markSettled(txid)
        }
    }

    // ── the offer and the dialog ──

    /**
     * Whether a cancel of [txid] can be offered now, from the core's plan, asked with what the cancel preflight last
     * answered ([CancelPreflight.held]): a button is offered only for a cancel that the call would then make. Null when
     * it cannot be asked. A cancel itself ([view]) is never offered one.
     */
    fun offer(
        txid: String,
        view: SendMarks.View? = null,
        assetsHeld: Boolean = CancelPreflight.held,
        native: Native = Native.Bridge,
    ): Why? {
        if (view?.cancelMadeBy(txid) != null) return Why.IS_CANCEL
        return runCatching { native.plan(txid, assetsHeld)?.firstOrNull()?.toInt() }.getOrNull()?.let { Why.of(it) ?: Why.NOT_NOW }
    }

    /**
     * The figures of a cancel of [txid], from the core's plan ([assetsHeld]: the pre-spend pass ran to completion in
     * this process, `SpendPreflight.completed`). Refused for a cancel, and for a send a server reports confirmed.
     */
    fun prepare(
        txid: String,
        assetsHeld: Boolean,
        view: SendMarks.View,
        wallet: WalletSends,
        recordOf: (String) -> OutgoingTxStore.Record?,
        native: Native = Native.Bridge,
        nowMs: Long = System.currentTimeMillis(),
    ): Prepared {
        if (!view.readable) return Prepared.Refused(Why.NOT_NOTED)
        if (view.cancelMadeBy(txid) != null) return Prepared.Refused(Why.IS_CANCEL)
        if (view.reportedHeight(txid) != null) return Prepared.Refused(Why.REPORTED)
        val p = runCatching { native.plan(txid, assetsHeld) }.getOrNull()?.takeIf { it.size == 7 } ?: return Prepared.Refused(Why.NOT_NOW)
        val why = Why.of(p[0].toInt()) ?: return Prepared.Refused(Why.NOT_NOW)
        if (why != Why.OK) return Prepared.Refused(why)
        val later = runCatching { native.later(txid, assetsHeld) }.getOrNull()?.toList()
        if (later == null || later.size.toLong() != p[6]) return Prepared.Refused(Why.CHANGED)
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()).orEmpty().associateBy { it.txid }
        fun describe(kind: Kind, id: String) = SendRemoval.describe(kind, id, recordOf(id), rows[id], wallet, nowMs)
        val send = describe(Kind.NOTE, txid)
        if (send.inputs.isEmpty()) return Prepared.Refused(Why.NOT_NOW)   // without its coins no later start could know it
        return Prepared.Ready(Plan(send, fee = p[4], amount = p[5], later = later.map { describe(Kind.LATER, it) }))
    }

    // ── the cancel ──

    private val running = ConcurrentHashMap.newKeySet<Any>()

    /**
     * Makes the cancel the user approved ([plan], with the PIN or biometric just asked). [key]: the wallet, for "one at a
     * time". [stop]: a wipe has begun. [publish]: the Dandelion-aware publish of [SendOrder.publishCancel].
     */
    fun run(
        plan: Plan,
        assetsHeld: Boolean,
        key: Any,
        wallet: WalletSends,
        saver: SendOrder.Saver,
        marks: SendMarks,
        records: Records,
        rolledBack: () -> Set<String>,
        native: Native = Native.Bridge,
        orderNative: SendOrder.Native = SendOrder.Native.Bridge,
        stop: () -> Boolean = WipeGuard.stopSince(),
        nowMs: Long = System.currentTimeMillis(),
        publish: (ByteArray) -> String? = SendOrder.PUBLISH,
    ): Outcome {
        if (!running.add(key)) return Outcome.Refused(Why.NOT_NOW)
        try {
            return saver.withSaveLock { runLocked(plan, assetsHeld, wallet, saver, marks, records, rolledBack, native, orderNative, stop, nowMs, publish) }
        } finally {
            running.remove(key)
        }
    }

    private fun runLocked(
        plan: Plan, assetsHeld: Boolean, wallet: WalletSends, saver: SendOrder.Saver, marks: SendMarks, records: Records,
        rolledBack: () -> Set<String>, native: Native, orderNative: SendOrder.Native, stop: () -> Boolean, nowMs: Long,
        publish: (ByteArray) -> String?,
    ): Outcome {
        val x = plan.txid
        if (stop() || SendOrder.busyWith(x)) return Outcome.Refused(Why.NOT_NOW)
        val view = marks.read()
        if (!view.readable || view.unreadable.any { it.endsWith(x) }) return Outcome.Refused(Why.NOT_NOTED)
        if (view.cancelMadeBy(x) != null) return Outcome.Refused(Why.IS_CANCEL)
        // Looked for again after the PIN (6.2): the endpoint may have answered since the dialog opened.
        if (view.reportedHeight(x) != null) return Outcome.Refused(Why.REPORTED)
        val back = runCatching(rolledBack).getOrNull() ?: return Outcome.Refused(Why.NOT_NOW)
        if (view.has(Kind.REMOVED, x) || x in back) return Outcome.Refused(Why.NOT_NOW)
        val replaced = setOf(x) + plan.later.map { it.txid }
        // A cancel that cannot be saved cannot be taken back: above the checkpoint limit, ask first.
        if (!runCatching { saver.mayHoldCancel(replaced) }.getOrDefault(false)) return Outcome.Refused(Why.NOT_NOW)
        val inputs = runCatching { wallet.inputs(x) }.getOrNull()?.toSet()?.takeIf { it.isNotEmpty() } ?: plan.send.inputs
        if (inputs.isEmpty()) return Outcome.Refused(Why.NOT_NOW)

        // 1. The mark, before anything changes. An earlier cancel of this send that was saved stays named in it.
        val before = view.cancelOf(x)
        val earlier = before?.let { if (it.saved && it.cancelTxid.isNotEmpty()) it.cancelTxid else it.earlier }.orEmpty()
        val entry = Cancel(plan.send.copy(kind = Kind.NOTE, timeMs = nowMs, inputs = inputs), later = replaced - x + before?.later.orEmpty(), earlier = earlier)
        val laterMarks = plan.later.map { it.copy(kind = Kind.LATER, timeMs = nowMs) }
        if (stop() || !marks.putCancel(x, entry, add = laterMarks)) return Outcome.Refused(Why.NOT_NOTED)
        fun undo() = marks.putCancel(x, before, dropLater = (entry.later - before?.later.orEmpty()))
        val gone = replaced.associateWith { runCatching { wallet.outputs(it) }.getOrNull().orEmpty() }
        if (stop()) { undo(); return Outcome.Refused(Why.NOT_NOW) }

        // 2. The core: build, sign, swap; or refuse with nothing changed.
        val result = IntArray(1) { -1 }
        val removedOut = arrayOfNulls<String>(1)
        val bytes = runCatching { native.cancel(x, plan.fee, plan.amount, plan.later.map { it.txid }.toTypedArray(), assetsHeld, result, removedOut) }.getOrNull()
        val why = Why.of(result[0])
        val made = when {
            why == Why.OK -> true
            why != null -> false   // every answer but OK: the wallet and the publish list are as they were
            else -> {              // no answer: ask the wallet
                val h = runCatching { wallet.heldHeight(x) }.getOrDefault(HeldTx.UNKNOWN)
                when {
                    HeldTx.provenAbsent(h) -> true
                    HeldTx.heldAsOwn(h) -> false
                    else -> return Outcome.Unclear
                }
            }
        }
        if (!made) { undo(); return Outcome.Refused(why ?: Why.NOT_NOW) }

        // 3. Its txid and record. OK with no bytes: "replaced" (jni_cancel_send.c), the cancel is read from the wallet.
        val cancelTxid = bytes?.let { runCatching { native.txidOf(it) }.getOrNull() } ?: findCancel(wallet, inputs, replaced)
            ?: return Outcome.Unclear   // the mark stays without a txid: [tend] adopts the cancel
        val raw = bytes ?: runCatching { native.fetch(cancelTxid) }.getOrNull()
        val made3 = entry.copy(cancelTxid = cancelTxid)
        // Not saved before its txid is in the mark: a start that finds the cancel on disk would otherwise read the send
        // as interrupted. The cancel stays in memory; [tend] adopts it and saves it (second review, item 1a).
        if (!marks.putCancel(x, made3)) return Outcome.Saving(cancelTxid, gone)
        runCatching { records.recordCancel(cancelTxid, plan.amount, plan.fee) }

        // 4. The save; 5. the publish of a saved cancel only.
        val holds = { HeldTx.heldAsOwn(wallet.heldHeight(cancelTxid)) }
        if (!save(cancelTxid, raw, replaced, saver, stop, holds) || !marks.putCancel(x, made3.copy(saved = true))) return Outcome.Saving(cancelTxid, gone)
        val published = runCatching { SendOrder.publishCancel(cancelTxid, saver, orderNative, fetch = { native.fetch(it) }, publish = publish) }.getOrDefault(false)
        return Outcome.Sent(cancelTxid, published, gone)
    }

    /**
     * Step 4: the checkpoint, or above its limit the in-flight record of the cancel and what it replaced.
     *
     * An in-flight record of a send this cancel replaces (a wallet that was above the limit) is retired as part of this
     * save, never left to a later poll (#358, Codex P2): a checkpoint holding the cancel beside a record of the payment
     * would bring both back at the next start. So, before the checkpoint is written, that record is rewritten as the
     * cancel's own (version 2, naming what it replaced), and only after a checkpoint that landed is it deleted, while it
     * still holds the cancel. A death at any point leaves one of: the old record and no cancel on disk (the cancel did
     * not complete: [State.NOT_MADE]); the cancel's record (the load leaves the replaced sends out and adds the cancel);
     * the checkpoint and the cancel's record ([InFlightSend.loadWith] does not add a cancel the checkpoint holds); the
     * checkpoint alone. Never the payment beside its cancel, never neither once the cancel was saved.
     */
    private fun save(
        cancelTxid: String, raw: ByteArray?, replaced: Set<String>, saver: SendOrder.Saver, stop: () -> Boolean, holds: () -> Boolean,
    ): Boolean {
        // A record that cannot be read may be the payment's: nothing is written over it, and nothing is saved.
        val stored = runCatching { saver.inFlightTxid() }.getOrElse { return false }
        val retire = stored != null && stored in replaced
        if (retire && (raw == null || stop() || !runCatching { saver.saveCancelInFlight(cancelTxid, raw, replaced) }.getOrDefault(false))) return false
        val heldBefore = runCatching(holds).getOrDefault(false)
        return when (runCatching { saver.save(stop) }.getOrDefault(WalletTxPersister.Result.FAILED)) {
            WalletTxPersister.Result.WRITTEN -> {
                // The checkpoint holds the cancel only if the wallet held it when it was written: [holds] is asked before
                // and after, under the save lock, which every writer of the checkpoint takes. Then the record (written
                // above, or by an earlier attempt) is not needed. Otherwise the record is the cancel's only copy on disk
                // and stays (#358 review: a cancel not placed yet, written out of a checkpoint, lost with its record).
                // One left behind is harmless (the load does not add it twice), so the answer does not wait on it.
                if ((retire || stored == cancelTxid) && heldBefore && runCatching(holds).getOrDefault(false)) runCatching { saver.clearInFlightOf(cancelTxid) }
                true
            }
            WalletTxPersister.Result.REFUSED_OVER_LIMIT -> retire || (raw != null && !stop() &&
                runCatching { saver.saveCancelInFlight(cancelTxid, raw, replaced) }.getOrDefault(false))
            else -> false
        }
    }

    /**
     * The cancel of a send that spent [inputs], when its txid was not handed back: a transaction the wallet holds as its
     * own that spends only coins of [inputs], at least one, and pays everything back to this wallet in one output (sent
     * equals received plus fee). None, or more than one: null. Not one of [exclude].
     */
    fun findCancel(wallet: WalletSends, inputs: Set<String>, exclude: Set<String>): String? {
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()) ?: return null
        return rows.filter { r ->
            r.txid !in exclude && r.sent > 0L && r.fee >= 0L && r.sent == r.received + r.fee &&
                HeldTx.heldAsOwn(runCatching { wallet.heldHeight(r.txid) }.getOrDefault(HeldTx.UNKNOWN)) &&
                runCatching { wallet.outputs(r.txid) }.getOrNull()?.size == 1 &&
                runCatching { wallet.inputs(r.txid) }.getOrNull().orEmpty().let { it.isNotEmpty() && inputs.containsAll(it) }
        }.singleOrNull()?.txid
    }

    // ── the marks against the wallet ──

    /** The in-flight record, as a cancel's mark reads it: its send and the sends it replaced. */
    data class InFlightRef(val txid: String, val replaced: Set<String> = emptySet())

    /** [inFlight] holds a cancel of this send that the mark does not name yet: the mark is read as naming it, unsaved. */
    private fun Cancel.withInFlight(inFlight: InFlightRef?): Cancel =
        if (inFlight == null || txid !in inFlight.replaced || cancelTxid == inFlight.txid || saved) this
        else copy(cancelTxid = inFlight.txid, saved = false, interrupted = false)

    /** The start table of design 6.4, as one answer per mark. */
    enum class State {
        /** The call never finished, or its cancel never reached the disk: X is held. The earlier cancel's mark comes back, or
         *  the mark says the cancel did not complete: X is held back and the user chooses (M1). */
        NOT_MADE,
        /** The cancel did not complete and the user has not chosen yet: X is not published; Try again and Cancel are offered. */
        INTERRUPTED,
        /** X is not held and the mark names no cancel: look for it among the wallet's transactions. */
        ADOPT,
        /** The cancel is held and its mark says "not saved yet": save, then publish. */
        ROLL_FORWARD,
        /** The cancel is held and saved: the sweep looks after it like any send. */
        WAITING,
        /** X is held again after a save that landed was lost: either may confirm. Nothing publishes X. */
        ONE_OF_TWO,
        /** X has a height: the cancel lost, and the payment went through. */
        LOST,
        /** The same, 3 confirmations deep, its card cleared and the cancel gone: nothing more to say. */
        LOST_SETTLED,
        /** Another spend of X's coins has 3 confirmations: X can never confirm. */
        CANCELLED,
        /** Neither is in the wallet (its history was cleared since): either may still confirm. */
        GONE,
        /** The wallet cannot be asked. */
        UNKNOWN,
    }

    /**
     * [held]: the wallet's answer for a txid ([HeldTx]). [deepSpends]: the coins spent by transactions with 3
     * confirmations by the gate's verified [mark], each with the txids spending it. [inFlight]: the in-flight record's
     * txid (above the checkpoint limit a cancel not yet placed counts as held, and is not published until it is).
     */
    fun stateOf(c0: Cancel, held: (String) -> Long, deepSpends: Map<String, Set<String>>, mark: Long, inFlight: InFlightRef?, lostAcked: Boolean): State {
        // An in-flight record (above the checkpoint limit) whose cancel replaced this send is evidence of that cancel,
        // whatever the mark says: it was saved, perhaps not placed yet (second review, item 1b).
        val c = c0.withInFlight(inFlight)
        val inFlightTxid = inFlight?.txid
        fun ask(t: String) = runCatching { held(t) }.getOrDefault(HeldTx.UNKNOWN)
        val x = ask(c.txid)
        val cc = c.cancelTxid.takeIf { it.isNotEmpty() }?.let(::ask)
        val cInFlight = c.cancelTxid.isNotEmpty() && c.cancelTxid == inFlightTxid
        val beaten = (cc != null && InFlightSend.confirmedAtMark(cc, mark)) ||
            c.send.inputs.any { coin -> deepSpends[coin].orEmpty().any { it != c.txid } }
        return when {
            x > 0L -> if (InFlightSend.confirmedAtMark(x, mark) && lostAcked && (cc == null || HeldTx.provenAbsent(cc)) && !cInFlight) State.LOST_SETTLED else State.LOST
            beaten -> State.CANCELLED
            HeldTx.stateOf(x) == HeldTx.State.UNKNOWN || (cc != null && HeldTx.stateOf(cc) == HeldTx.State.UNKNOWN && !cInFlight) -> State.UNKNOWN
            cc != null && (HeldTx.heldAsOwn(cc) || cInFlight) -> if (c.saved) State.WAITING else State.ROLL_FORWARD
            HeldTx.heldAsOwn(x) -> when {
                c.saved && c.cancelTxid.isNotEmpty() -> State.ONE_OF_TWO
                c.interrupted && c.cancelTxid.isEmpty() -> State.INTERRUPTED
                else -> State.NOT_MADE
            }
            c.interrupted && c.cancelTxid.isEmpty() -> State.GONE
            c.cancelTxid.isEmpty() -> State.ADOPT
            else -> State.GONE
        }
    }

    /**
     * The coins spent by transactions with 3 confirmations by the gate's verified [mark]: the newest 100 of [wallet].
     * One that cannot be read is left out, so a cancel is never called won on what could not be seen.
     */
    fun deepSpends(wallet: WalletSends, mark: Long): Map<String, Set<String>> {
        val spends = HashMap<String, MutableSet<String>>()
        for (row in WalletSends.rows(runCatching { wallet.details() }.getOrNull()).orEmpty()) {
            if (!row.confirmed || !InFlightSend.confirmedAtMark(row.height, mark)) continue
            for (coin in runCatching { wallet.inputs(row.txid) }.getOrNull().orEmpty()) spends.getOrPut(coin) { HashSet() } += row.txid
        }
        return spends
    }

    /**
     * Each mark read against the wallet, and what it calls for done, under the save lock. [atLoad]: right after the
     * wallet was loaded and before any peer: nothing is saved or published then. Returns the cancels it published.
     */
    fun tend(
        wallet: WalletSends,
        marks: SendMarks,
        records: Records,
        saver: SendOrder.Saver,
        atLoad: Boolean,
        inFlight: () -> InFlightRef? = { null },
        native: Native = Native.Bridge,
        orderNative: SendOrder.Native = SendOrder.Native.Bridge,
        stop: () -> Boolean = WipeGuard.stopSince(),
        nowMs: Long = System.currentTimeMillis(),
        publish: (ByteArray) -> String? = SendOrder.PUBLISH,
        /** Above the checkpoint limit a frozen checkpoint can bring a stopped send back at every load (L4). */
        overLimit: () -> Boolean = { false },
    ): List<String> = saver.withSaveLock {
        val published = ArrayList<String>()
        val view = marks.read()
        if (!view.readable || stop()) return@withSaveLock published
        // L4: the mark of a stopped send keeps it unpublished; it goes only once its card was cleared, the wallet
        // certainly no longer holds it, and no frozen checkpoint can bring it back.
        val spent = view.of(Kind.CANCELLED).filter { view.cancelledAcknowledged(it.txid) }
            .filter { HeldTx.provenAbsent(runCatching { wallet.heldHeight(it.txid) }.getOrDefault(HeldTx.UNKNOWN)) }
        if (spent.isNotEmpty() && !runCatching(overLimit).getOrDefault(true)) marks.dropCancelled(spent.map { it.txid })
        if (view.cancels.isEmpty()) return@withSaveLock published
        val mark = runCatching { native.verifiedMark() }.getOrDefault(0L)
        val deep = deepSpends(wallet, mark)
        val flight = runCatching(inFlight).getOrNull()
        val held: (String) -> Long = { runCatching { wallet.heldHeight(it) }.getOrDefault(HeldTx.UNKNOWN) }
        for (start in view.cancels) {
            if (stop() || SendOrder.busyWith(start.txid)) continue
            var c = start.withInFlight(flight)
            // The record names a cancel the mark did not: written into the mark before anything acts on it.
            if (c != start && !marks.putCancel(c.txid, c)) continue
            var state = stateOf(c, held, deep, mark, flight, view.lostAcknowledged(c.txid))
            if (state == State.ADOPT) {
                val found = findCancel(wallet, c.send.inputs, c.later + c.txid) ?: continue
                c = c.copy(cancelTxid = found, saved = false)
                if (!marks.putCancel(c.txid, c)) continue
                if (records.lookup(found) == null) runCatching { records.recordCancel(found, 0L, 0L) }
                state = State.ROLL_FORWARD
            }
            when (state) {
                State.NOT_MADE -> {
                    // A death, or a call with no answer: the user was not told nothing changed (M1).
                    val keep = c.notMade(toldUser = false)
                    if (c.cancelTxid.isNotEmpty() && c.cancelTxid != keep?.cancelTxid) runCatching { records.remove(c.cancelTxid) }
                    marks.putCancel(c.txid, keep, dropLater = if (keep == null) c.later else emptyList())
                }
                State.ROLL_FORWARD -> if (!atLoad) {
                    val inFile = c.cancelTxid == flight?.txid
                    val raw = if (inFile) null else runCatching { native.fetch(c.cancelTxid) }.getOrNull()
                    // The cancel's own record is a save of it, so the mark may say saved. Below the limit (a death between
                    // the record's rewrite and the checkpoint, #358 review) the checkpoint is still tried: once it lands
                    // it holds the cancel and the record is deleted. Above the limit it is refused and the record stays.
                    val holds = { HeldTx.heldAsOwn(wallet.heldHeight(c.cancelTxid)) }
                    // Only a cancel the wallet holds now: one not placed yet (the record is read as holding it, the
                    // wallet answers otherwise) is left to InFlightSend.tend to place, and a checkpoint written now would
                    // not hold it (#358 review). The record is its save either way.
                    val saved = if (inFile) {
                        if (runCatching(holds).getOrDefault(false)) runCatching { save(c.cancelTxid, null, c.later + c.txid, saver, stop, holds) }
                        true
                    } else save(c.cancelTxid, raw, c.later + c.txid, saver, stop, holds)
                    if (saved && marks.putCancel(c.txid, c.copy(saved = true)) &&
                        runCatching { SendOrder.publishCancel(c.cancelTxid, saver, orderNative, fetch = { native.fetch(it) }, publish = publish) }.getOrDefault(false)
                    ) published += c.cancelTxid
                }
                State.WAITING -> if (records.lookup(c.cancelTxid) == null) runCatching { records.recordCancel(c.cancelTxid, 0L, 0L) }
                State.LOST, State.LOST_SETTLED -> {
                    // The payment went through. A send built on it may have too: each is a removed send that could still confirm.
                    val later = view.of(Kind.LATER).filter { it.txid in c.later }
                    val removed = later.map { it.copy(kind = Kind.REMOVED, timeMs = nowMs) }
                    val settled = state == State.LOST_SETTLED
                    if (later.isNotEmpty() || settled) {
                        val landed = marks.putCancel(c.txid, if (settled) null else c.copy(later = emptySet()), dropLater = c.later, add = removed)
                        if (landed) later.forEach { runCatching { records.remove(it.txid) } }
                        if (landed && settled && c.cancelTxid.isNotEmpty()) runCatching { records.remove(c.cancelTxid) }
                    }
                }
                State.CANCELLED -> {
                    val sends = listOf(c.send) + view.of(Kind.LATER).filter { it.txid in c.later }
                    val done = sends.map { it.copy(kind = Kind.CANCELLED, timeMs = nowMs) }
                    if (marks.putCancel(c.txid, null, dropLater = c.later, add = done, drop = listOf(Kind.REMOVED, Kind.NOTE))) {
                        // One still held (as invalid) is left to the sweep, which removes a send beaten in a block.
                        for (m in sends) if (HeldTx.provenAbsent(held(m.txid))) runCatching { records.settle(m.txid) }
                    }
                }
                State.ADOPT, State.ONE_OF_TWO, State.INTERRUPTED, State.GONE, State.UNKNOWN -> Unit
            }
        }
        published
    }

    /**
     * The sweep, for a cancel the network has refused, on evidence that held ([app.aroundtheblock.wallet.core.sync.RefusalHold]):
     * it is not removed (a wallet holding neither transaction, with X perhaps alive, is what a cancel must never leave),
     * and it is not published again in this session. The usual cause is that X is already in a block this wallet has
     * not seen, or in every mempool.
     */
    fun sweepGivesUp(isCancel: Boolean, terminal: Boolean, refusedHeld: Boolean): Boolean = isCancel && terminal && refusedHeld

    // ── wired ──

    private fun inFlightTxid(context: Context, scope: WalletScope): InFlightRef? =
        runCatching { InFlightSend.load(context, scope)?.let { InFlightRef(it.txid, it.replaced) } }.getOrNull()

    fun prepare(context: Context, scope: WalletScope, txid: String, assetsHeld: Boolean): Prepared {
        val store = OutgoingTxStore(context, scope)
        return prepare(txid, assetsHeld, SendMarks(context, scope).read(), WalletSends.Bridge, store::lookup)
    }

    fun run(context: Context, scope: WalletScope, plan: Plan, assetsHeld: Boolean): Outcome {
        val persister = WalletTxPersister(context, scope = scope)
        return run(
            plan, assetsHeld, key = scope, wallet = WalletSends.Bridge, saver = SendOrder.Saver.Of(persister),
            marks = SendMarks(context, scope), records = Records.Of(OutgoingTxStore(context, scope)),
            rolledBack = { RolledBackSends(context, scope).all() },
        )
    }

    /** [tend] for [scope]'s wallet. Never throws. */
    fun tend(context: Context, scope: WalletScope, atLoad: Boolean, wallet: WalletSends = WalletSends.Bridge,
             saver: SendOrder.Saver = SendOrder.Saver.Of(WalletTxPersister(context, scope = scope))): List<String> = try {
        tend(wallet, SendMarks(context, scope), Records.Of(OutgoingTxStore(context, scope)), saver, atLoad, inFlight = { inFlightTxid(context, scope) },
            overLimit = { app.aroundtheblock.wallet.core.sync.SendHistory.overCheckpointLimit(context, scope) })
    } catch (e: Exception) {
        emptyList()
    } catch (e: LinkageError) {
        emptyList()
    }
}

/**
 * TX-QUEUE PR 8 (review H1): the asset pass a cancel needs, `SpendPreflight.completedForCancel`. The core makes a cancel
 * only when told asset detection ran to completion in this process; [held] is the last answer, which the offer asks.
 */
object CancelPreflight {
    @Volatile var held: Boolean = false
        private set

    /** Runs the pass behind the account scan's rule (never the send gate). */
    suspend fun run(pass: suspend () -> Boolean = { app.aroundtheblock.wallet.core.SpendPreflight.completedForCancel() }): Boolean =
        try {
            pass()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }.also { held = it }
}
