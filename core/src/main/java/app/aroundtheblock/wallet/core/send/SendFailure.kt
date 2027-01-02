package app.aroundtheblock.wallet.core.send

/**
 * A send that did not go out, described so the user can act on it.
 *
 * ## Why this exists
 *
 * Failure used to be one line of small red text at the bottom of the send form, below the button,
 * with nothing to dismiss and nothing recorded — while success was a full-screen overlay that
 * blocked the app until acknowledged. The two outcomes had opposite volumes, and the quiet one
 * was the one that mattered.
 *
 * Reproduced on a Note 8 on 2026-08-28: `BRWalletCreateTransaction` returned NULL, the confirm
 * dialog closed, the form returned to exactly its previous state, and the entire report was the
 * words "Insufficient balance" — below the fold if the form happened to be scrolled. From the
 * outside that is indistinguishable from nothing having happened at all, which is how three real
 * sends came to be described as having "not registered anywhere".
 *
 * ## Why a model rather than a string
 *
 * "Insufficient balance" is true and useless when the balance is visibly sufficient: the amount
 * left nothing over for the fee. A failure someone cannot act on reads as a malfunction, and a
 * wallet that looks like it malfunctioned while holding their money is precisely the impression
 * to avoid. So each failure carries what happened, whether trying again could help, and what to
 * change.
 *
 * Pure — no Android, no JNI. The UI maps [guidanceKey] to localised text.
 */
data class SendFailure(
    val kind: Kind,
    /** Whether attempting the same send again could plausibly succeed. */
    val retryable: Boolean,
    /** Stable key the UI resolves to localised guidance. */
    val guidanceKey: String,
    /** The original reason, never discarded — for an unanticipated failure it is the only clue
     *  anyone will have, and it is what a bug report needs to contain. */
    val rawReason: String,
) {
    enum class Kind { INSUFFICIENT, BROADCAST, SIGNING, ADDRESS, AMOUNT, SEND_GATE, UNSURE, HELD_ALREADY, UNKNOWN }

    /** Whether the screen may say nothing left the wallet: not for [Kind.UNSURE] or [Kind.HELD_ALREADY]. */
    val nothingSent: Boolean get() = kind != Kind.UNSURE && kind != Kind.HELD_ALREADY

    companion object {
        /**
         * Classify a reason from [app.aroundtheblock.wallet.core.TxResult.Error].
         *
         * Matched on content rather than equality: these strings are produced in several places
         * and get reworded, and a classifier that silently degrades to UNKNOWN when someone
         * fixes a typo is worse than no classifier.
         */
        /** What a send screen reports for a send the wallet's send gate refused (TX-QUEUE). The screen shows
         *  the gate's own wording for [Kind.SEND_GATE], never this text. */
        const val SEND_GATE_REASON = "The send gate held this send back: nothing was sent."

        /** A recovery step was not signed because this wallet's history is not complete: nothing was sent, and it can
         *  be when the sync has finished. */
        const val SYNC_FIRST_REASON = "This wallet has not finished syncing: nothing was signed or sent."

        /**
         * TX-QUEUE (design 5.6): a send whose save did not land was taken back, but neither its "rolled back"
         * mark nor a later save landed, so the disk may still hold it. Not "nothing was sent": the screen says
         * it may still go out ([Kind.UNSURE]).
         */
        const val UNSURE_REASON = "The send was taken back, but whether the wallet's saved copy still holds it is unknown."

        /**
         * TX-QUEUE ([SendOrder.Outcome.KeptHeld]): the wallet held this very send before the try, and saving it
         * again did not land. Nothing was taken back, so [UNSURE_REASON] would be untrue: the earlier send may
         * already be on the network ([Kind.HELD_ALREADY]).
         */
        const val HELD_ALREADY_REASON = "The wallet already held this send, and saving it again did not land."

        fun of(reason: String?): SendFailure {
            val raw = reason?.trim().orEmpty()
            val r = raw.lowercase()
            return when {
                raw == UNSURE_REASON -> SendFailure(
                    // Trying again could send twice: the first may still go out.
                    Kind.UNSURE, retryable = false, guidanceKey = "send_fail_unsure", rawReason = raw,
                )
                raw == HELD_ALREADY_REASON -> SendFailure(
                    Kind.HELD_ALREADY, retryable = false, guidanceKey = "send_fail_held_already", rawReason = raw,
                )
                raw == SEND_GATE_REASON -> SendFailure(
                    // Waiting for the last send's confirmations, or for the history: the same send works later.
                    Kind.SEND_GATE, retryable = true, guidanceKey = "send_gate", rawReason = raw,
                )
                raw.isEmpty() -> SendFailure(
                    Kind.UNKNOWN, retryable = true, guidanceKey = "send_fail_unknown",
                    rawReason = "The transaction could not be sent.",
                )
                r.contains("insufficient") -> SendFailure(
                    Kind.INSUFFICIENT, retryable = false,
                    // Names the fee, because that is the part that surprises people: the balance
                    // looks like enough until the network fee has to come out of it too.
                    guidanceKey = "send_fail_insufficient_fee", rawReason = raw,
                )
                r.contains("broadcast") -> SendFailure(
                    // Built and signed; only relay failed. Peers come and go, so the same send
                    // may work moments later — this is the one worth offering a retry on.
                    Kind.BROADCAST, retryable = true,
                    guidanceKey = "send_fail_broadcast", rawReason = raw,
                )
                r.contains("sign") -> SendFailure(
                    Kind.SIGNING, retryable = false,
                    guidanceKey = "send_fail_signing", rawReason = raw,
                )
                r.contains("address") -> SendFailure(
                    Kind.ADDRESS, retryable = false,
                    guidanceKey = "send_fail_address", rawReason = raw,
                )
                r.contains("amount") -> SendFailure(
                    Kind.AMOUNT, retryable = false,
                    guidanceKey = "send_fail_amount", rawReason = raw,
                )
                else -> SendFailure(
                    Kind.UNKNOWN, retryable = true,
                    guidanceKey = "send_fail_unknown", rawReason = raw,
                )
            }
        }
    }
}
