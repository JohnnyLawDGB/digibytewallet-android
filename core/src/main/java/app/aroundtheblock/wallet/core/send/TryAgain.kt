package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE PR 7 (design 6.2): the user's "Try again" on a send that has not confirmed: the same signed bytes go to
 * the network once more, from the wallet's own copy, its unconfirmed ancestors first ([SendOrder.republishStranded]).
 * It needs no record of the app, so it works for a send made on another device or before a restore, and for a missing
 * send the wallet holds again, which no sweep publishes by itself.
 *
 * It builds nothing, signs nothing and changes nothing in the wallet, so the send gate reads what it read before. It
 * asks for no PIN: all it can do is repeat a payment that was approved already, which is also what the sweep does
 * on its own.
 */
object TryAgain {

    enum class Result {
        /** Handed to the peers. Not proof that one of them keeps it. */
        SENT,
        /** The chain it stands on is longer than nodes take: the oldest sends of it went out, this one did not. */
        EARLIER_ONLY,
        /** No peer to hand it to. */
        NO_PEER,
        /** A send it is built on cannot go out now, so it did not either. */
        PARENT_HELD_BACK,
        /** Not published: marked, reported confirmed, in an order of its own, or no longer valid and unconfirmed. */
        NOT_NOW,
    }

    fun run(
        txid: String,
        saver: SendOrder.Saver,
        marks: app.aroundtheblock.wallet.core.RolledBackSends,
        reported: (String) -> Boolean,
        handshakedPeers: () -> Int,
        native: SendOrder.Native = SendOrder.Native.Bridge,
        fetch: (String) -> ByteArray? = { NativeBridge.getSerializedTransactionForHash(it) },
        publish: (ByteArray) -> Boolean = SendOrder.FLOOD_HELD,
        /** PR 8 (M1): the user chose to send a send whose cancel did not complete; its note goes first. */
        release: (String) -> Boolean = { true },
    ): Result {
        if (runCatching(handshakedPeers).getOrDefault(0) <= 0) return Result.NO_PEER
        if (!saver.withSaveLock { runCatching { release(txid) }.getOrDefault(false) }) return Result.NOT_NOW
        val done = runCatching {
            SendOrder.republishStranded(
                txid, saver, marks, native,
                // Asked under the save lock: the endpoint may have answered since the button was drawn.
                mayCarry = { it != txid || !reported(it) },
                fetch = fetch, publish = publish,
            )
        }.getOrNull()
        return when (done) {
            SendOrder.Republish.PUBLISHED -> Result.SENT
            SendOrder.Republish.ANCESTORS_ONLY -> Result.EARLIER_ONLY
            SendOrder.Republish.PARENT_HELD_BACK -> Result.PARENT_HELD_BACK
            else -> Result.NOT_NOW
        }
    }

    fun run(context: Context, scope: WalletScope, txid: String): Result {
        val persister = WalletTxPersister(context, scope = scope)
        val marks = SendMarks(context, scope)
        return run(
            txid, SendOrder.Saver.Of(persister), persister.rolledBackSends(),
            reported = { marks.read().reportedHeight(it) != null },
            handshakedPeers = { NativeBridge.getHandshakedPeerCount() },
            release = marks::releaseInterrupted,
        )
    }
}
