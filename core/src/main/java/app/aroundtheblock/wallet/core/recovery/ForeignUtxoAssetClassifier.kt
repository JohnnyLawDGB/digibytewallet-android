package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.UtxoEntry

/**
 * Answers, for each UTXO on a foreign seed, "does this outpoint carry a DigiAsset?"
 *
 * Feeds [SweepPartition], which owns what to do with the answer. This half owns only whether the
 * question can be answered at all, and it is built to say "I don't know" rather than guess —
 * because the caller treats "don't know" as "do not sweep", and the alternative to over-holding
 * is burning somebody's asset.
 *
 * ## How it decides
 *
 * The wallet's own asset detection works off transactions registered in `BRWallet`, which a
 * foreign seed's transactions are not. What it can do is fetch the raw transaction that created
 * each outpoint and ask whether that transaction carries a DigiAsset marker at all.
 *
 * That is deliberately coarser than "does *this output* receive units". If the parent transaction
 * is an asset transaction, every one of its outputs is held back, including what may be ordinary
 * DGB change. Over-holding costs a manual move later; under-holding destroys an asset. The
 * asymmetry is the entire reason this class exists, and `AssetTxQuantity` already states the
 * principle: keeping an output out of a plain-DGB spend is a fail-closed decision that must not
 * wait on the quantity being knowable.
 *
 * Both dependencies are injected so the rule is testable without a network or JNI.
 */
class ForeignUtxoAssetClassifier(
    /** Raw transaction bytes for a txid, or null when it could not be fetched. */
    private val fetchRawTx: suspend (txid: String) -> ByteArray?,
    /** Whether raw transaction bytes carry a DigiAsset marker. `NativeBridge::isAssetTransaction`
     *  in production; a lambda in tests. */
    private val isAssetTx: (ByteArray) -> Boolean,
    /**
     * Transfer-rule state of the asset the transaction [txid] carries. Production wires
     * `AssetManager.verifyTransferRulesForTx`, which walks to the issuance and asks the proxy.
     * The default is UNKNOWN — the fail-closed value — so a caller that does not wire it cannot
     * move an asset at all. A rule-bound asset moved by a plain transfer is destroyed by every
     * DigiAsset Core indexer; leaving it on the old seed costs nothing.
     */
    private val resolveRuleState: suspend (txid: String) -> app.aroundtheblock.wallet.core.asset.rules.TransferRuleState =
        { app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN },
    /**
     * The output scripts of raw transaction bytes, in output order, or null when they were not read.
     * ONE-FAMILY reads a "DD" or OP_DIGIDOLLAR OP_RETURN as a DigiDollar marking as well as the
     * nVersion marker. Production wires `NativeBridge::getRawTransactionOutputs`, the parser
     * [isAssetTx] uses; an asset transaction whose scripts come back unread is held (UNKNOWN).
     * Required: a test with no scripts passes a reader that returns null.
     */
    private val rawOutputScripts: (ByteArray) -> List<ByteArray>?,
    /**
     * The id of raw transaction bytes, or null when they have none. Lets [classify] use bytes the caller
     * already holds: bytes whose own id is the txid ARE that transaction, whoever sent them. Production:
     * [RawTxBinding.transactionId]. The default binds nothing, so every parent is fetched.
     */
    private val txidOf: (ByteArray) -> String? = { null },
) {

    /** What was learned about one outpoint. */
    data class Verdict(
        val classified: Boolean,
        val carriesAsset: Boolean,
        /** Only meaningful when [carriesAsset]; null otherwise. */
        val ruleState: app.aroundtheblock.wallet.core.asset.rules.TransferRuleState? = null,
    ) {
        companion object {
            val PLAIN = Verdict(classified = true, carriesAsset = false)
            val ASSET = Verdict(classified = true, carriesAsset = true)
            /** Could not be answered — the caller must hold the outpoint back. */
            val UNKNOWN = Verdict(classified = false, carriesAsset = false)
        }
    }

    /**
     * Classify every outpoint, fetching each parent transaction once however many of its outputs
     * appear.
     *
     * A fetch failure or a parser throw yields [Verdict.UNKNOWN] for that outpoint rather than
     * aborting the scan: one unreachable transaction must not strand a whole wallet's recovery,
     * and the unknown outpoints are reported to the user rather than silently dropped. A resolver
     * failure yields an ASSET verdict with rule state UNKNOWN: the outpoint is held AND not moved.
     *
     * [supplied] is the parents the scan's own answer carried. One whose computed id is its txid is used;
     * anything else is fetched. An address can hold thousands of coins, and fetching a parent for each, one
     * after the other, runs into the server's rate limit and holds the rest back as "could not check".
     */
    suspend fun classify(
        utxos: List<UtxoEntry>,
        supplied: Map<String, app.aroundtheblock.wallet.core.reconcile.RawTxEntry> = emptyMap(),
    ): Map<UtxoEntry, Verdict> {
        val byTxid = mutableMapOf<String, Verdict>()
        val out = mutableMapOf<UtxoEntry, Verdict>()

        for (utxo in utxos) {
            val verdict = byTxid.getOrPut(utxo.txid) {
                try {
                    val raw = suppliedRaw(utxo.txid, supplied) ?: fetchRawTx(utxo.txid)
                    when {
                        raw == null || raw.isEmpty() -> Verdict.UNKNOWN
                        // ONE-FAMILY: a DigiDollar transaction that also carries a DigiAsset tag is
                        // decided by neither family, so none of its outputs is swept or moved.
                        isAssetTx(raw) && marksDigiDollar(raw) -> Verdict.UNKNOWN
                        isAssetTx(raw) -> Verdict.ASSET.copy(ruleState = ruleStateOf(utxo.txid))
                        else -> Verdict.PLAIN
                    }
                } catch (_: Throwable) {
                    // Includes a native parser throwing on a malformed transaction. Unknown, not
                    // safe: a transaction we cannot parse is exactly the one to be careful with.
                    Verdict.UNKNOWN
                }
            }
            out[utxo] = verdict
        }
        return out
    }

    private fun suppliedRaw(
        txid: String,
        supplied: Map<String, app.aroundtheblock.wallet.core.reconcile.RawTxEntry>,
    ): ByteArray? {
        val raw = supplied[txid]?.hex?.let(::hexBytesOrNull) ?: return null
        return raw.takeIf { runCatching { txidOf(it) }.getOrNull().equals(txid, ignoreCase = true) }
    }

    /** ONE-FAMILY's DigiDollar marking: the nVersion marker, or a DigiDollar OP_RETURN among the outputs.
     *  Scripts that a wired reader could not read count as marked (fail closed). */
    private fun marksDigiDollar(raw: ByteArray): Boolean {
        if (app.aroundtheblock.wallet.core.asset.OneFamily.rawTxMarksDigiDollar(raw) == true) return true
        val scripts = rawOutputScripts(raw) ?: return true
        return app.aroundtheblock.wallet.core.asset.OneFamily.scriptsMarkDigiDollar(scripts)
    }

    private suspend fun ruleStateOf(txid: String): app.aroundtheblock.wallet.core.asset.rules.TransferRuleState =
        try {
            resolveRuleState(txid)
        } catch (_: Throwable) {
            app.aroundtheblock.wallet.core.asset.rules.TransferRuleState.UNKNOWN
        }
}
