package app.aroundtheblock.wallet.core.send

/**
 * TX-QUEUE (PR 343 final review): what [app.aroundtheblock.wallet.core.bridge.NativeBridge.heldTransactionHeight]
 * says about a txid, and the one reading of it. The native used to answer -1 for three different states, and every
 * reader took -1 as "the wallet does not have this send". The states are now told apart (bridge `send_answers.h`;
 * `BridgeAnswerParityTest` ties the numbers), and each reader asks the question it means:
 *
 *  - **[State.VALID]** (an answer at or above 0: the height, 0 for none): held as one of the wallet's own, valid.
 *  - **[State.NOT_HELD]**: the wallet has no record of it as one of its own. The ONLY answer that proves the wallet
 *    does not have the send: the only one on which a saved record of it may be dropped, a "rolled back" mark
 *    settled, or the user told that nothing of it is left ([provenAbsent]).
 *  - **[State.INVALID]**: held as one of the wallet's own, and as invalid now (a conflict stands before it). It is
 *    still in the wallet and in whatever the wallet saves, and it can still confirm if the conflict loses. Nothing
 *    is given up on this answer, and nothing publishes it.
 *  - **[State.UNKNOWN]**: it could not be asked (no wallet loaded, a txid that is not one, a call that threw, or a
 *    number this build does not know). Never read as "not held".
 */
object HeldTx {
    /** `HELD_HEIGHT_NOT_HELD`. */
    const val NOT_HELD = -1L

    /** `HELD_HEIGHT_INVALID`. */
    const val INVALID = -2L

    /** `HELD_HEIGHT_UNKNOWN`. */
    const val UNKNOWN = -3L

    enum class State { VALID, INVALID, NOT_HELD, UNKNOWN }

    fun stateOf(answer: Long): State = when {
        answer >= 0L -> State.VALID
        answer == NOT_HELD -> State.NOT_HELD
        answer == INVALID -> State.INVALID
        else -> State.UNKNOWN
    }

    /** [stateOf] of [read]'s answer; a read that throws is [State.UNKNOWN]. */
    fun state(read: () -> Long): State = try {
        stateOf(read())
    } catch (e: Exception) {
        State.UNKNOWN
    } catch (e: LinkageError) {
        State.UNKNOWN
    }

    /** The wallet's answer for [txid] now; [UNKNOWN] when the bridge cannot give one. */
    fun read(txid: String): Long = try {
        app.aroundtheblock.wallet.core.bridge.NativeBridge.heldTransactionHeight(txid)
    } catch (e: Exception) {
        UNKNOWN
    } catch (e: LinkageError) {
        UNKNOWN
    }

    /** The wallet certainly does not have the send: [State.NOT_HELD] and nothing else. */
    fun provenAbsent(answer: Long): Boolean = stateOf(answer) == State.NOT_HELD

    /** The wallet has the send, or may have it: every answer but [State.NOT_HELD] (the refusing side). */
    fun mayHold(answer: Long): Boolean = !provenAbsent(answer)

    /** Held as one of the wallet's own, valid or not: [State.VALID] or [State.INVALID]. */
    fun heldAsOwn(answer: Long): Boolean = stateOf(answer).let { it == State.VALID || it == State.INVALID }

    /** Held and valid: the only state a publish may start from. */
    fun heldValid(answer: Long): Boolean = stateOf(answer) == State.VALID
}
