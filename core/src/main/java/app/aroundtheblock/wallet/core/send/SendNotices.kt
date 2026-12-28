package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE PR 5 (design 5.7): what the wallet says before the user approves a send, because the payee may already
 * have been paid. Worked out when it is asked, from the marks, the app's records and what the wallet holds at that
 * moment; no background pass has to have run. A removed or missing send is said before every send, and shown on
 * the home screen, until the wallet holds it again or the user clears its card.
 */
sealed interface SendNotice {
    /** Said before a send's PIN prompt, not only on the card. */
    val beforeSend: Boolean get() = true

    /** A send the wallet let go of, and does not hold now. */
    data class Removed(val send: SendMarks.Mark) : SendNotice

    /** PR 8: a send the user asked to cancel confirmed after all: it was paid. */
    data class Lost(val send: SendMarks.Mark) : SendNotice

    /** PR 8: a send that left the wallet with a cancelled one it was built on; not decided yet. Card only. */
    data class Later(val send: SendMarks.Mark) : SendNotice { override val beforeSend: Boolean get() = false }

    /** PR 8 (M1): a cancel did not complete; the send is held back until the user chooses. Card only. */
    data class Interrupted(val send: SendMarks.Mark) : SendNotice { override val beforeSend: Boolean get() = false }

    /** PR 8: a cancel won with 3 confirmations: this send can never go through. Card only. */
    data class Cancelled(val send: SendMarks.Mark) : SendNotice { override val beforeSend: Boolean get() = false }

    /** A send the app made (or a rebuild noted) that the wallet's history does not have. */
    data class Missing(val send: SendMarks.Mark) : SendNotice

    /** This wallet was restored, and a payment still unconfirmed then cannot be shown. */
    data object Restored : SendNotice

    /** Some marks could not be read. Said each time: there is nothing to acknowledge. */
    data object Unreadable : SendNotice
}

object SendNotices {

    /**
     * The notices owed now. [records]: the app's unsettled and missing sends, described. [held]: the wallet's
     * answer for a txid ([HeldTx]); one it cannot give counts as "not held" here, which only ever says more.
     * [confirmed]: the wallet holds the txid at a height (PR 8: a cancel that lost).
     */
    fun owed(
        marks: SendMarks.View,
        records: List<SendMarks.Mark>,
        held: (String) -> HeldTx.State,
        confirmed: (String) -> Boolean = { false },
    ): List<SendNotice> {
        fun absent(txid: String) = runCatching { held(txid) }.getOrDefault(HeldTx.State.UNKNOWN)
            .let { it == HeldTx.State.NOT_HELD || it == HeldTx.State.UNKNOWN }
        val removed = marks.of(SendMarks.Kind.REMOVED)
        val removedIds = removed.mapTo(HashSet()) { it.txid }
        // PR 8: a cancel whose send and cancel are both gone from the history (it was cleared since): either may confirm.
        val gone = marks.cancels.filter { c -> absent(c.txid) && (c.cancelTxid.isEmpty() || absent(c.cancelTxid)) }.map { it.send }
        val missing = (records.filterNot { marks.inACancel(it.txid) } + marks.of(SendMarks.Kind.NOTE) + gone).groupBy { it.txid }.values
            .map { same -> same.firstOrNull { it.payee.isNotEmpty() } ?: same.first() }
            .filterNot { it.txid in removedIds }
        return buildList {
            removed.filter { !marks.removedAcknowledged(it.txid) && absent(it.txid) }
                .forEach { add(SendNotice.Removed(it)) }
            missing.filter { !marks.missingAcknowledged(it.txid) && absent(it.txid) }
                .forEach { add(SendNotice.Missing(it)) }
            lost(marks, confirmed).forEach { add(SendNotice.Lost(it)) }
            marks.of(SendMarks.Kind.LATER).filter { absent(it.txid) }.forEach { add(SendNotice.Later(it)) }
            marks.of(SendMarks.Kind.CANCELLED).filterNot { marks.cancelledAcknowledged(it.txid) }.forEach { add(SendNotice.Cancelled(it)) }
            marks.cancels.filter { it.interrupted && it.cancelTxid.isEmpty() && !absent(it.txid) }.forEach { add(SendNotice.Interrupted(it.send)) }
            if (marks.restored) add(SendNotice.Restored)
            if (!marks.readable || marks.unreadable.isNotEmpty()) add(SendNotice.Unreadable)
        }
    }

    /** The cancels that lost and whose card the user has not cleared: the card, the notice and the notification (PR 10). */
    fun lost(marks: SendMarks.View, confirmed: (String) -> Boolean): List<SendMarks.Mark> =
        marks.cancels.filter { !marks.lostAcknowledged(it.txid) && runCatching { confirmed(it.txid) }.getOrDefault(false) }.map { it.send }

    /** [owed] for [scope]'s wallet, read now. A read that throws is [SendNotice.Unreadable], never "nothing". */
    fun read(
        context: Context,
        scope: WalletScope,
        held: (String) -> Long = HeldTx::read,
    ): List<SendNotice> = try {
        val store = OutgoingTxStore(context, scope)
        // Told "nothing was sent", still being sent, or told "it may still go out, check your activity": not this notice.
        val rolledBack = RolledBackSends(context, scope).all()
        val records = (store.pendingTxids() + store.missingTxids())
            .filterNot { it in rolledBack || SendOrder.inProgress(it) || store.intentWaits(it) }
            .sorted().map { describe(it, if (store.networkKnown(it)) store.lookup(it) else null) }
        // The store itself gives none when they are known to be another wallet's. Whose they are cannot be told: no
        // payee is shown, and the user hears that something is there.
        if (records.isNotEmpty() && SendMarks.recordIdentity(context, scope) == null) return listOf(SendNotice.Unreadable)
        owed(SendMarks(context, scope).read(), records, { txid -> HeldTx.state { held(txid) } }, { txid -> runCatching { held(txid) > 0L }.getOrDefault(false) })
    } catch (e: Exception) {
        listOf(SendNotice.Unreadable)
    }

    /** [r] null: no record, or one that may be another network's. Nothing about it is named then. */
    private fun describe(txid: String, r: OutgoingTxStore.Record?): SendMarks.Mark = SendMarks.Mark(
        kind = SendMarks.Kind.NOTE,
        txid = txid,
        what = when {
            r == null -> SendMarks.What.UNKNOWN
            r.isDigiDollar -> SendMarks.What.DIGIDOLLAR
            r.isAsset -> SendMarks.What.ASSET
            else -> SendMarks.What.DGB
        },
        amountSats = if (r == null || r.isDigiDollar || r.isAsset) 0L else r.sentSats,
        payee = r?.toAddress.orEmpty(),
        toSelf = r?.isSelfTransfer == true,
    )

    /** "I understand" before a send: that send goes on. Only the restore's notice, which is said once, is stored. */
    fun understood(context: Context, scope: WalletScope, notices: List<SendNotice>): Boolean =
        SendMarks(context, scope).acknowledge(emptyList(), emptyList(), restored = SendNotice.Restored in notices)

    /** The user cleared the card of [notice]: it is not said again, on the card or before a send. */
    fun clearCard(context: Context, scope: WalletScope, notice: SendNotice): Boolean {
        val marks = SendMarks(context, scope)
        return when (notice) {
            is SendNotice.Lost -> marks.acknowledgeLost(notice.send.txid)
            // L4: the mark stays (it keeps the stopped send unpublished); only its card is cleared.
            is SendNotice.Cancelled -> marks.acknowledgeCancelled(notice.send.txid)
            is SendNotice.Later, is SendNotice.Interrupted -> false   // not decided yet: it stays until it is
            else -> marks.acknowledge(
                removed = listOfNotNull((notice as? SendNotice.Removed)?.send?.txid),
                missing = listOfNotNull((notice as? SendNotice.Missing)?.send?.txid),
                restored = false,
            )
        }
    }

    /**
     * Drops the marks of sends nothing more is to be said about: those with 3 confirmations by the gate's own mark
     * ([InFlightSend.confirmedAtMark]), and those that can never confirm ([SendRemoval.neverToConfirm]), whose
     * records are settled as well. One of those whose removal finished above the checkpoint limit keeps its mark
     * and only stops being said: the frozen checkpoint may hold it, and the mark is what keeps it out at each load
     * ([SendRemoval.resolveAtLoad]).
     */
    fun prune(
        context: Context,
        scope: WalletScope,
        native: InFlightSend.Native = InFlightSend.Native.Bridge,
        wallet: WalletSends = WalletSends.Bridge,
    ): Boolean {
        val mark = runCatching { native.verifiedMark() }.getOrDefault(0L)
        val marks = SendMarks(context, scope)
        val view = marks.read()
        val dead = SendRemoval.neverToConfirm(view.marks, wallet, mark)
        val quiet = view.of(SendMarks.Kind.REMOVED).filter { it.overLimit && it.txid in dead }.mapTo(HashSet()) { it.txid }
        marks.acknowledge(removed = quiet.filterNot(view::removedAcknowledged), missing = emptyList(), restored = false)
        if (dead.isNotEmpty()) OutgoingTxStore(context, scope).run { (pendingTxids() + missingTxids()).filter { it in dead }.forEach(::markSettled) }
        return marks.prune { (it in dead && it !in quiet) || InFlightSend.confirmedAtMark(native.heldHeight(it), mark) }
    }
}
