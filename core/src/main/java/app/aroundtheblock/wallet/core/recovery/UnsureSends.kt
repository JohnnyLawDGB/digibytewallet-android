package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.send.SendOrder

/**
 * The coins of recovery transactions that were handed over in this session and that this wallet cannot answer for.
 *
 * A recovery spends coins of ANOTHER wallet. When its transaction is one this wallet holds, the wallet knows what it
 * spent ([SpentByThisWallet]). It does not when the send ended in an error, or was stopped and may still go out, or
 * was held from an earlier try, nor when it pays an address outside this wallet (an outside sweep, and the split that
 * gives each DigiAsset its fee). A second transaction on the same coins would be in conflict with the first, and one
 * of the two would die: perhaps the one that carries the dollars or the asset.
 *
 * So the coins are noted BEFORE the send is handed over and taken off again only when it is certain that nothing of it
 * went out. Every later step of the run leaves them alone, and so does every scan until the app is closed. Kept in
 * memory only: outpoints, no key and no address.
 */
class UnsureSends {

    private val noted = HashSet<String>()

    /** `txid:vout` of every coin to leave alone. */
    fun outpoints(): Set<String> = synchronized(noted) { HashSet(noted) }

    /**
     * Hands one transaction over. [walletHolds]: whether, once sent, it is one of this wallet's transactions. What
     * [send] throws is thrown on, with the coins left noted.
     */
    fun sending(inputs: Collection<String>, walletHolds: Boolean, send: () -> SendOrder.Outcome): SendOrder.Outcome {
        val fresh = synchronized(noted) { inputs.map { it.lowercase() }.filter { noted.add(it) } }
        val outcome = send()
        val settled = when (outcome) {
            is SendOrder.Outcome.Sent -> walletHolds
            is SendOrder.Outcome.TakenBack -> !outcome.unsure
            is SendOrder.Outcome.KeptHeld -> false
            SendOrder.Outcome.GateRefused, SendOrder.Outcome.NotSent -> true
        }
        if (settled) synchronized(noted) { noted.removeAll(fresh.toSet()) }
        return outcome
    }

    /** [done] without the noted coins; how many there were is in [RecoveryScanService.State.Done.leftAlone]. */
    fun dropFrom(done: RecoveryScanService.State.Done): RecoveryScanService.State.Done {
        val out = outpoints()
        if (out.isEmpty()) return done
        var n = 0
        val results = done.results.map { r ->
            val kept = r.utxos.filterNot { outpointOf(it.txid, it.vout) in out }
            n += r.utxos.size - kept.size
            if (kept.size == r.utxos.size) r else r.copy(utxos = kept)
        }
        val dollars = dollars(done.digiDollar)
        return if (n == 0 && dollars === done.digiDollar) done
            else done.copy(results = results, digiDollar = dollars, leftAlone = n)
    }

    /**
     * What may be said and done about DigiDollar. A move always takes the whole balance, so when one of the outpoints
     * is noted the figure is not this phrase's to give any more: it reads as not checked, never as zero.
     */
    fun dollars(scan: DigiDollarScan.Result?): DigiDollarScan.Result? {
        val out = outpoints()
        if (scan == null || scan.holdings.none { outpointOf(it.txid, it.vout) in out }) return scan
        return DigiDollarScan.Result(cents = 0L, holdings = emptyList(), reachable = false, unlocatableCents = 0L)
    }

    companion object {
        /** The one of this session, which every production step uses. */
        val session = UnsureSends()

        internal fun outpointOf(txid: String, vout: Int) = "${txid.lowercase()}:$vout"
    }
}
