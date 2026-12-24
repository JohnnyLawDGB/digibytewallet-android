package app.aroundtheblock.wallet.core.asset

import java.util.concurrent.ConcurrentHashMap

/**
 * The receipts one [AssetManager.indexerWaitPass] found waiting on the DigiAsset index, and which
 * of them got no answer the last time they were asked (#355, Codex P2). The assets screen's
 * "could not be reached" note is decided from this at the end of a pass, not from whichever lookup
 * happened to come last: a pass that asked two outputs, one unanswered and one answered after it,
 * still has a receipt waiting on a failed lookup. A receipt the recheck interval kept from being
 * asked again keeps its last outcome. Nothing here decides what counts: rows stay as they are.
 */
internal class IndexerReceiptLedger {
    private val waitingThisPass = ConcurrentHashMap.newKeySet<String>()
    private val unanswered = ConcurrentHashMap.newKeySet<String>()

    fun startPass() = waitingThisPass.clear()

    /** [key] is waiting on the index in this pass, whether or not it is asked now. */
    fun waiting(key: String) { waitingThisPass.add(key) }

    /** [key] was asked; [answered] is false for no answer at all (Unavailable). */
    fun asked(key: String, answered: Boolean) {
        if (answered) unanswered.remove(key) else unanswered.add(key)
    }

    /** At the end of a pass: drop the outcomes of receipts no longer waiting, and say whether one
     *  still waiting is on a lookup that got no answer. */
    fun endPassHasOutstanding(): Boolean {
        unanswered.retainAll(waitingThisPass)
        return unanswered.isNotEmpty()
    }

    fun clear() = unanswered.clear()
}
