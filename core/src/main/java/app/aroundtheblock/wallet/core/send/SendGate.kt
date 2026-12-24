package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.bridge.NativeBridge

/**
 * TX-QUEUE (design 5.2): the wallet's send gate, as the core answers it (`BRSendGate.h`, through
 * [NativeBridge.sendGateState]). One send at a time: a send that spends this wallet's coins may start
 * only when every earlier send of the wallet has 3 confirmations, and no send of any kind starts
 * until the wallet's history is complete (D5).
 *
 * The core enforces the gate itself at the signer, at the registration and at the publish (G1-G3).
 * This is the platform's reading of it, asked before a review or a credential prompt so the user is
 * told why, and never asked in place of the core's own checks.
 */
object SendGate {

    /** The confirmations a send needs before the next may start (`BR_SEND_GATE_CONFIRMATIONS`). */
    const val CONFIRMATIONS = 3

    sealed interface State {
        /** Every earlier send has [CONFIRMATIONS] confirmations, and the history is complete. */
        data object Open : State

        /** The send [txid] (display order) has [confirmations] of [CONFIRMATIONS]. */
        data class Waiting(val txid: String, val confirmations: Int) : State

        /** The wallet's history is not complete: no send starts (D5). */
        data object HistoryIncomplete : State

        /** No wallet, or an answer that could not be read: nothing starts. */
        data object Unknown : State
    }

    /** Parses the native answer `"state:confirmations:txid"`. Anything unexpected is [State.Unknown]. */
    fun parse(raw: String?): State {
        val parts = raw?.split(':') ?: return State.Unknown
        if (parts.size != 3) return State.Unknown
        val confirmations = parts[1].toIntOrNull()?.takeIf { it in 0 until CONFIRMATIONS }
        return when (parts[0]) {
            "0" -> State.Open
            "1" -> {
                val txid = parts[2].takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                if (txid == null || confirmations == null) State.Unknown else State.Waiting(txid, confirmations)
            }
            "2" -> State.HistoryIncomplete
            else -> State.Unknown
        }
    }

    /**
     * Whether [state] certainly holds a send of this wallet's coins back: a send still confirming, or the history
     * not complete. [State.Unknown] is not claimed: this only names a refusal that already happened, never admits
     * a send ([SendAdmission.answer] is the question that does).
     */
    fun holdsBack(state: State): Boolean = state is State.Waiting || state is State.HistoryIncomplete

    /** The gate now. A native library that cannot answer is [State.Unknown]. */
    fun read(native: () -> String? = { NativeBridge.sendGateState() }): State =
        try {
            parse(native())
        } catch (e: Exception) {
            State.Unknown
        } catch (e: LinkageError) {
            State.Unknown
        }
}

/**
 * TX-QUEUE (design 5.6): the one question every send asks before its review and its credential prompt: may a
 * send start now? After the prompt the core's own gate decides (the signer, G1, and the registration, G2): a
 * refusal there reaches the send as a null signature or a gate refusal, and [SendGate.holdsBack] says which. The account-scan rule (NATIVE-FOREIGN-FAMILIES) and the send gate
 * together, and the waiting request (D4, PR 6): while one is held, no other send starts, whether it is still waiting
 * or ready. The one send that may pass is that request's own review ([ownRequest]).
 */
object SendAdmission {

    sealed interface Answer {
        data object Start : Answer

        /** The account scan is owed or not settled ([app.aroundtheblock.wallet.core.sync.AccountScan.sendWait]). */
        data object AccountScan : Answer

        /** The history is not complete (D5); also the answer when the gate cannot be read. */
        data object HistoryIncomplete : Answer

        /** The last send has [confirmations] of [SendGate.CONFIRMATIONS]: wait, or store the send as the waiting one. */
        data class Wait(val txid: String, val confirmations: Int) : Answer

        /** D4 (PR 6): a send is already waiting ([request]). Review it or remove it first. */
        data class OneWaiting(val request: WaitingSend) : Answer
    }

    /**
     * [spendsWalletCoins]: false for a spend of coins this wallet does not hold (a sweep, a recovery
     * move). The core lets such a spend start while an own send is confirming; it still waits for the
     * history (`BRWalletSendGateForTx`).
     */
    /**
     * Design 5.2 and 6.6: the wording never shows a count the wallet cannot stand behind. A manager's start
     * on a wallet object and a rescan lower the gate's mark, so a send that has a height reads 0 until the
     * headers climb back past it: that is "catching up", not "0 of 3". True for a [Answer.Wait] at 0
     * confirmations whose send has a height, or whose height cannot be read ([heldHeight]: the wallet's
     * `heldTransactionHeight`: 0 with no height, below 0 when it is not held as valid or cannot be asked, [HeldTx]).
     */
    fun catchingUp(answer: Answer, heldHeight: (txid: String) -> Long): Boolean {
        if (answer !is Answer.Wait || answer.confirmations != 0) return false
        val height = try { heldHeight(answer.txid) } catch (e: Exception) { -1L } catch (e: LinkageError) { -1L }
        return height != 0L
    }

    /**
     * [waiting]: the request this wallet holds, if any. [ownRequest]: this is that request's own review. A wallet whose
     * waiting store cannot be read is asked with a request the caller cannot name: see [WaitingSendStore.allows], which
     * the send order asks itself.
     */
    fun answer(
        accountScanAllows: Boolean,
        gate: SendGate.State,
        spendsWalletCoins: Boolean = true,
        waiting: WaitingSend? = null,
        ownRequest: Boolean = false,
    ): Answer = when {
        !accountScanAllows -> Answer.AccountScan
        waiting != null && !ownRequest -> Answer.OneWaiting(waiting)
        gate is SendGate.State.Open -> Answer.Start
        gate is SendGate.State.Waiting -> if (spendsWalletCoins) Answer.Wait(gate.txid, gate.confirmations) else Answer.Start
        else -> Answer.HistoryIncomplete   // HistoryIncomplete, and Unknown: the refusing side
    }
}
