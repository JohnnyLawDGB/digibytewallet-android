package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE PR 5 (design 5.7): what the wallet says before the user approves a send, because the payee may already
 * have been paid. Worked out when it is asked, from the marks, the app's records and what the wallet holds at that
 * moment; no background pass has to have run. Only "acknowledged" is stored.
 */
sealed interface SendNotice {
    /** A send the wallet let go of, and does not hold now. */
    data class Removed(val send: SendMarks.Mark) : SendNotice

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
     */
    fun owed(
        marks: SendMarks.View,
        records: List<SendMarks.Mark>,
        held: (String) -> HeldTx.State,
    ): List<SendNotice> {
        fun absent(txid: String) = runCatching { held(txid) }.getOrDefault(HeldTx.State.UNKNOWN)
            .let { it == HeldTx.State.NOT_HELD || it == HeldTx.State.UNKNOWN }
        val removed = marks.of(SendMarks.Kind.REMOVED)
        val removedIds = removed.mapTo(HashSet()) { it.txid }
        val missing = (records + marks.of(SendMarks.Kind.NOTE)).groupBy { it.txid }.values
            .map { same -> same.firstOrNull { it.payee.isNotEmpty() } ?: same.first() }
            .filterNot { it.txid in removedIds }
        return buildList {
            removed.filter { !marks.removedAcknowledged(it.txid) && absent(it.txid) }
                .forEach { add(SendNotice.Removed(it)) }
            missing.filter { !marks.missingAcknowledged(it.txid) && absent(it.txid) }
                .forEach { add(SendNotice.Missing(it)) }
            if (marks.restored) add(SendNotice.Restored)
            if (!marks.readable || marks.unreadable.isNotEmpty()) add(SendNotice.Unreadable)
        }
    }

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
            .sorted().map { describe(it, store.lookup(it)) }
        // Whose records these are cannot be told: no payee is shown, and the user hears that something is there.
        if (records.isNotEmpty() && SendMarks.recordIdentity(context, scope) == null) return listOf(SendNotice.Unreadable)
        owed(SendMarks(context, scope).read(), records, { txid -> HeldTx.state { held(txid) } })
    } catch (e: Exception) {
        listOf(SendNotice.Unreadable)
    }

    private fun describe(txid: String, r: OutgoingTxStore.Record?): SendMarks.Mark = SendMarks.Mark(
        kind = SendMarks.Kind.NOTE,
        txid = txid,
        what = when {
            r == null -> SendMarks.What.UNKNOWN
            r.isDigiDollar -> SendMarks.What.DIGIDOLLAR
            else -> SendMarks.What.DGB
        },
        amountSats = if (r == null || r.isDigiDollar) 0L else r.sentSats,
        payee = r?.toAddress.orEmpty(),
    )

    /** The user acknowledged [notices]. */
    fun acknowledge(context: Context, scope: WalletScope, notices: List<SendNotice>): Boolean =
        SendMarks(context, scope).acknowledge(
            removed = notices.filterIsInstance<SendNotice.Removed>().map { it.send.txid },
            missing = notices.filterIsInstance<SendNotice.Missing>().map { it.send.txid },
            restored = SendNotice.Restored in notices,
        )

    /** Drops marks of sends that have 3 confirmations by the gate's own mark ([InFlightSend.confirmedAtMark]). */
    fun prune(context: Context, scope: WalletScope, native: InFlightSend.Native = InFlightSend.Native.Bridge): Boolean {
        val mark = runCatching { native.verifiedMark() }.getOrDefault(0L)
        return SendMarks(context, scope).prune { InFlightSend.confirmedAtMark(native.heldHeight(it), mark) }
    }
}
