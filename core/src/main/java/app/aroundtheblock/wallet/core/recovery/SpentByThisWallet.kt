package app.aroundtheblock.wallet.core.recovery

/**
 * Takes out of a scan's answer the coins a transaction of THIS wallet already spends (KOMODO-PHRASE).
 *
 * A sweep that pays this wallet is one of its transactions from the moment it is sent. Until the lookup server has
 * seen it, a new scan still lists the coins it spends: shown, they would be counted a second time beside the money on
 * its way, and planned, they would make the signer refuse the whole transaction they are in. A wallet that cannot be
 * asked changes nothing here; the signer's own gate still refuses a second spend.
 *
 * Asked with `NativeBridge.spentOutpoints`, never `classifyOutpoints`: the coins belong to another wallet, this one
 * does not hold the transactions they came from, and `classifyOutpoints` answers NOT_HELD for that before it looks
 * at what is spent.
 *
 * A sweep to an address outside this wallet is not one of its transactions: nothing here knows what it spent, and the
 * result screen says so.
 */
object SpentByThisWallet {

    /** [spentOutpoints]: per `txid|vout`, 1 when this wallet spends it; or null. */
    fun dropFrom(
        done: RecoveryScanService.State.Done,
        spentOutpoints: (Array<String>) -> IntArray?,
    ): RecoveryScanService.State.Done {
        var dropped = false
        val results = done.results.map { r ->
            if (r.utxos.isEmpty()) return@map r
            val spent = runCatching { spentOutpoints(r.utxos.map { "${it.txid.lowercase()}|${it.vout}" }.toTypedArray()) }.getOrNull()
            if (spent == null || spent.size != r.utxos.size || spent.none { it == SPENT }) return@map r
            dropped = true
            r.copy(utxos = r.utxos.filterIndexed { i, _ -> spent[i] != SPENT })
        }
        return if (dropped) done.copy(results = results) else done
    }

    private const val SPENT = 1
}
