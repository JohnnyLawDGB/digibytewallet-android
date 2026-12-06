package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.bridge.NativeBridge

/**
 * TX-QUEUE (design 5.6): the order of every send that hands signed bytes to the network. Every send is in
 * the wallet's saved set before it goes on the network:
 *
 *  3. take the save lock, then **register** the send ([NativeBridge.registerSend], the core's verdict, G2).
 *     Refused by the gate: release the lock, stop. Nothing is held and nothing is published;
 *  4. **save** the checkpoint, still holding the lock. Landed: release it and go on. Not landed: the send is
 *     **taken back** (below), and nothing is published;
 *  5. **record** it (the caller's [record], for the activity list and the stranded-send sweep);
 *  6. **publish** it. The publish entry finds it held, so its own registration is a no-op.
 *
 * A process death at any step leaves no send on the network that the saved wallet does not hold.
 *
 * **Taken back.** "Did not land" is the write's answer about itself; it does not prove the file unchanged.
 * So, still holding the lock: the txid is marked "rolled back" first ([RolledBackSends], `commit()`), the
 * send is removed from the wallet (through the peer manager, as every removal), and the wallet is saved
 * again. That checkpoint, written, proves the disk does not hold the send, and the mark goes. If it is not
 * written the mark stays: no start publishes a marked send (it is removed before any peer manager exists), and the
 * next checkpoint written deletes it. Either way the user is told nothing was sent, which is true.
 *
 * **A wallet above the checkpoint limit (D7, option A).** Its checkpoint save is refused (`REFUSED_OVER_LIMIT`:
 * nothing is written). Its "saved" is then the in-flight record ([InFlightSend]): this send's signed bytes in a
 * small file of their own, written durably under the same lock. Written: the order goes on (record, publish).
 * Not written: the send is taken back as above, and the "save again" is the deletion of that file; it lands when
 * the file is gone, and since the refused checkpoint wrote nothing, the disk then certainly does not hold the
 * send and the mark goes. At the next start the record is appended last to the checkpoint the wallet is built
 * from ([InFlightSend.appendLast]). Its "history complete" is set in memory only, at the tip, and not while
 * the record is not placed ([app.aroundtheblock.wallet.core.sync.SendHistory]).
 */
object SendOrder {

    /** The network publish (stem or flood, [app.aroundtheblock.wallet.core.dandelion.Broadcaster]): step 6, and
     *  only ever called by [send]. A source test holds that no other production file calls it. */
    val PUBLISH: (ByteArray) -> String? = { app.aroundtheblock.wallet.core.dandelion.Broadcaster.broadcast(it) }

    /** [NativeBridge.registerSend]'s answers. */
    const val HELD = 0
    const val GATE_REFUSED = 1
    const val NOT_OWN = 2

    /** The native calls the order makes; a JVM test substitutes a fake. */
    interface Native {
        fun txidOf(signedTx: ByteArray): String?
        fun registerSend(signedTx: ByteArray): Int
        fun removeTransaction(txid: String): Boolean
        fun holds(txid: String): Boolean

        object Bridge : Native {
            override fun txidOf(signedTx: ByteArray): String? = NativeBridge.rawTransactionId(signedTx)
            override fun registerSend(signedTx: ByteArray): Int = NativeBridge.registerSend(signedTx)
            override fun removeTransaction(txid: String): Boolean = NativeBridge.removeTransaction(txid)
            override fun holds(txid: String): Boolean = NativeBridge.heldTransactionHeight(txid) >= 0L
        }
    }

    /** The wallet's checkpoint writer, as the order uses it. */
    interface Saver {
        fun <T> withSaveLock(block: () -> T): T
        fun save(): WalletTxPersister.Result

        /** D7: writes [signedTx] as the in-flight record, durably. True only when the file now holds it. */
        fun saveInFlight(txid: String, signedTx: ByteArray): Boolean

        /** D7: deletes the in-flight record. True when, read back, no file is left. */
        fun clearInFlight(): Boolean

        class Of(private val persister: WalletTxPersister) : Saver {
            override fun <T> withSaveLock(block: () -> T): T = persister.withSaveLock(block)
            override fun save(): WalletTxPersister.Result = persister.persistCheckpoint()
            override fun saveInFlight(txid: String, signedTx: ByteArray): Boolean = persister.saveInFlight(txid, signedTx)
            override fun clearInFlight(): Boolean = persister.clearInFlight()
        }
    }

    sealed interface Outcome {
        /** Saved (above the checkpoint limit: in the in-flight record, D7), recorded, and handed to the publisher.
         *  [published] false: the publish call answered null; the wallet holds the send and keeps publishing it. */
        data class Sent(val txid: String, val published: Boolean) : Outcome

        /** The send gate refused it: another send has fewer than 3 confirmations, or the history is not complete. */
        data object GateRefused : Outcome

        /** Nothing was done: no wallet or peer manager, or bytes that are not one signed transaction. */
        data object NotSent : Outcome

        /** Its save did not land, so it was taken back: nothing was published. [durable]: a later save landed
         *  without it, so the disk certainly does not hold it; otherwise a "rolled back" mark stands. */
        data class TakenBack(val txid: String, val durable: Boolean) : Outcome
    }

    fun send(
        signedTx: ByteArray,
        native: Native,
        saver: Saver,
        marks: RolledBackSends,
        record: (txid: String) -> Unit,
        publish: (ByteArray) -> String?,
    ): Outcome {
        val txid = runCatching { native.txidOf(signedTx) }.getOrNull() ?: return Outcome.NotSent
        val stopped: Outcome? = saver.withSaveLock {
            when (runCatching { native.registerSend(signedTx) }.getOrDefault(-1)) {
                HELD -> when (val saved = runCatching { saver.save() }.getOrDefault(WalletTxPersister.Result.FAILED)) {
                    // D7: the checkpoint writes nothing above the limit; the send's own record is its save.
                    WalletTxPersister.Result.REFUSED_OVER_LIMIT ->
                        if (runCatching { saver.saveInFlight(txid, signedTx) }.getOrDefault(false)) null
                        else takeBackInFlight(txid, native, saver, marks)
                    else -> if (saved.landed) null else takeBack(txid, native, saver, marks)
                }
                NOT_OWN -> null   // nothing of it is in the wallet's set: published as before
                GATE_REFUSED -> Outcome.GateRefused
                else -> Outcome.NotSent
            }
        }
        if (stopped != null) return stopped
        runCatching { record(txid) }
        val published = runCatching { publish(signedTx) }.getOrNull()
        return Outcome.Sent(txid, published != null)
    }

    /**
     * The order for a caller that records its send itself, after the publish (the asset send, the sweep and
     * the recovery moves): register, save, publish. A death between the publish and that record leaves a send
     * the saved wallet holds, which is what the order protects. The txid when the send was saved and handed
     * to the publisher (a null from the publisher still leaves it held, saved and published again later);
     * null when nothing was published. With no checkpoint writer nothing can be saved first, so nothing is
     * published (the refusing side; every production caller has one).
     */
    fun broadcastSaved(
        signedTx: ByteArray,
        persister: WalletTxPersister?,
        publish: (ByteArray) -> String? = PUBLISH,
    ): String? = (sendSaved(signedTx, persister, publish) as? Outcome.Sent)?.txid

    /** [broadcastSaved], with the whole outcome (a gate refusal told apart from a failure). */
    fun sendSaved(
        signedTx: ByteArray,
        persister: WalletTxPersister?,
        publish: (ByteArray) -> String? = PUBLISH,
    ): Outcome {
        if (persister == null) return Outcome.NotSent
        return send(signedTx, Native.Bridge, Saver.Of(persister), persister.rolledBackSends(), {}, publish)
    }

    /**
     * D7, called with the save lock held: the in-flight record was not written. Marked first, removed, then
     * the "save again" is the record's deletion. The refused checkpoint wrote nothing, so once the record is
     * gone (and the wallet no longer holds the send) the disk certainly does not hold it, and its mark goes.
     */
    private fun takeBackInFlight(txid: String, native: Native, saver: Saver, marks: RolledBackSends): Outcome {
        runCatching { marks.add(txid) }
        runCatching { native.removeTransaction(txid) }
        val gone = runCatching { saver.clearInFlight() }.getOrDefault(false) &&
            !runCatching { native.holds(txid) }.getOrDefault(true)
        if (gone) runCatching { marks.settle { it != txid || native.holds(it) } }
        return Outcome.TakenBack(txid, durable = gone)
    }

    /** Called with the save lock held. */
    private fun takeBack(txid: String, native: Native, saver: Saver, marks: RolledBackSends): Outcome {
        // The mark first: a death after it is read at the next start, which removes the send before any
        // peer manager can publish it. A mark that did not commit still takes the send back.
        runCatching { marks.add(txid) }
        runCatching { native.removeTransaction(txid) }
        val again = runCatching { saver.save() }.getOrDefault(WalletTxPersister.Result.FAILED)
        // WRITTEN only: EMPTY (the wallet now holds nothing) writes nothing, so it proves nothing about the file.
        val gone = again == WalletTxPersister.Result.WRITTEN && !runCatching { native.holds(txid) }.getOrDefault(true)
        if (gone) runCatching { marks.settle { native.holds(it) } }
        return Outcome.TakenBack(txid, durable = gone)
    }
}
