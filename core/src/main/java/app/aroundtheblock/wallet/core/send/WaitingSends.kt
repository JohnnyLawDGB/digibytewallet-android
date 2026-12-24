package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE PR 6 (design 5.3, 5.4, 5.7): what the wallet says and does about its waiting send. Worked out each time it is
 * asked, from the stored request, the gate and the wallet's own transactions: "ready" is never stored, so it cannot be
 * wrong after a restart.
 */
object WaitingSends {

    enum class Phase {
        /** The gate is closed, an account scan holds every send back, or the wallet is not at the tip. */
        WAITING,
        /** The gate is open, no account scan is owed, and the wallet is at the tip (design 5.2): the user may review it. */
        READY,
        /** It carries a signed txid the wallet does not hold (the restart table of 5.3): not reviewable yet. */
        CHECKING,
        /** Its own send is being made, or the wallet holds it and the request is about to go. */
        SENDING,
    }

    /** What the request's signed txid means now: the restart table of design 5.3. */
    sealed interface Signed {
        /** No signed txid: a plain request. */
        data object Plain : Signed
        /** Its send order is running in this process. */
        data object InOrder : Signed
        /** The send was taken back (a "rolled back" mark): never adopted. The txid goes; a plain request again. */
        data class RolledBack(val txid: String) : Signed
        /** The wallet holds the send (valid or not): it was published, or the sweep publishes it. The request goes. */
        data class Held(val txid: String) : Signed
        /** The wallet does not hold it: checking, for [SendClocks.BLOCKS] blocks at the tip in this process. */
        data class Checking(val txid: String) : Signed
        /** Checked, and not found: a plain request again, and its row says so once. */
        data class NotFound(val txid: String) : Signed
    }

    /**
     * The restart table of design 5.3, matched by txid only. The "rolled back" row is read before the other two. A mark
     * store that cannot be read, and a wallet that cannot be asked, keep it [Signed.Checking]: neither adopts nor frees it.
     */
    fun signedState(
        request: WaitingSend,
        rolledBack: Set<String>?,
        held: (String) -> HeldTx.State,
        inOrder: (String) -> Boolean,
        checked: (String) -> Boolean,
    ): Signed {
        val txid = request.signedTxid
        if (txid.isEmpty()) return Signed.Plain
        if (runCatching { inOrder(txid) }.getOrDefault(true)) return Signed.InOrder
        if (rolledBack == null) return Signed.Checking(txid)
        if (txid in rolledBack) return Signed.RolledBack(txid)
        return when (runCatching { held(txid) }.getOrDefault(HeldTx.State.UNKNOWN)) {
            HeldTx.State.VALID, HeldTx.State.INVALID -> Signed.Held(txid)
            HeldTx.State.NOT_HELD -> if (runCatching { checked(txid) }.getOrDefault(false)) Signed.NotFound(txid) else Signed.Checking(txid)
            HeldTx.State.UNKNOWN -> Signed.Checking(txid)
        }
    }

    /** The request's phase: ready only with the gate open AND the wallet at the tip (design 5.3), and with no [scan] to wait
     *  for ([AccountScan.sendWait]): every review is refused until then. */
    fun phase(signed: Signed, gate: SendGate.State, atTip: Boolean, scan: AccountScan.SendWait?): Phase = when (signed) {
        Signed.InOrder, is Signed.Held -> Phase.SENDING
        is Signed.Checking -> Phase.CHECKING
        Signed.Plain, is Signed.RolledBack, is Signed.NotFound ->
            if (gate is SendGate.State.Open && atTip && scan == null) Phase.READY else Phase.WAITING
    }

    /** Whether a review may open on a request in [phase]: only a ready one (design 5.3). */
    fun reviewOpens(phase: Phase): Boolean = phase == Phase.READY

    /** Whether the review of [reviewed] is the review of the request [held] now (D4's one exception): by identity. */
    fun ownReview(reviewed: WaitingSend.Id?, held: WaitingSend?): Boolean = reviewed != null && held?.id == reviewed

    /**
     * Design 5.4 (f): how much is missing for [sats], the network fee included, from the wallet's spendable coins
     * ([coins]: `txid|vout|sats|script` lines). The fee counted is that of a send spending every one of them, at the
     * default rate, so the figure is never less than what is missing. Null when the coins cannot be read.
     */
    fun shortfall(sats: Long, coins: String?, feePerKb: Long = FeeQuote.DEFAULT_FEE_PER_KB): Long? {
        if (coins == null) return null
        var held = 0L
        var count = 0
        for (line in coins.lineSequence()) {
            if (line.isBlank()) continue
            held += line.trim().split('|').getOrNull(2)?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
            count++
        }
        val vsize = TX_OVERHEAD_VBYTES + count.coerceAtLeast(1) * INPUT_VBYTES + 2 * OUTPUT_VBYTES
        val fee = (vsize * feePerKb + 999L) / 1000L
        return sats + fee - held
    }

    /** [shortfall] over the wallet's spendable coins now; null when they cannot be read. Reads the bridge: never on Main.
     *  Display only, after a review whose own pass ran and whose build failed for want of funds: nothing is built or signed. */
    fun shortfallNow(sats: Long): Long? =
        shortfall(sats, runCatching { app.aroundtheblock.wallet.core.bridge.NativeBridge.getSpendableDigiByteUtxos() }.getOrNull())

    /** The largest a standard input, output and frame are (P2PKH): the fee above is an upper bound. */
    private const val TX_OVERHEAD_VBYTES = 11L
    private const val INPUT_VBYTES = 148L
    private const val OUTPUT_VBYTES = 34L

    /** The request as it stands, for the row, the banner and the review. */
    data class Status(val request: WaitingSend, val phase: Phase, val gate: SendGate.State, val scan: AccountScan.SendWait? = null)

    /** The store's side of [settle]. */
    interface Slot {
        fun clearSigned(txid: String, notFound: Boolean): Boolean
        fun sent(txid: String): Boolean
    }

    /**
     * Does what the restart table says for [signed] (design 5.3). [Signed.Held]: the record of the send is written
     * when step 5 did not happen ([recordIfMissing]), then the request goes. Returns whether the store changed.
     */
    fun settle(signed: Signed, slot: Slot, recordIfMissing: (String) -> Unit): Boolean = when (signed) {
        is Signed.RolledBack -> slot.clearSigned(signed.txid, notFound = false)
        is Signed.NotFound -> slot.clearSigned(signed.txid, notFound = true)
        is Signed.Held -> { runCatching { recordIfMissing(signed.txid) }; slot.sent(signed.txid) }
        else -> false
    }

    /**
     * The request of [scope]'s wallet now, settled by the restart table. Null when none is waiting. [atTip]: the one
     * definition of "at the tip" (`SyncService.atSendTip`). [checked]: [SendClocks.overdue] of the process's
     * [Check]. Never throws: a read that fails is no request, and nothing may start on it ([WaitingSendStore.allows]).
     */
    fun now(
        context: Context,
        scope: WalletScope,
        gate: SendGate.State,
        atTip: Boolean,
        scan: AccountScan.SendWait?,
        held: (String) -> HeldTx.State = { txid -> HeldTx.state { HeldTx.read(txid) } },
        checked: (String) -> Boolean = Check.PROCESS::overdue,
    ): Status? = try {
        val store = WaitingSendStore(context, scope)
        val first = store.read().request
        if (first == null) null else {
            val rolledBack = runCatching { RolledBackSends(context, scope).all() }.getOrNull()
            val signed = signedState(first, rolledBack, held, SendOrder::inProgress, checked)
            val records = OutgoingTxStore(context, scope)
            // The record of what was signed (design 5.3 step 5), from what step 2 stored beside the txid: never from the
            // request, whose payee or amount the user may have changed at review.
            val changed = settle(signed, slotOf(store)) { txid ->
                if (records.lookup(txid) == null && first.signedTxid == txid) recordSigned(records, txid, first)
            }
            val request = if (changed) store.read().request else first
            request?.let {
                val again = if (changed) signedState(it, rolledBack, held, SendOrder::inProgress, checked) else signed
                Status(it, phase(again, gate, atTip, scan), gate, scan)
            }
        }
    } catch (e: Exception) {
        null
    }

    /** The record [r]'s send would have made itself: a token send's amount is never recorded as DGB sent (PR 9). */
    private fun recordSigned(records: OutgoingTxStore, txid: String, r: WaitingSend) = when (r.kind) {
        WaitingSend.Kind.DGB -> records.record(txid, r.signedAmount, r.signedFee, r.signedPayee)
        WaitingSend.Kind.DIGIDOLLAR -> records.record(txid, 0L, r.signedFee, r.signedPayee, isDigiDollar = true)
        WaitingSend.Kind.ASSET -> records.record(txid, DA_MARKER_SATS, r.signedFee, r.signedPayee, isAsset = true)
    }

    fun slotOf(store: WaitingSendStore): Slot = object : Slot {
        override fun clearSigned(txid: String, notFound: Boolean) = store.clearSigned(txid, notFound)
        override fun sent(txid: String) = store.sent(txid)
    }

    /**
     * The 20-block count of "checking" (design 5.3: "at the tip for 20 blocks in this process, the count of section
     * 6.2"). In memory only, on purpose: a restart starts it again, which only waits longer. Fed by the process's look.
     */
    class Check(private val clocks: SendClocks = SendClocks()) {
        fun look(nowMs: Long, atTip: Boolean, verified: Long, checking: Set<String>) {
            clocks.look(nowMs, atTip, verified, checking)
        }

        fun overdue(txid: String): Boolean = clocks.overdue(txid)

        companion object {
            val PROCESS = Check()
        }
    }

    // ── The offer (design 5.4 (a)) ──

    /** The first line of the offer: which words the wallet can stand behind. */
    enum class OfferLine {
        /** "Your last send is still confirming (n of 3)." */
        CONFIRMING,
        /** Behind the tip, and the last send has no height: no count. */
        BEHIND_NO_HEIGHT,
        /** The send has a height and reads 0: the mark was lowered and the headers climb back (5.2). No count. */
        MARK_LOWERED,
        /** A rescan runs and the last send keeps 1 or 2 confirmations (6.6). */
        RESCANNING,
    }

    /**
     * [heldHeight]: the wallet's answer for the send the gate waits on ([HeldTx]). [rescanning]: a rescan the user
     * started is running ([UserRescan.PROCESS]).
     */
    fun offerLine(wait: SendAdmission.Answer.Wait, heldHeight: Long, atTip: Boolean, rescanning: Boolean): OfferLine = when {
        rescanning && wait.confirmations in 1 until SendGate.CONFIRMATIONS -> OfferLine.RESCANNING
        SendAdmission.catchingUp(wait) { heldHeight } -> OfferLine.MARK_LOWERED
        !atTip && heldHeight == 0L -> OfferLine.BEHIND_NO_HEIGHT
        else -> OfferLine.CONFIRMING
    }

    // ── The notices that need a request (design 5.7, rows 5 and 6) ──

    sealed interface Notice {
        /** A send of this wallet paid the request's payee: the one it waited behind, or one registered after it was
         *  stored. [amount]: what that send paid the address, in the unit of [what]: satoshis, or DigiDollar cents. 0 for
         *  an asset, and for DigiDollar that cannot be counted. [timeMs]: the wallet's time of that send. */
        data class SameAddress(val txid: String, val amount: Long, val timeMs: Long, val what: SendMarks.What = SendMarks.What.DGB) : Notice

        /** The history was rebuilt while the request waited. */
        data object HistoryRebuilt : Notice

        /** The wallet could not check whether this address was paid since the request was stored: said, never skipped. */
        data object CouldNotCheck : Notice
    }

    /**
     * The request's own notices, worked out now (design 5.7). [payee]: what this review pays (the request's address,
     * or what the user changed it to). The address is read from the wallet's transactions, not from a record, so it
     * also finds a send made on another device. [script]: an address's output script, null when it is not one.
     * Only the wallet's newest transactions are listed ([WalletSends.LIST_LIMIT]); a request waits behind the newest.
     * [marks] (PR 8): the cancels. A request stored behind a cancel waited behind the send it cancels too, and a send
     * a cancel stopped for good paid nobody. With marks that cannot be read neither is known here; [SendNotice.Unreadable]
     * is then said before the PIN.
     */
    fun notices(
        request: WaitingSend,
        payee: String,
        wallet: WalletSends,
        marks: SendMarks.View? = null,
        script: (String) -> ByteArray?,
    ): List<Notice> = buildList {
        // Fails closed: anything that cannot be read says the wallet could not check, never "nothing to say".
        sameAddress(request, payee, wallet, marks, script)?.let { addAll(it) } ?: add(Notice.CouldNotCheck)
        if (request.historyRebuilt) add(Notice.HistoryRebuilt)
    }

    /** The same-address notices, or null when the address, the list, a row of it or a send's outputs cannot be read. */
    private fun sameAddress(
        request: WaitingSend, payee: String, wallet: WalletSends, marks: SendMarks.View?, script: (String) -> ByteArray?,
    ): List<Notice>? {
        val target = runCatching { script(payee) }.getOrNull()?.let(::toHex) ?: return null
        val rows = sendRows(runCatching { wallet.details() }.getOrNull()) ?: return null
        val behind = setOfNotNull(request.behindTxid, marks?.cancelMadeBy(request.behindTxid)?.txid)
        val found = ArrayList<Notice>()
        for (row in rows) {
            if (row.txid !in behind && row.timeMs < request.askedAtMs) continue
            // Stopped for good (its cancel has 3 confirmations), though a peer may have relayed it back. Not a send whose
            // cancel is undecided, and never one the chain has.
            if (!row.confirmed && marks?.has(SendMarks.Kind.CANCELLED, row.txid) == true) continue
            val outputs = runCatching { wallet.outputs(row.txid) }.getOrNull() ?: return null
            var paid = 0L
            var pays = false
            for (line in outputs) {
                val p = line.split('|')
                val sats = p.getOrNull(1)?.toLongOrNull() ?: return null
                val hex = p.getOrNull(2) ?: return null
                if (hex.equals(target, ignoreCase = true)) { pays = true; paid += sats }
            }
            // Not "paid above 0": a DigiDollar output holds no satoshis (PR 9).
            if (pays) found += runCatching { sameAddressOf(row, paid, wallet) }.getOrNull() ?: return null
        }
        return found
    }

    private fun sameAddressOf(row: SendRow, sats: Long, wallet: WalletSends): Notice = when {
        wallet.digiDollar(row.txid) -> Notice.SameAddress(row.txid, wallet.digiDollarCents(row.txid) ?: 0L, row.timeMs, SendMarks.What.DIGIDOLLAR)
        wallet.asset(row.txid) -> Notice.SameAddress(row.txid, 0L, row.timeMs, SendMarks.What.ASSET)
        else -> Notice.SameAddress(row.txid, sats, row.timeMs)
    }

    /** A send of this wallet, as the list gives it: its txid, the time the wallet has for it, and whether it has a height. */
    internal data class SendRow(val txid: String, val timeMs: Long, val confirmed: Boolean)

    /** The rows of [details] that spend this wallet's coins (`sent` above 0); null when the list or a row of it cannot
     *  be read. */
    internal fun sendRows(details: String?): List<SendRow>? {
        if (details == null) return null
        val rows = ArrayList<SendRow>()
        for (line in details.lineSequence()) {
            if (line.isBlank()) continue
            val p = line.trim().split('|')
            if (p.size < 7 || !WaitingSend.isTxid(p[0])) return null
            val sent = p[5].toLongOrNull() ?: return null
            val time = p[4].toLongOrNull() ?: return null
            val height = p[3].toLongOrNull() ?: return null
            if (sent > 0L) rows += SendRow(p[0], time * 1000L, confirmed = height in 1L until Int.MAX_VALUE.toLong())
        }
        return rows
    }

    private fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
