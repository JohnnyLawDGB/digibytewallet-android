package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.OutgoingTxStore.SweepAttempts
import app.aroundtheblock.wallet.core.send.HeldTx

/**
 * Which sends the stranded-send sweep re-publishes, settles, marks missing or leaves alone. Pure, so the
 * decision is testable without a wallet.
 *
 * Whether the wallet holds a send is asked of the wallet, by txid (TX-QUEUE PR 5, design 6.7; [HeldTx]). It used
 * to be read off the wallet's 100 newest rows, and "not listed" was taken for "confirmed long ago" or, after
 * three tries, "given up": a wallet rebuilding its history settled the only evidence of a live payment within
 * minutes. The answers now:
 *  - held at a height: confirmed, so settled, never re-published;
 *  - held with no height: re-published, [MAX_ATTEMPTS] times in a row and then once per [HOLD_MS];
 *  - held as invalid: [Action.EXAMINE], the removal rules only. It is never published;
 *  - not held: [Action.WAIT] while it may still come to be held (`waitsAbsent`), and until the wallet's history
 *    is complete AND it is at the tip (`canTellMissing`): no try is counted, nothing is settled. Then
 *    [Action.MARK_MISSING]. It is not settled: it may still confirm;
 *  - already marked missing: settled only once its txid is held at a height. Held again with no height, or as
 *    invalid, it is [Action.EXAMINE]d: it is not published again by itself;
 *  - the wallet cannot be asked: [Action.WAIT].
 *  - PR 8: a send a cancel was asked for, or one cancelled with it ([cancelDecides]), is never published, marked missing
 *    or removed by the sweep; it is settled only at a height. A cancel the wallet does not hold now is [Action.WAIT]:
 *    its mark says what is owed ([app.aroundtheblock.wallet.core.send.CancelSend.tend]).
 */
object StrandedSendSelector {
    /** Re-publishes of one send before the sweep holds it. */
    const val MAX_ATTEMPTS = 3

    /** How long a held send waits before the sweep tries it once more. */
    const val HOLD_MS = 60 * 60 * 1000L

    enum class Action {
        /** Re-publish now; the caller counts the attempt. */
        REPUBLISH,
        /** Unconfirmed, but the attempt cap was reached within the hold: leave it alone this sweep. */
        HOLD,
        /** Held as invalid, or a missing send held again: whether it may be removed is asked; it is not published. */
        EXAMINE,
        /** Held at a height. */
        SETTLE_CONFIRMED,
        /** The wallet's complete history does not have it. */
        MARK_MISSING,
        /** Neither published, counted, settled nor marked this sweep. */
        WAIT,
    }

    data class Decision(val txid: String, val action: Action, val height: Long? = null) {
        /** True when the send leaves the sweep's working set as confirmed. */
        val settles: Boolean get() = action == Action.SETTLE_CONFIRMED
    }

    /**
     * One [Decision] per send, in txid order.
     *
     * @param sends the sends the sweep looks at: the store's pending and missing ones, and the in-flight record's
     * @param held the wallet's answer for a txid ([HeldTx]); one that throws is "cannot be asked"
     * @param attempts the sweep's attempt count and last attempt time for a txid
     * @param nowMs the current wall-clock time
     * @param canTellMissing the history is complete and the wallet is at the tip
     * @param missing the sends already marked missing
     * @param waitsAbsent whether a send the wallet does not hold may still come to be held
     */
    fun select(
        sends: Collection<String>,
        held: (String) -> Long,
        attempts: (String) -> SweepAttempts,
        nowMs: Long,
        canTellMissing: Boolean,
        missing: Set<String> = emptySet(),
        waitsAbsent: (String) -> Boolean = { false },
        cancelDecides: (String) -> Boolean = { false },
        isCancel: (String) -> Boolean = { false },
    ): List<Decision> = sends.distinct().sorted().map { txid ->
        val answer = runCatching { held(txid) }.getOrDefault(HeldTx.UNKNOWN)
        val state = HeldTx.stateOf(answer)
        when {
            state == HeldTx.State.VALID && answer > 0L -> Decision(txid, Action.SETTLE_CONFIRMED, answer)
            runCatching { cancelDecides(txid) }.getOrDefault(true) -> Decision(txid, Action.WAIT)
            state == HeldTx.State.NOT_HELD && runCatching { isCancel(txid) }.getOrDefault(true) -> Decision(txid, Action.WAIT)
            state == HeldTx.State.UNKNOWN -> Decision(txid, Action.WAIT)
            state == HeldTx.State.INVALID -> Decision(txid, Action.EXAMINE)
            txid in missing -> Decision(txid, if (state == HeldTx.State.VALID) Action.EXAMINE else Action.WAIT)
            state == HeldTx.State.VALID -> {
                val tried = attempts(txid)
                val hold = tried.count >= MAX_ATTEMPTS && nowMs - tried.lastMs < HOLD_MS
                Decision(txid, if (hold) Action.HOLD else Action.REPUBLISH)
            }
            waitsAbsent(txid) || !canTellMissing -> Decision(txid, Action.WAIT)
            else -> Decision(txid, Action.MARK_MISSING)
        }
    }
}
