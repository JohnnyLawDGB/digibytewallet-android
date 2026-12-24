package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE PR 6 (design 5.3, 5.4, 5.7): what the wallet says and does about its waiting send. Worked out each time it is
 * asked, from the stored request, the gate and the wallet's own transactions: "ready" is never stored, so it cannot be
 * wrong after a restart.
 */
object WaitingSends {

    enum class Phase {
        /** The gate is closed, or the wallet is not at the tip. */
        WAITING,
        /** The gate is open and the wallet is at the tip (design 5.2): the user may review it. */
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

    /** The request's phase: ready only with the gate open AND the wallet at the tip (design 5.3). */
    fun phase(signed: Signed, gate: SendGate.State, atTip: Boolean): Phase = when (signed) {
        Signed.InOrder, is Signed.Held -> Phase.SENDING
        is Signed.Checking -> Phase.CHECKING
        Signed.Plain, is Signed.RolledBack, is Signed.NotFound ->
            if (gate is SendGate.State.Open && atTip) Phase.READY else Phase.WAITING
    }

    /** The request as it stands, for the row, the banner and the review. */
    data class Status(val request: WaitingSend, val phase: Phase, val gate: SendGate.State)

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
        held: (String) -> HeldTx.State = { txid -> HeldTx.state { HeldTx.read(txid) } },
        checked: (String) -> Boolean = Check.PROCESS::overdue,
        fee: (String) -> Long = { 0L },
    ): Status? = try {
        val store = WaitingSendStore(context, scope)
        val first = store.read().request
        if (first == null) null else {
            val rolledBack = runCatching { RolledBackSends(context, scope).all() }.getOrNull()
            val signed = signedState(first, rolledBack, held, SendOrder::inProgress, checked)
            val records = OutgoingTxStore(context, scope)
            val changed = settle(signed, slotOf(store)) { txid ->
                if (records.lookup(txid) == null) records.record(txid, first.amountSats, fee(txid), first.payee)
            }
            val request = if (changed) store.read().request else first
            request?.let {
                val again = if (changed) signedState(it, rolledBack, held, SendOrder::inProgress, checked) else signed
                Status(it, phase(again, gate, atTip), gate)
            }
        }
    } catch (e: Exception) {
        null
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
         *  stored. [amountSats]: what that send paid the address. [timeMs]: the wallet's time of that send. */
        data class SameAddress(val txid: String, val amountSats: Long, val timeMs: Long) : Notice

        /** The history was rebuilt while the request waited. */
        data object HistoryRebuilt : Notice
    }

    /**
     * The request's own notices, worked out now (design 5.7). [payee]: what this review pays (the request's address,
     * or what the user changed it to). The address is read from the wallet's transactions, not from a record, so it
     * also finds a send made on another device. [script]: an address's output script, null when it is not one.
     * Only the wallet's newest transactions are listed ([WalletSends.LIST_LIMIT]); a request waits behind the newest.
     */
    fun notices(request: WaitingSend, payee: String, wallet: WalletSends, script: (String) -> ByteArray?): List<Notice> = buildList {
        val target = runCatching { script(payee) }.getOrNull()
        if (target != null) {
            val details = runCatching { wallet.details() }.getOrNull()
            for (row in sendRows(details)) {
                if (row.txid != request.behindTxid && row.timeMs < request.askedAtMs) continue
                val paid = runCatching { wallet.outputs(row.txid) }.getOrNull().orEmpty().sumOf { line ->
                    val p = line.split('|')
                    val sats = p.getOrNull(1)?.toLongOrNull() ?: 0L
                    val hex = p.getOrNull(2).orEmpty()
                    if (hex.equals(toHex(target), ignoreCase = true)) sats else 0L
                }
                if (paid > 0L) add(Notice.SameAddress(row.txid, paid, row.timeMs))
            }
        }
        if (request.historyRebuilt) add(Notice.HistoryRebuilt)
    }

    /** A send of this wallet, as the list gives it: its txid and the time the wallet has for it. */
    internal data class SendRow(val txid: String, val timeMs: Long)

    /** The rows of [details] that spend this wallet's coins (`sent` above 0). Unreadable lines are skipped. */
    internal fun sendRows(details: String?): List<SendRow> {
        if (details == null) return emptyList()
        return details.lineSequence().mapNotNull { line ->
            val p = line.trim().split('|')
            if (p.size < 7 || !WaitingSend.isTxid(p[0])) return@mapNotNull null
            val sent = p[5].toLongOrNull() ?: return@mapNotNull null
            val time = p[4].toLongOrNull() ?: return@mapNotNull null
            if (sent <= 0L) null else SendRow(p[0], time * 1000L)
        }.toList()
    }

    private fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
