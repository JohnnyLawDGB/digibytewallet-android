package app.aroundtheblock.wallet.core.asset.send

import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import java.util.concurrent.ConcurrentHashMap

/**
 * Chooses what an asset send spends, and confirms it before anything is built.
 *
 * Two rules, both from how the protocol moves assets:
 *  - every asset input comes from one address, and the last output returns to it
 *    ([AssetTransferPlanner.plan]), so any unit the instructions do not assign stays there;
 *  - every asset input is confirmed by the indexer to hold exactly the asset being sent at the
 *    recorded quantity ([AssetInputCheck]). An input that holds anything else is set aside and the
 *    send is planned again without it; an input nobody can vouch for stops the send.
 *
 * And one from how the chain moves DigiDollar (ONE-FAMILY, [app.aroundtheblock.wallet.core.asset.OneFamily]):
 * no coin the wallet files as DigiDollar, and no output of a transaction marked both DigiDollar and
 * DigiAsset, is ever an asset input or a fee coin here. A coin that cannot be judged is left out too.
 *
 * No native calls: the creating-transaction check is passed in, so this is testable on the JVM.
 */
class AssetSendSelection(
    private val stackSource: AssetStackSource?,
    /** Whether the transaction that created [txid]:[vout] may have put asset units on it: false
     *  when it has no data (OP_RETURN) output or its carrier directs none there
     *  ([app.aroundtheblock.wallet.core.asset.feeCoinParentMayCredit]), true when it may, null when
     *  it cannot be read. */
    private val parentMayCredit: (txid: String, vout: Int) -> Boolean?,
    /** ONE-FAMILY: true when [txid]:[vout] may be spent by no asset send, false when it may, null when
     *  it cannot be judged. Only `false` is offered. No default: a caller must answer it. */
    private val outpointOtherFamily: (txid: String, vout: Int) -> Boolean?,
) {

    sealed interface Outcome {
        data class Planned(val plan: AssetTransferPlan) : Outcome
        /** The asset's coins could not be confirmed right now: nothing is sent on a guess. */
        data object Unverified : Outcome
        /** No coin left that is confirmed to hold only this asset covers the amount. */
        data object Unconfirmed : Outcome
        /** The amount needs coins at more than one address; [largestSingleSource] is the most
         *  one send can move. */
        data class SpansAddresses(val largestSingleSource: Long) : Outcome
        /** The plan could not be made for an ordinary reason (not enough asset or DGB, …). */
        data class NotPlanned(val message: String) : Outcome
    }

    /** Outpoints confirmed (key includes asset and quantity), and outpoints the indexer reported
     *  holding something other than exactly the asset, kept for the life of the process: an
     *  unspent output's stack does not change. */
    private val verified = ConcurrentHashMap.newKeySet<String>()
    private val setAside = ConcurrentHashMap.newKeySet<String>()

    suspend fun choose(
        assetId: String,
        assetUtxos: List<UtxoEntity>,
        dgbUtxos: List<UtxoEntity>,
        quantity: Long,
        feePerKb: Long,
    ): Outcome {
        val source = stackSource ?: return Outcome.Unverified
        val offerable: (UtxoEntity) -> Boolean = { outpointOtherFamily(it.txid, it.vout) == false }
        // A row of quantity 0 is a coin known to hold nothing (AssetCreditRules labels it with the one asset its
        // transaction moved): 4.1.5's DGB change, at the asset's own address. Kept here it is an asset coin that brings
        // no units, and AssetCoinSelector then takes it out of the fee coins: "Not enough DGB for fee: have 0".
        val assetUtxos = assetUtxos.filter { it.assetQuantity > 0L && offerable(it) }
        val dgbUtxos = dgbUtxos.filter(offerable)
        val total = app.aroundtheblock.wallet.core.asset.AssetSums.saturating(assetUtxos.map { it.assetQuantity })
        if (total < quantity) return Outcome.NotPlanned("Not enough asset: need $quantity, have $total")

        // Each round either plans and confirms, stops, or sets at least one more coin aside; the
        // coin count bounds the rounds.
        // Left out of this send only: outputs the indexer does not (yet) report as unspent or
        // holding anything — unconfirmed, or the indexer behind. A later send asks again.
        val notYet = HashSet<String>()
        for (round in 0..assetUtxos.size) {
            val candidates = assetUtxos.filter { outpoint(it) !in setAside && outpoint(it) !in notYet }
            val groups = AssetTransferPlanner.sourceGroups(candidates, quantity)
            if (groups.isEmpty()) {
                return if (app.aroundtheblock.wallet.core.asset.AssetSums.saturating(candidates.map { it.assetQuantity }) >= quantity) {
                    Outcome.SpansAddresses(AssetTransferPlanner.largestSingleSource(candidates))
                } else {
                    Outcome.Unconfirmed
                }
            }
            val group = groups.first()
            val sourceScript = group.first().scriptPubKey
            val feeCoins = dgbUtxos.filter {
                AssetTransferPlanner.feeCoinEligible(it, sourceScript, parentMayCredit(it.txid, it.vout))
            }
            val plan = when (val r = AssetTransferPlanner.plan(group, feeCoins, quantity, feePerKb)) {
                is AssetTransferPlanner.Result.Refused -> return Outcome.NotPlanned(
                    if (r.message.startsWith("Not enough DGB") && feeCoins.size < dgbUtxos.size) {
                        r.message + " (an asset send's fee is paid only from coins received in ordinary payments or held at the asset's own address)"
                    } else r.message,
                )
                is AssetTransferPlanner.Result.Ready -> r.plan
            }
            var allConfirmed = true
            for (input in plan.assetInputs) {
                val key = confirmedKey(input, assetId)
                if (key in verified) continue
                val lookup = source.stackOf(input.txid, input.vout)
                when (AssetInputCheck.judge(lookup, assetId, input.assetQuantity)) {
                    AssetInputCheck.Verdict.VERIFIED -> verified += key
                    AssetInputCheck.Verdict.MISMATCH -> {
                        // Remembered only when the indexer positively reports other contents.
                        if (lookup is StackLookup.Found && lookup.entries.isNotEmpty()) setAside += outpoint(input)
                        else notYet += outpoint(input)
                        allConfirmed = false
                    }
                    AssetInputCheck.Verdict.UNAVAILABLE -> return Outcome.Unverified
                }
            }
            if (allConfirmed) return Outcome.Planned(plan)
        }
        return Outcome.Unconfirmed
    }

    /** Outpoints this process has set aside, for logging. */
    fun setAsideOutpoints(): Set<String> = setAside.toSet()

    private fun outpoint(u: UtxoEntity) = "${u.txid.lowercase()}:${u.vout}"
    private fun confirmedKey(u: UtxoEntity, assetId: String) = "${outpoint(u)}:$assetId:${u.assetQuantity}"
}
