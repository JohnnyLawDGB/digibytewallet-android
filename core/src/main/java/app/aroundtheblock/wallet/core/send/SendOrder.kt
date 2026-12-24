package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.bridge.NativeBridge

/**
 * TX-QUEUE (design 5.6): the order of every send that hands signed bytes to the network. Every send is in
 * the wallet's saved set before it goes on the network:
 *
 *  0. still before anything is held, under the save lock: **D4** (PR 6). While this wallet holds a waiting request,
 *     no send starts but that request's own review, whose signed txid the review wrote into it first (design 5.3,
 *     step 2). Asked here, on every path, whatever the screen asked ([Saver.requestAllows]); a refusal is
 *     [Outcome.GateRefused], and nothing is held or published;
 *  3. take the save lock, then **register** the send ([NativeBridge.registerSend], the core's verdict, G2).
 *     Refused by the gate: release the lock, stop. Nothing is held and nothing is published. Held: its
 *     **intent** is written ([Saver.noteIntent], `commit()`), so a death after the save and before the publish
 *     leaves a send the stranded-send sweep publishes from the wallet's own copy (the death table, row 4).
 *     An intent that does not land takes the send back;
 *  4. **save** the checkpoint, still holding the lock. WRITTEN only: release it and go on. Anything else (EMPTY
 *     too: right after a HELD answer the set cannot be empty, so it was read from another wallet object and
 *     nothing was written) the send is **taken back** (below), and nothing is published;
 *     A "rolled back" mark of the same txid, left by an earlier try, is deleted once it is saved ([unmarked]);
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
 * next checkpoint written deletes it. Either way the user is told nothing was sent, which is true. Its intent is
 * dropped. One exception: when the mark did not land either (asked twice) and no later save proved the disk free
 * of the send, the disk may hold it with nothing to remove it at a start. That outcome is [Outcome.TakenBack]
 * with `marked` false: the screen must not say nothing was sent, and the intent stays, so a start that finds the
 * send held publishes it rather than waiting on it for good.
 *
 * **A wallet above the checkpoint limit (D7, option A).** Its checkpoint save is refused (`REFUSED_OVER_LIMIT`:
 * nothing is written). Its "saved" is then the in-flight record ([InFlightSend]): this send's signed bytes in a
 * small file of their own, written durably under the same lock. Written: the order goes on (record, publish).
 * Not written: the send is taken back as above, and the "save again" is the deletion of that file; it lands when
 * the file is gone, and since the refused checkpoint wrote nothing, the disk then certainly does not hold the
 * send and the mark goes. The record holds one send: while it holds another send of this wallet that still needs
 * it ([InFlightSend.mayReplace]), the new send is refused and taken back (it is not written anywhere: the refused
 * checkpoint wrote nothing), even when the gate admitted it, as it admits a send that spends no coin of the
 * wallet. At the next start the record is appended last to the checkpoint the wallet is built
 * from ([InFlightSend.appendLast]). Its "history complete" is set in memory only, at the tip, and not while
 * the record is not placed ([app.aroundtheblock.wallet.core.sync.SendHistory]).
 *
 * **A send the wallet held already (PR 343 final review).** The registration says whether it took the send in
 * this call ([HELD]) or the wallet held it before ([HELD_ALREADY]: the same signed bytes were sent earlier, as a
 * sweep, a recovery move or a retry signs them again). Only a send THIS order took may be taken back. One held
 * already is saved and published again like any other; when its intent or its save does not land, nothing is
 * removed, marked or deleted (the order did not put it there, it may be on the network, and removing it would
 * take its dependents with it): the outcome is [Outcome.KeptHeld], nothing is published by this order, and the
 * screen says the send may already be on the network.
 */
object SendOrder {

    /** The network publish (stem or flood, [app.aroundtheblock.wallet.core.dandelion.Broadcaster]): step 6, and
     *  only ever called by [send]. A source test holds that no other production file calls it. */
    val PUBLISH: (ByteArray) -> String? = { app.aroundtheblock.wallet.core.dandelion.Broadcaster.broadcast(it) }

    /** [NativeBridge.registerSend]'s answers (bridge `send_answers.h`; `BridgeAnswerParityTest` ties the numbers). */
    /** The wallet took the send in this call: the only answer on which the order may take it back. */
    const val HELD = 0
    const val GATE_REFUSED = 1
    const val NOT_OWN = 2

    /** The wallet held the send as its own before this call: saved and published again, never taken back. */
    const val HELD_ALREADY = 3

    /** -1 is "nothing was done", and also (PR 343 final review) a send of the wallet's coin that the wallet did
     *  not take: never published unsaved. Read as [Outcome.NotSent], like every answer not named above. */
    const val NOT_DONE = -1

    /** The native calls the order makes; a JVM test substitutes a fake. */
    interface Native {
        fun txidOf(signedTx: ByteArray): String?
        fun registerSend(signedTx: ByteArray): Int
        fun removeTransaction(txid: String): Boolean

        /**
         * Whether the wallet has [txid], or may have it ([HeldTx.mayHold]): false ONLY when the wallet certainly
         * holds no record of it as its own. A send held as invalid, and a wallet that cannot be asked, answer
         * true: a take-back reads false as proof that the wallet (and so the checkpoint it then writes) is free
         * of the send.
         */
        fun mayHold(txid: String): Boolean

        /** Whether the wallet holds [txid] as its own and valid ([HeldTx.heldValid]): what the sweep may publish. */
        fun holdsValid(txid: String): Boolean

        /** What a republish of [txid] publishes, its unconfirmed ancestors first ([StrandedGroup]), less what this
         *  pass published already ([planned]); null when it cannot be asked. */
        fun strandedGroup(txid: String, planned: Collection<String>): StrandedGroup?

        object Bridge : Native {
            override fun txidOf(signedTx: ByteArray): String? = NativeBridge.rawTransactionId(signedTx)
            override fun registerSend(signedTx: ByteArray): Int = NativeBridge.registerSend(signedTx)
            override fun removeTransaction(txid: String): Boolean = NativeBridge.removeTransaction(txid)
            override fun mayHold(txid: String): Boolean = HeldTx.mayHold(NativeBridge.heldTransactionHeight(txid))
            override fun holdsValid(txid: String): Boolean = HeldTx.heldValid(NativeBridge.heldTransactionHeight(txid))
            override fun strandedGroup(txid: String, planned: Collection<String>): StrandedGroup? =
                StrandedGroup.parse(NativeBridge.strandedSendGroup(txid, planned.toTypedArray()))
        }
    }

    /** The wallet's checkpoint writer, as the order uses it. */
    interface Saver {
        fun <T> withSaveLock(block: () -> T): T
        fun save(): WalletTxPersister.Result

        /** [save], which writes nothing once [stop] says so (a wipe). */
        fun save(stop: () -> Boolean): WalletTxPersister.Result = if (stop()) WalletTxPersister.Result.ABORTED else save()

        /** D7: writes [signedTx] as the in-flight record, durably. True only when the file now holds it. */
        fun saveInFlight(txid: String, signedTx: ByteArray): Boolean

        /** D7: deletes the in-flight record. True when, read back, no file is left. */
        fun clearInFlight(): Boolean

        /** D7: whether the in-flight record may now hold [txid] ([InFlightSend.mayReplace]). */
        fun inFlightMayReplace(txid: String): Boolean

        /** PR 8: [saveInFlight] of a cancel, which names the sends it [replaced]. */
        fun saveCancelInFlight(txid: String, signedTx: ByteArray, replaced: Set<String>): Boolean = saveInFlight(txid, signedTx)

        /** PR 8: whether a cancel of [replaced] could be saved, above the checkpoint limit too. */
        fun mayHoldCancel(replaced: Set<String>): Boolean = true

        /** PR 8 (#358, Codex P2): the txid of the in-flight record, null when there is none; throws when it cannot be read. */
        fun inFlightTxid(): String? = null

        /** PR 8: deletes the in-flight record only while it holds [txid] ([InFlightSend.deleteIf]). True when none of it is left. */
        fun clearInFlightOf(txid: String): Boolean = false

        /** Step 3: the send's intent, durably ([app.aroundtheblock.wallet.core.OutgoingTxStore.noteIntent]). */
        fun noteIntent(txid: String): Boolean

        /** A send taken back: its intent goes. */
        fun dropIntent(txid: String): Boolean

        /** PR 5: what is marked about an earlier send of the same bytes is over ([SendMarks.forget]). True when
         *  nothing of it is left. */
        fun forgetSendMarks(txid: String): Boolean = true

        /** PR 5: the wallet let [txid] go and said so ([SendMarks.blocksRepublish]): the sweep must not publish it. PR 8:
         *  nor a send a cancel was asked for, nor a cancel that is not saved yet. */
        fun letGo(txid: String): Boolean = false

        /** PR 6, D4: whether a send of [txid] may start while the wallet holds a waiting request
         *  ([WaitingSendStore.allows]): only that request's own review. */
        fun requestAllows(txid: String): Boolean = true

        class Of(private val persister: WalletTxPersister) : Saver {
            override fun inFlightMayReplace(txid: String): Boolean = persister.inFlightMayReplace(txid)
            override fun saveCancelInFlight(txid: String, signedTx: ByteArray, replaced: Set<String>): Boolean =
                persister.saveInFlight(txid, signedTx, replaced)
            override fun mayHoldCancel(replaced: Set<String>): Boolean = persister.inFlightMayHoldCancel(replaced)
            override fun inFlightTxid(): String? = persister.inFlightTxid()
            override fun clearInFlightOf(txid: String): Boolean = persister.clearInFlightOf(txid)
            override fun noteIntent(txid: String): Boolean = persister.noteSendIntent(txid)
            override fun dropIntent(txid: String): Boolean = persister.dropSendIntent(txid)
            override fun forgetSendMarks(txid: String): Boolean = persister.sendMarks().forget(txid)
            override fun letGo(txid: String): Boolean = persister.sendMarks().blocksRepublish(txid)
            override fun requestAllows(txid: String): Boolean = persister.waitingSend().allows(txid)
            override fun <T> withSaveLock(block: () -> T): T = persister.withSaveLock(block)
            override fun save(): WalletTxPersister.Result = persister.persistCheckpoint()
            override fun save(stop: () -> Boolean): WalletTxPersister.Result = persister.persistCheckpoint(stop)
            override fun saveInFlight(txid: String, signedTx: ByteArray): Boolean = persister.saveInFlight(txid, signedTx)
            override fun clearInFlight(): Boolean = persister.clearInFlight()
        }
    }

    sealed interface Outcome {
        /** Saved (above the checkpoint limit: in the in-flight record, D7), recorded, and handed to the publisher.
         *  [published] false: the publish call answered null; the wallet holds the send and keeps publishing it. */
        data class Sent(val txid: String, val published: Boolean) : Outcome

        /** The send gate refused it: another send has fewer than 3 confirmations, or the history is not complete; or a
         *  waiting request holds every other send back (D4). */
        data object GateRefused : Outcome

        /** Nothing was done: no wallet or peer manager, bytes that are not one signed transaction, or a send of
         *  the wallet's coin that the wallet did not take ([NOT_DONE]). Nothing was published. */
        data object NotSent : Outcome

        /** Its save did not land, so it was taken back: nothing was published. [durable]: a later save landed
         *  without it, so the disk certainly does not hold it; otherwise a "rolled back" mark stands, when
         *  [marked]. Neither: the disk may hold it with no mark ([unsure]); the user must not be told nothing
         *  was sent. */
        data class TakenBack(val txid: String, val durable: Boolean, val marked: Boolean = true) : Outcome {
            val unsure: Boolean get() = !durable && !marked
        }

        /**
         * The wallet held this send before the order ran ([HELD_ALREADY]) and its intent or save did not land now.
         * Nothing was taken back: the send is where it was, in the wallet and wherever it was saved and published
         * before, and this order published nothing. The user must not be told nothing was sent: it may be on the
         * network already ([SendFailure.HELD_ALREADY_REASON]).
         */
        data class KeptHeld(val txid: String) : Outcome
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
        // Running from before the registration until the publisher returns (and the embargo of a stem is
        // pending): the stranded-send sweep leaves the send to this order ([republishStranded]).
        running.merge(txid, 1, Int::plus)
        try {
            return sendRunning(txid, signedTx, native, saver, marks, record, publish)
        } finally {
            running.compute(txid) { _, n -> if (n == null || n <= 1) null else n - 1 }
        }
    }

    private fun sendRunning(
        txid: String,
        signedTx: ByteArray,
        native: Native,
        saver: Saver,
        marks: RolledBackSends,
        record: (txid: String) -> Unit,
        publish: (ByteArray) -> String?,
    ): Outcome {
        val stopped: Outcome? = saver.withSaveLock {
            // D4 (design 5.6, step 0): a waiting request lets no other send start. Under the lock the request is stored
            // under, so a request stored now cannot slip between this question and the registration.
            if (!runCatching { saver.requestAllows(txid) }.getOrDefault(false)) return@withSaveLock Outcome.GateRefused
            val answer = runCatching { native.registerSend(signedTx) }.getOrDefault(NOT_DONE)
            when (answer) {
                HELD, HELD_ALREADY -> {
                    // Only a send this call put into the wallet is undone. One the wallet held already is left
                    // exactly as it was: not removed (with its dependents), not marked, its record not deleted.
                    val took = answer == HELD
                    fun undo(takeBack: () -> Outcome): Outcome = if (took) takeBack() else Outcome.KeptHeld(txid)
                    if (!runCatching { saver.noteIntent(txid) }.getOrDefault(false)) {
                        undo { takeBack(txid, native, saver, marks) }
                    } else when (runCatching { saver.save() }.getOrDefault(WalletTxPersister.Result.FAILED)) {
                        // WRITTEN only: EMPTY right after a HELD answer means the set was read from another wallet
                        // object (freed or swapped) and nothing was written.
                        WalletTxPersister.Result.WRITTEN ->
                            if (unmarked(txid, marks, saver)) null else undo { takeBack(txid, native, saver, marks) }
                        // D7: the checkpoint writes nothing above the limit; the send's own record is its save, when
                        // that record does not hold another send of this wallet still in flight.
                        WalletTxPersister.Result.REFUSED_OVER_LIMIT -> when {
                            !runCatching { saver.inFlightMayReplace(txid) }.getOrDefault(false) ->
                                undo { refuseOverLimit(txid, native, saver, marks) }
                            runCatching { saver.saveInFlight(txid, signedTx) }.getOrDefault(false) ->
                                if (unmarked(txid, marks, saver)) null else undo { takeBackInFlight(txid, native, saver, marks) }
                            else -> undo { takeBackInFlight(txid, native, saver, marks) }
                        }
                        else -> undo { takeBack(txid, native, saver, marks) }
                    }
                }
                NOT_OWN -> null   // nothing of it is in the wallet's set: published as before
                GATE_REFUSED -> Outcome.GateRefused
                else -> Outcome.NotSent   // NOT_DONE, and any answer this build does not know: never published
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
        native: Native = Native.Bridge,
    ): String? = (sendSaved(signedTx, persister, publish, native) as? Outcome.Sent)?.txid

    /**
     * What a recovery step (the legacy sweep, a foreign-asset move, a DigiDollar move) reports for [outcome] of
     * [sendSaved]: null for a send handed to the publisher, else why it did not go out. [failed] is the step's
     * own wording for a send that was not held. A gate refusal and a take-back keep their own reasons (PR 343
     * review 10): neither is a peer problem, and a take-back the wallet cannot confirm may still go out at the
     * next start ([SendFailure.UNSURE_REASON], design 5.6), so it must not read as a plain failure.
     */
    fun recoveryFailure(outcome: Outcome, failed: String): String? = when (outcome) {
        is Outcome.Sent -> null
        Outcome.GateRefused -> SendFailure.SEND_GATE_REASON
        is Outcome.TakenBack ->
            if (outcome.unsure) SendFailure.UNSURE_REASON else app.aroundtheblock.wallet.core.SpendPreflight.NOT_SENT
        // Held before this order and left as it was: it may already be on the network.
        is Outcome.KeptHeld -> SendFailure.HELD_ALREADY_REASON
        Outcome.NotSent -> failed
    }

    /** [broadcastSaved], with the whole outcome (a gate refusal told apart from a failure). [native]: a JVM test
     *  substitutes a fake for the bridge. */
    fun sendSaved(
        signedTx: ByteArray,
        persister: WalletTxPersister?,
        publish: (ByteArray) -> String? = PUBLISH,
        native: Native = Native.Bridge,
    ): Outcome {
        if (persister == null) return Outcome.NotSent
        return send(signedTx, native, Saver.Of(persister), persister.rolledBackSends(), {}, publish)
    }

    /**
     * D7, called with the save lock held: the in-flight record was not written. Marked first, removed, then
     * the "save again" is the record's deletion. The refused checkpoint wrote nothing, so once the record is
     * gone (and the wallet no longer holds the send) the disk certainly does not hold it, and its mark goes.
     */
    private fun takeBackInFlight(txid: String, native: Native, saver: Saver, marks: RolledBackSends): Outcome {
        val marked = mark(txid, marks)
        runCatching { native.removeTransaction(txid) }
        val gone = runCatching { saver.clearInFlight() }.getOrDefault(false) &&
            !runCatching { native.mayHold(txid) }.getOrDefault(true)
        if (gone) runCatching { marks.settle { it != txid || native.mayHold(it) } }
        return finishTakeBack(txid, gone, marked, marks, saver)
    }

    /**
     * Review 6 of PR 4, called with the save lock held once the send is saved (the checkpoint written, or above the
     * limit its in-flight record): a "rolled back" mark of the same txid, left by an earlier try whose save and
     * save-again both failed, is deleted before the send is recorded and published. A sweep, DigiDollar transfer or
     * asset move signs the same bytes again, and a plain send often does. A mark left standing would make the next
     * start remove a send that is on the network (above the limit, [InFlightSend.tend] would delete its record in
     * this process). False when the mark cannot be read or deleted: nothing is published (the refusing side), and
     * the caller takes back a send this order took. PR 5: the same for a "removed" mark of these bytes, which would
     * keep the sweep from ever publishing this send again.
     */
    private fun unmarked(txid: String, marks: RolledBackSends, saver: Saver): Boolean =
        runCatching { (txid !in marks.all() || marks.clear(txid)) && saver.forgetSendMarks(txid) }.getOrDefault(false)

    /** Called with the save lock held. */
    private fun takeBack(txid: String, native: Native, saver: Saver, marks: RolledBackSends): Outcome {
        // The mark first: a death after it is read at the next start, which removes the send before any
        // peer manager can publish it. A mark that did not commit still takes the send back.
        val marked = mark(txid, marks)
        runCatching { native.removeTransaction(txid) }
        val again = runCatching { saver.save() }.getOrDefault(WalletTxPersister.Result.FAILED)
        // WRITTEN only: EMPTY (the wallet now holds nothing) writes nothing, so it proves nothing about the file.
        // And only when the wallet certainly does not have the send ([Native.mayHold]): a removal that did not take
        // (the send reads invalid, or the wallet cannot be asked) leaves it in the checkpoint just written.
        val gone = again == WalletTxPersister.Result.WRITTEN && !runCatching { native.mayHold(txid) }.getOrDefault(true)
        if (gone) runCatching { marks.settle { native.mayHold(it) } }
        return finishTakeBack(txid, gone, marked, marks, saver)
    }

    /**
     * D7, called with the save lock held: the in-flight record holds another send of this wallet that still needs
     * it. The refused checkpoint wrote nothing and the record was not touched, so the disk does not hold this send:
     * removing it from the wallet is the whole take-back, and the gate's wording is the true answer (another send
     * is still confirming). A removal that does not take is a take-back as any other.
     */
    private fun refuseOverLimit(txid: String, native: Native, saver: Saver, marks: RolledBackSends): Outcome {
        runCatching { native.removeTransaction(txid) }
        if (!runCatching { native.mayHold(txid) }.getOrDefault(true)) {
            runCatching { saver.dropIntent(txid) }
            return Outcome.GateRefused
        }
        return finishTakeBack(txid, gone = false, marked = mark(txid, marks), marks, saver)
    }

    /** [republishStranded]'s answer for one send. */
    enum class Republish {
        /** Handed to the network from the wallet's own copy, behind its unconfirmed ancestors. */
        PUBLISHED,
        /** Its chain is longer than a node takes: the oldest of its ancestors went out, the send did not. */
        ANCESTORS_ONLY,
        /** It went out earlier in this pass, behind another send's group. */
        ALREADY_PUBLISHED,
        /** It is still in [send] (being saved, taken back, or not yet handed to its
         *  publisher), or stemmed and under its embargo. */
        IN_PROGRESS,
        /** It is marked "rolled back" or "removed", a cancel was asked for it, it is a cancel not saved yet, the marks cannot be read, or the caller does not let it out. */
        MARKED,
        /** The wallet does not hold it as its own, valid and unconfirmed (or its bytes cannot be read). */
        NOT_HELD,
        /** The bridge refused it. Its ancestors had gone out. */
        REFUSED,
        /** A send it stands on may not go out now (marked, in progress, kept in by the caller, unreadable, or refused
         *  by the bridge), or what it stands on cannot be listed. The send itself was not handed over. */
        PARENT_HELD_BACK,
    }

    /**
     * TX-QUEUE (design 5.6, review 4 of PR 4): the publish of a send the wallet already holds, for the stranded-send
     * sweep and "Try again" ([TryAgain]): the only publish outside [send]. Its read, decision and publish happen
     * under the save lock, with the marks read inside it, so it can never interleave with an order's register, save
     * and take-back; and a send whose order is still running in this process ([inProgress]: from before its
     * registration until its publisher has returned) is left to that order. Without both, a sweep running during an
     * order's save published the send its intent had just listed, and the order then took it back and told the user
     * nothing was sent; or flooded a send the order was about to stem.
     *
     * PR 7 (design 6.1): parents first. What goes out is the core's group ([StrandedGroup]), whatever the ancestors'
     * own schedules say. Every member must be one that may go out; if one may not, none does, since a child without
     * its parent is an orphan to every node. The caller takes one wait for the group.
     *
     * @param planned what this pass published already
     * @param mayCarry whether the caller lets a member out
     * @param onTaken the send's turn is used (its group goes out now, or went out before): asked before the first publish
     * @param onPublished each txid handed over, in order
     * @param publish false when the bridge refused it
     */
    fun republishStranded(
        txid: String,
        saver: Saver,
        marks: RolledBackSends,
        native: Native = Native.Bridge,
        planned: Collection<String> = emptyList(),
        mayCarry: (String) -> Boolean = { true },
        onTaken: () -> Unit = {},
        onPublished: (String) -> Unit = {},
        fetch: (String) -> ByteArray? = { NativeBridge.getSerializedTransactionForHash(it) },
        publish: (ByteArray) -> Boolean = FLOOD_HELD,
    ): Republish {
        if (inProgress(txid)) return Republish.IN_PROGRESS
        return saver.withSaveLock {
            if (app.aroundtheblock.wallet.core.WipeGuard.wiping) return@withSaveLock Republish.NOT_HELD
            val marked = runCatching { marks.all() }.getOrNull()
            fun whyNot(member: String): Republish? = when {
                inProgress(member) || stemPending(member) -> Republish.IN_PROGRESS
                marked == null || member in marked || runCatching { saver.letGo(member) }.getOrDefault(true) -> Republish.MARKED
                !runCatching { mayCarry(member) }.getOrDefault(false) -> Republish.MARKED
                !runCatching { native.holdsValid(member) }.getOrDefault(false) -> Republish.NOT_HELD
                else -> null
            }
            whyNot(txid)?.let { return@withSaveLock it }
            val group = runCatching { native.strandedGroup(txid, planned) }.getOrNull()
            when (group?.result) {
                StrandedGroup.ADDED -> Unit
                StrandedGroup.ALREADY_THERE -> { onTaken(); return@withSaveLock Republish.ALREADY_PUBLISHED }
                StrandedGroup.UNLISTED -> return@withSaveLock Republish.PARENT_HELD_BACK
                else -> return@withSaveLock Republish.NOT_HELD
            }
            val members = group.steps.map { it.txid }
            fun blame(member: String, own: Republish) = if (member == txid) own else Republish.PARENT_HELD_BACK
            members.firstNotNullOfOrNull { m -> whyNot(m)?.let { blame(m, it) } }?.let { return@withSaveLock it }
            val bytes = members.map { runCatching { fetch(it) }.getOrNull() ?: return@withSaveLock blame(it, Republish.NOT_HELD) }
            onTaken()
            members.zip(bytes).forEach { (member, raw) ->
                if (!runCatching { publish(raw) }.getOrDefault(false)) return@withSaveLock blame(member, Republish.REFUSED)
                onPublished(member)
            }
            if (txid in members) Republish.PUBLISHED else Republish.ANCESTORS_ONLY
        }
    }

    /**
     * PR 8 (design 6.4, step 5): the first publish of a cancel, by the user's Dandelion setting. Under the save lock, and
     * only while the wallet holds the cancel as valid and its mark says it is saved ([Saver.letGo]). False: it did not go
     * out now; the stranded-send sweep publishes it as it does any send of the wallet.
     */
    fun publishCancel(
        txid: String,
        saver: Saver,
        native: Native = Native.Bridge,
        fetch: (String) -> ByteArray? = { NativeBridge.getSerializedTransactionForHash(it) },
        publish: (ByteArray) -> String? = PUBLISH,
    ): Boolean = saver.withSaveLock {
        if (app.aroundtheblock.wallet.core.WipeGuard.wiping || inProgress(txid) || stemPending(txid)) return@withSaveLock false
        if (runCatching { saver.letGo(txid) }.getOrDefault(true)) return@withSaveLock false
        if (!runCatching { native.holdsValid(txid) }.getOrDefault(false)) return@withSaveLock false
        val raw = runCatching { fetch(txid) }.getOrNull() ?: return@withSaveLock false
        runCatching { publish(raw) }.getOrNull() != null
    }

    /** Whether an order or a stem of [txid] is still running in this process. */
    fun busyWith(txid: String): Boolean = inProgress(txid) || stemPending(txid)

    /** Stemmed by this process and not yet released: a flood would undo the stem. */
    private fun stemPending(txid: String): Boolean = !app.aroundtheblock.wallet.core.dandelion.shouldSweepRepublish(
        app.aroundtheblock.wallet.core.dandelion.Broadcaster.isEmbargoPending(txid),
    )

    /** [republishStranded]'s publish: to every connected peer. False when the bridge refused it. */
    internal val FLOOD_HELD: (ByteArray) -> Boolean = { NativeBridge.publishTransaction(it) != null }

    /** The txids whose [send] is running in this process, each with how many runs hold it. */
    private val running = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Whether a [send] of [txid] is running in this process: the stranded-send sweep leaves it to that order. */
    fun inProgress(txid: String): Boolean = running.containsKey(txid)

    /** [RolledBackSends.add]'s answer: false when its commit did not land. */
    private fun mark(txid: String, marks: RolledBackSends): Boolean = runCatching { marks.add(txid) }.getOrDefault(false)

    private fun finishTakeBack(txid: String, gone: Boolean, marked: Boolean, marks: RolledBackSends, saver: Saver): Outcome {
        // A mark that did not land is asked once more, unless the disk is already proven free of the send.
        val markedNow = gone || marked || mark(txid, marks)
        // Unsure (no proof, no mark): the intent stays, so a start that finds the send held publishes it.
        if (gone || markedNow) runCatching { saver.dropIntent(txid) }
        return Outcome.TakenBack(txid, durable = gone, marked = markedNow)
    }
}
