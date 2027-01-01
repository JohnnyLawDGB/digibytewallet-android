package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.bridge.NativeBridge

/**
 * Which of a profile's coins go in which sweep transaction. The rule is the core's (BRLegacySweepPlan.h): coins that
 * fit one transaction go in one, as ever; more than that go largest first, as many to a transaction as the signer
 * takes; coins too small for their fee are left.
 *
 * @property fees    the fee of each transaction, in the order they are sent.
 * @property txOf    per coin, in the order it was given, its transaction's number, or [LEFT].
 */
data class SweepPlan(val fees: List<Long>, val txOf: List<Int>) {

    val transactions: Int get() = fees.size

    /** The positions of the coins of transaction [tx], in the order they were given. */
    fun coinsOf(tx: Int): List<Int> = txOf.indices.filter { txOf[it] == tx }

    val left: List<Int> get() = coinsOf(LEFT)

    companion object {
        const val LEFT = -1

        /** The core's plan, or null when it gave none. */
        val Core: (amounts: LongArray, feePerKb: Long) -> SweepPlan? = { amounts, feePerKb ->
            NativeBridge.legacySweepPlan(amounts, feePerKb)?.let { parse(it, amounts.size) }
        }

        /** `[n, fee × n, transaction of each coin × coins]`, or null when it is not that for [coins] coins. */
        internal fun parse(answer: LongArray, coins: Int): SweepPlan? {
            val n = answer.firstOrNull() ?: return null
            if (n < 0 || n > coins || answer.size.toLong() != 1 + n + coins) return null
            val at = 1 + n.toInt()
            val txOf = (at until answer.size).map { answer[it] }
            if (txOf.any { it != LEFT.toLong() && it !in 0 until n }) return null
            return SweepPlan((1 until at).map { answer[it] }, txOf.map { it.toInt() })
        }
    }
}

/** What a sweep of these findings would do, for the review before it. Nothing is signed or sent. */
data class SweepPreview(
    val transactions: Int,
    val feeSat: Long,
    val arrivingSat: Long,
    /** Coins that stay because moving them costs too much of what they hold. */
    val leftSmallCount: Int,
    val leftSmallSat: Long,
) {
    companion object {
        /**
         * Counts what [LegacySweepService] would sweep now: coins whose own parent transaction is in the scan's
         * answer, states their amount and carries no DigiAsset. DigiAsset and DigiDollar moves, which run first and
         * may use some of these coins for their fees, are not in the figures.
         */
        fun of(
            results: List<RecoveryScanService.ProfileResult>,
            feePerKb: Long = LegacySweepService.FEE_PER_KB,
            parents: RawTxBinding = RawTxBinding.native(),
            isAssetTx: (ByteArray) -> Boolean = { NativeBridge.isAssetTransaction(it) },
            plan: (LongArray, Long) -> SweepPlan? = SweepPlan.Core,
        ): SweepPreview? {
            var txs = 0
            var fee = 0L
            var arriving = 0L
            var left = 0
            var leftSat = 0L
            for (r in results) {
                val checked = parents.check(r) as? RawTxBinding.Verdict.Checked ?: continue
                val asset = HashMap<String, Boolean>()
                val amounts = r.utxos.mapNotNull { u ->
                    val coin = checked.proven(u) ?: return@mapNotNull null
                    val carries = asset.getOrPut(u.txid) {
                        r.rawTxs[u.txid]?.hex?.let(::hexBytesOrNull)
                            ?.let { runCatching { isAssetTx(it) }.getOrDefault(true) } ?: true
                    }
                    coin.amountSatoshi.takeUnless { carries }
                }.toLongArray()
                if (amounts.isEmpty()) continue
                val p = plan(amounts, feePerKb) ?: return null
                txs += p.transactions
                fee += p.fees.sum()
                for (i in amounts.indices) {
                    if (p.txOf[i] == SweepPlan.LEFT) { left++; leftSat += amounts[i] } else arriving += amounts[i]
                }
            }
            return SweepPreview(txs, fee, arriving - fee, left, leftSat)
        }
    }
}

/** Strict hex to bytes, or null. */
fun hexBytesOrNull(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(hex[2 * i], 16)
        val lo = Character.digit(hex[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
