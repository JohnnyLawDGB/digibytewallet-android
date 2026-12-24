package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.model.DigiDollarEvent

/**
 * The wallet's own unconfirmed sends, as [SendRemoval] and the rebuild's note step read them. An interface, so a
 * JVM test stands in for the bridge.
 */
interface WalletSends {
    /** The wallet's transaction list (`txHash|amount|fee|blockHeight|timestamp|sent|received` lines, the newest
     *  100; every unconfirmed one stands at the newest end), or null when the wallet cannot give it. Empty: none. */
    fun details(): String?

    /** [txid]'s inputs, `prevTxid|vout`; null when they cannot be read. */
    fun inputs(txid: String): List<String>?

    /** [txid]'s outputs, `vout|sats|scriptHex`; null when they cannot be read. */
    fun outputs(txid: String): List<String>?

    /** Whether the wallet counts [txid] as valid. */
    fun valid(txid: String): Boolean

    /** [HeldTx]'s answer for [txid]. */
    fun heldHeight(txid: String): Long

    fun digiDollar(txid: String): Boolean
    fun asset(txid: String): Boolean

    /** The DigiDollar cents [txid] sent; null when it cannot be told. */
    fun digiDollarCents(txid: String): Long? = null

    /** Removes [txid] and everything the wallet built on it. False when nothing was removed. */
    fun remove(txid: String): Boolean

    object Bridge : WalletSends {
        override fun details(): String? {
            if (!NativeBridge.isWalletLoaded()) return null
            return listOrNull(NativeBridge.getTransactionDetails()) { NativeBridge.getTransactionCount() }
        }
        override fun outputs(txid: String): List<String>? = NativeBridge.getTransactionOutputsForHash(txid)?.toList()
        override fun valid(txid: String): Boolean = NativeBridge.isTransactionValid(txid)
        override fun inputs(txid: String): List<String>? = NativeBridge.getTransactionInputsForHash(txid)?.toList()
        override fun heldHeight(txid: String): Long = NativeBridge.heldTransactionHeight(txid)
        override fun digiDollar(txid: String): Boolean = NativeBridge.digiDollarTxType(txid) != 0
        override fun digiDollarCents(txid: String): Long? =
            DigiDollarEvent.of(NativeBridge.digiDollarEvent(txid))?.cents?.takeIf { it > 0L }
        override fun asset(txid: String): Boolean =
            NativeBridge.getSerializedTransactionForHash(txid)?.let { NativeBridge.isAssetTransaction(it) } ?: false
        override fun remove(txid: String): Boolean = NativeBridge.removeTransaction(txid)
    }

    /** One row of [details]. [confirmed]: it has a height. */
    data class Row(val txid: String, val fee: Long, val confirmed: Boolean, val sent: Long, val received: Long, val height: Long = 0L)

    companion object {
        /** The most rows the native list has (`TX_DETAILS_MAX_LINES`). */
        const val LIST_LIMIT = 100

        /**
         * Whether [rows] has every unconfirmed transaction. The list is the newest [LIST_LIMIT], and an unconfirmed
         * one is newer than every confirmed one: a full list with no confirmed row in it may have left some out.
         */
        fun listsEveryUnconfirmed(rows: List<Row>): Boolean = rows.size < LIST_LIMIT || rows.any { it.confirmed }

        /** The native list, or null for one that came back blank from a wallet that has transactions: that is a
         *  failed read, and "no sends" would let the rebuild clear them without a note. */
        fun listOrNull(text: String, count: () -> Int): String? = if (text.isBlank() && count() != 0) null else text

        /** The rows of [details]; null when the list, or a row of it, cannot be read. */
        fun rows(details: String?): List<Row>? {
            if (details == null) return null
            val rows = ArrayList<Row>()
            for (line in details.lineSequence()) {
                if (line.isBlank()) continue
                val p = line.trim().split('|')
                if (p.size < 7 || p[0].length != 64) return null
                val height = p[3].toLongOrNull() ?: return null
                rows += Row(
                    txid = p[0],
                    fee = p[2].toLongOrNull() ?: -1L,   // UINT64_MAX: the wallet does not know it
                    confirmed = height > 0L && height < InFlightSend.TX_UNCONFIRMED,
                    sent = p[5].toLongOrNull() ?: return null,
                    received = p[6].toLongOrNull() ?: return null,
                    height = height,
                )
            }
            return rows
        }
    }
}

/**
 * TX-QUEUE PR 5 (design 6.5): removing a send from the wallet, the one way. Removal gives the coins back in this
 * wallet; it does not stop the send, which can still confirm. So what the user must be told later is written down
 * first ([SendMarks.Kind.REMOVED]), for the send and for every send of the wallet that goes with it. Not written:
 * nothing is removed. One exception: a send beaten by a transaction that is in a block can never confirm, and
 * nothing is marked.
 *
 * A send that was taken back before it was ever published is not this ([SendOrder], the "rolled back" marks).
 */
object SendRemoval {

    /**
     * [txid] and every unconfirmed transaction built on it, at any depth: what the wallet drops with it. Null when
     * that cannot be told: no list ([rows] null), one that may be cut off or does not have [txid], or an unconfirmed
     * transaction whose inputs cannot be read.
     */
    fun goesWith(txid: String, rows: List<WalletSends.Row>?, inputs: (String) -> List<String>?): Set<String>? {
        if (rows == null || !WalletSends.listsEveryUnconfirmed(rows) || rows.none { it.txid == txid }) return null
        val gone = linkedSetOf(txid)
        val parents = rows.filter { !it.confirmed && it.txid != txid }.associate { r ->
            r.txid to (inputs(r.txid) ?: return null).map { it.substringBefore('|') }
        }
        do {
            val more = parents.filter { (child, from) -> child !in gone && from.any { it in gone } }.keys
        } while (gone.addAll(more))
        return gone
    }

    /** Whether a transaction the wallet holds at a height spends a coin [txid] spends. Anything that cannot be read: no. */
    fun beatenInABlock(txid: String, rows: List<WalletSends.Row>, inputs: (String) -> List<String>?): Boolean {
        val mine = inputs(txid)?.toSet()?.takeIf { it.isNotEmpty() } ?: return false
        return rows.any { it.confirmed && it.txid != txid && inputs(it.txid).orEmpty().any { i -> i in mine } }
    }

    /**
     * Which of [marks] can never confirm: another transaction that spends one of its coins has the gate's 3
     * confirmations by its [verifiedMark], or it is built on a send that can never confirm. Only a send the wallet
     * certainly does not hold, and only a spend that can be seen: anything else keeps its mark.
     */
    fun neverToConfirm(marks: List<SendMarks.Mark>, wallet: WalletSends, verifiedMark: Long): Set<String> {
        val open = marks.filter { it.inputs.isNotEmpty() && HeldTx.provenAbsent(runCatching { wallet.heldHeight(it.txid) }.getOrDefault(HeldTx.UNKNOWN)) }
        if (open.isEmpty()) return emptySet()
        val deep = WalletSends.rows(runCatching { wallet.details() }.getOrNull()).orEmpty()
            .filter { it.confirmed && InFlightSend.confirmedAtMark(it.height, verifiedMark) }
        val spent = HashMap<String, MutableSet<String>>()
        for (row in deep) for (coin in runCatching { wallet.inputs(row.txid) }.getOrNull().orEmpty()) spent.getOrPut(coin) { HashSet() } += row.txid
        val dead = HashSet<String>()
        do {
            val more = open.filter { m ->
                m.txid !in dead && m.inputs.any { coin -> spent[coin].orEmpty().any { it != m.txid } || coin.substringBefore('|') in dead }
            }.map { it.txid }
        } while (dead.addAll(more))
        return dead
    }

    /** What is known of [txid] for its mark: the app's record first, else the wallet's own row. */
    fun describe(
        kind: SendMarks.Kind,
        txid: String,
        record: OutgoingTxStore.Record?,
        row: WalletSends.Row?,
        wallet: WalletSends,
        nowMs: Long,
    ): SendMarks.Mark {
        val asset = record?.isAsset == true || runCatching { wallet.asset(txid) }.getOrDefault(false)
        val dollar = record?.isDigiDollar == true || runCatching { wallet.digiDollar(txid) }.getOrDefault(false)
        val what = when {
            dollar -> SendMarks.What.DIGIDOLLAR
            asset -> SendMarks.What.ASSET
            record != null || row != null -> SendMarks.What.DGB
            else -> SendMarks.What.UNKNOWN
        }
        val amount = when {
            what != SendMarks.What.DGB -> 0L
            record != null -> record.sentSats
            row != null && row.fee >= 0L -> (row.sent - row.received - row.fee).coerceAtLeast(0L)
            else -> 0L
        }
        return SendMarks.Mark(kind, txid, what, amount, record?.toAddress.orEmpty(), nowMs, toSelf = record?.isSelfTransfer == true,
            inputs = runCatching { wallet.inputs(txid) }.getOrNull().orEmpty().toSet())
    }

    /** What [remove] did. */
    sealed interface Outcome {
        /** Gone from the wallet and from what is saved of it: the txids that went. */
        data class Done(val txids: Set<String>) : Outcome

        /** Gone from the wallet in memory, but its save did not land: after a restart the wallet may hold it again.
         *  Not to be reported as removed. Its marks stay, and so must its records. */
        data class NotSaved(val txids: Set<String>) : Outcome

        /** Nothing was removed and nothing is marked: what would go with the send cannot be told, the marks did not
         *  land, the wallet kept the send, or a wipe has begun. */
        data object Kept : Outcome
    }

    /**
     * Marks, then removes [txid], then saves. Runs under the wallet's save lock ([saver]), and deletes the in-flight
     * record of a removed send ([dropInFlight]: no record of it is left), or the next start would put the send back.
     * The records of what went are the caller's to drop, on [Outcome.Done] only. [stop] (a wipe has begun) is asked
     * before each write and before the removal.
     */
    fun remove(
        txid: String,
        wallet: WalletSends,
        marks: SendMarks,
        recordOf: (String) -> OutgoingTxStore.Record?,
        saver: SendOrder.Saver,
        dropInFlight: (String) -> Boolean,
        stop: () -> Boolean = WipeGuard.stopSince(),
        nowMs: Long = System.currentTimeMillis(),
    ): Outcome = saver.withSaveLock {
        val inputs: (String) -> List<String>? = { runCatching { wallet.inputs(it) }.getOrNull() }
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull())
        // The wallet drops every send built on this one, marked or not: one that cannot be named is not risked.
        val going = goesWith(txid, rows, inputs)
        if (rows == null || going == null) return@withSaveLock Outcome.Kept
        val byTxid = rows.associateBy { it.txid }
        val view = marks.read()
        // PR 8 (design 6.4): a cancel that is removed is marked for the send it cancels, with that send's payee and
        // amount, never for itself; and not at all while the wallet holds that send (its record is there to read).
        fun markOf(id: String): SendMarks.Mark? = view.cancelMadeBy(id)?.let { c ->
            if (HeldTx.heldAsOwn(runCatching { wallet.heldHeight(c.txid) }.getOrDefault(HeldTx.UNKNOWN))) null
            else c.send.copy(kind = SendMarks.Kind.REMOVED, timeMs = nowMs)
        } ?: describe(SendMarks.Kind.REMOVED, id, recordOf(id), byTxid[id], wallet, nowMs)
        val written = if (beatenInABlock(txid, rows, inputs)) emptyList() else
            going.filter { it == txid || (byTxid[it]?.sent ?: 0L) > 0L }
                .filterNot { view.cancelMadeBy(it) != null && markOf(it) == null }.map { markOf(it)!! }
        val ids = written.map { it.txid }
        if (stop() || !marks.add(written)) return@withSaveLock Outcome.Kept
        if (stop()) return@withSaveLock Outcome.Kept
        if (!runCatching { wallet.remove(txid) }.getOrDefault(false)) {
            marks.drop(SendMarks.Kind.REMOVED, ids)
            return@withSaveLock Outcome.Kept
        }
        if (stop()) return@withSaveLock Outcome.NotSaved(going)
        val noRecord = going.map { runCatching { dropInFlight(it) }.getOrDefault(false) }.all { it }
        // Above the checkpoint limit nothing is ever written: the frozen checkpoint may hold the send, and
        // [resolveAtLoad] repeats a removal so marked at each load.
        val saved = runCatching { saver.save(stop) }.getOrDefault(WalletTxPersister.Result.FAILED)
        if (!noRecord || (saved != WalletTxPersister.Result.WRITTEN && saved != WalletTxPersister.Result.REFUSED_OVER_LIMIT)) {
            return@withSaveLock Outcome.NotSaved(going)
        }
        // Then the mark is the only thing that keeps the send out: not on it, not done.
        if (saved == WalletTxPersister.Result.REFUSED_OVER_LIMIT && !marks.finishOverLimit(ids)) return@withSaveLock Outcome.NotSaved(going)
        Outcome.Done(going)
    }

    /** [remove], wired for [scope]. */
    fun remove(
        context: android.content.Context,
        scope: app.aroundtheblock.wallet.core.wallets.WalletScope,
        txid: String,
        wallet: WalletSends = WalletSends.Bridge,
        stop: () -> Boolean = WipeGuard.stopSince(),
        saver: SendOrder.Saver = SendOrder.Saver.Of(WalletTxPersister(context, scope = scope)),
    ): Outcome {
        val store = OutgoingTxStore(context, scope)
        return remove(
            txid = txid,
            wallet = wallet,
            marks = SendMarks(context, scope),
            recordOf = store::lookup,
            saver = saver,
            dropInFlight = { InFlightSend.deleteIf(context, it, scope) || InFlightSend.load(context, scope)?.txid != it },
            stop = stop,
        )
    }

    /**
     * Right after the wallet is loaded from disk, before any peer and the first sweep: a send marked removed that
     * the loaded wallet holds with no height.
     *
     *  - The removal was not finished (the process died, or the save failed), or the send came back since and was
     *    saved. It may be on the network, so the safe side is to keep it: its coins stay spent and the gate stays
     *    closed on it. Its mark becomes a note ([SendMarks.removedToNotes]), so the sweep looks after it as before.
     *  - The removal was finished above the checkpoint limit and the wallet is above it still: what was loaded is a checkpoint
     *    frozen before the removal, not news of the send. It is removed again, its mark stays, and nothing new is
     *    said. Without this it would come back at every launch. [overLimit] that cannot be read is false.
     */
    fun resolveAtLoad(wallet: WalletSends, marks: SendMarks, overLimit: Boolean) {
        val held = marks.read().of(SendMarks.Kind.REMOVED).filter { m ->
            val answer = runCatching { wallet.heldHeight(m.txid) }.getOrDefault(HeldTx.UNKNOWN)
            answer == 0L || HeldTx.stateOf(answer) == HeldTx.State.INVALID
        }
        val (again, resume) = held.partition { it.overLimit && overLimit }
        val kept = again.filterNot { m ->
            runCatching { wallet.remove(m.txid) }.getOrDefault(false) ||
                HeldTx.provenAbsent(runCatching { wallet.heldHeight(m.txid) }.getOrDefault(HeldTx.UNKNOWN))
        }
        marks.removedToNotes((resume + kept).map { it.txid })
    }
}

/**
 * TX-QUEUE PR 5 (design 6.6): the rebuild from chain drops every unconfirmed send of the wallet and the app's
 * records of them, which is the only evidence of a payment that may still confirm. So, before anything is cleared,
 * each is noted ([SendMarks.Kind.NOTE]).
 */
object SendsInFlightNote {

    /**
     * The sends to note: every send of the wallet with no height that is not beaten in a block, and every record
     * the sweep still looks after or marked missing ([unsettled]). Not one the user was told was never sent
     * ([rolledBack]), nor one already marked removed. Null when the wallet's list cannot be read: the rebuild
     * must not go on.
     */
    fun of(
        wallet: WalletSends,
        unsettled: Collection<String>,
        recordOf: (String) -> OutgoingTxStore.Record?,
        rolledBack: Set<String>,
        removed: Set<String>,
        nowMs: Long,
        /** PR 8: a cancel's own mark is its evidence, and is kept by the rebuild: no note for its send, cancel or later sends. */
        inACancel: (String) -> Boolean = { false },
    ): List<SendMarks.Mark>? {
        val rows = WalletSends.rows(runCatching { wallet.details() }.getOrNull()) ?: return null
        val inputs: (String) -> List<String>? = { runCatching { wallet.inputs(it) }.getOrNull() }
        val byTxid = rows.associateBy { it.txid }
        val inFlight = rows.filter { !it.confirmed && it.sent > 0L && !beaten(it.txid, rows, inputs) }.map { it.txid }
        return (inFlight + unsettled.sorted().filterNot { beaten(it, rows, inputs) }).distinct()
            .filterNot { it in rolledBack || it in removed || runCatching { inACancel(it) }.getOrDefault(true) }
            .map { SendRemoval.describe(SendMarks.Kind.NOTE, it, recordOf(it), byTxid[it], wallet, nowMs) }
    }

    private fun beaten(txid: String, rows: List<WalletSends.Row>, inputs: (String) -> List<String>?) =
        SendRemoval.beatenInABlock(txid, rows, inputs)

    /** [of] written to [scope]'s marks in one commit. False (read or write): the rebuild stops, nothing is cleared. */
    fun write(
        context: android.content.Context,
        scope: app.aroundtheblock.wallet.core.wallets.WalletScope,
        wallet: WalletSends,
        nowMs: Long,
    ): Boolean = try {
        val store = OutgoingTxStore(context, scope)
        val marks = SendMarks(context, scope)
        val view = marks.read()
        val notes = of(
            wallet = wallet,
            // One of no known network is neither cleared by this rebuild nor this network's to name.
            unsettled = (store.pendingTxids() + store.missingTxids()).filter(store::networkKnown),
            recordOf = store::lookup,
            rolledBack = app.aroundtheblock.wallet.core.RolledBackSends(context, scope).all(),
            removed = view.of(SendMarks.Kind.REMOVED).mapTo(HashSet()) { it.txid },
            nowMs = nowMs,
            inACancel = view::inACancel,
        )
        notes != null && marks.add(notes)
    } catch (e: Exception) {
        false
    } catch (e: LinkageError) {
        false
    }
}
