package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.Delivery

/**
 * Where a DigiDollar send stands after its credential prompt, and what the screen may say about it.
 *
 * The same rule as a DGB send ([app.aroundtheblock.wallet.core.TransactionBuilder.sendPrepared]):
 * "Sent" means a peer took the transaction; until then it is not sent.
 */
sealed class DigiDollarSendState {
    /** Signed and published, its verdict not yet read: "Broadcasting…". */
    data object Sending : DigiDollarSendState()

    /** A peer took the transaction (it requested or relayed it, or a block confirmed it): "Sent". */
    data class Sent(val txid: String) : DigiDollarSendState()

    /** Published, and no peer has taken it yet. The wallet holds it, has recorded it for the stranded-send
     *  sweep to publish again, and it is never reported as sent. */
    data class NotYetRelayed(val txid: String) : DigiDollarSendState()

    /** TX-QUEUE: the wallet's send gate held it back (the last send has fewer than 3 confirmations, or the
     *  history is not complete). Nothing was held or published; the screen says why with the gate's wording. */
    data object Refused : DigiDollarSendState()

    /** Nothing was signed or published: the wallet changed while the prompt was up (the transfer would
     *  no longer be the approved send at the approved fee), the session is locked, or it cannot be built. */
    data class NotSent(val message: String) : DigiDollarSendState()
}

/**
 * The steps of a DigiDollar send after its credential prompt, in the only order they run.
 *
 *  1. [sign] builds the approved transfer again and signs it — or returns null, and then nothing was signed
 *     and nothing happens;
 *  2. [send] hands the signed bytes to the order of every send (TX-QUEUE, design 5.6,
 *     [SendOrder]): registered behind the send gate, the wallet's transactions saved, the txid recorded for
 *     the stranded-send sweep, and only then published. A gate refusal is [DigiDollarSendState.Refused]; a
 *     send that was not held, or was taken back because its save did not land, is
 *     [DigiDollarSendState.NotSent]: nothing went on the network;
 *  3. only then is the publish verdict read ([awaitVerdict]), and the send is [DigiDollarSendState.Sent]
 *     only when a peer took it; any other verdict, or none, is [DigiDollarSendState.NotYetRelayed].
 *
 * Pure: every step is handed in, so the order is testable without a wallet.
 */
class DigiDollarSend<P>(
    private val sign: suspend (P) -> ByteArray?,
    private val send: suspend (signedTx: ByteArray, prepared: P) -> SendOrder.Outcome,
    private val awaitVerdict: suspend (txid: String) -> Delivery,
    /** Asked only when [sign] returned null: whether the send gate holds sends back now. */
    private val gateHoldsBack: suspend () -> Boolean = { false },
) {
    /** Runs the send of [prepared], telling [report] each state it reaches; returns the last. */
    suspend fun run(prepared: P, report: (DigiDollarSendState) -> Unit = {}): DigiDollarSendState {
        report(DigiDollarSendState.Sending)
        // A null signature while the send gate holds sends back is the core's signer gate (G1) refusing a send
        // whose gate closed during the prompt: the screen says why (PR 343 review 10).
        val signed = sign(prepared)
            ?: return (if (gateHoldsBack()) DigiDollarSendState.Refused else DigiDollarSendState.NotSent(NOT_SENT))
                .also(report)
        val outcome = when (val sent = send(signed, prepared)) {
            is SendOrder.Outcome.Sent ->
                if (sent.published && awaitVerdict(sent.txid) == Delivery.RELAYED) DigiDollarSendState.Sent(sent.txid)
                else DigiDollarSendState.NotYetRelayed(sent.txid)
            SendOrder.Outcome.GateRefused -> DigiDollarSendState.Refused
            is SendOrder.Outcome.TakenBack ->
                DigiDollarSendState.NotSent(if (sent.unsure) SendFailure.UNSURE_REASON else NOT_SENT)
            // Held before this order and left as it was: it may already be on the network.
            is SendOrder.Outcome.KeptHeld -> DigiDollarSendState.NotSent(SendFailure.HELD_ALREADY_REASON)
            SendOrder.Outcome.NotSent -> DigiDollarSendState.NotSent(NOT_SENT)
        }
        report(outcome)
        return outcome
    }

    companion object {
        /** What a send that went nowhere reports: the send screen's general failure wording. */
        const val NOT_SENT = "The transaction could not be sent."
    }
}
