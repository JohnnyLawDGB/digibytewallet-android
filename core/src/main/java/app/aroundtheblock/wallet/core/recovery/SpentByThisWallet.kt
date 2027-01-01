package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.WalletOutpointCode

/**
 * Takes out of a scan's answer the coins a transaction of THIS wallet already spends (KOMODO-PHRASE).
 *
 * A sweep that pays this wallet is one of its transactions from the moment it is signed. Until the lookup server has
 * seen it, a new scan still lists the coins it spends: shown, they would be counted a second time beside the money on
 * its way, and planned, they would make the signer refuse the whole transaction they are in. A wallet that cannot be
 * asked changes nothing here; the signer's own gate still refuses a second spend.
 */
object SpentByThisWallet {

    /** @param walletCodes `NativeBridge.classifyOutpoints`: one [WalletOutpointCode] per `txid|vout`, or null. */
    fun dropFrom(
        done: RecoveryScanService.State.Done,
        walletCodes: (Array<String>) -> IntArray?,
    ): RecoveryScanService.State.Done {
        var dropped = false
        val results = done.results.map { r ->
            if (r.utxos.isEmpty()) return@map r
            val codes = runCatching { walletCodes(r.utxos.map { "${it.txid.lowercase()}|${it.vout}" }.toTypedArray()) }.getOrNull()
            if (codes == null || codes.size != r.utxos.size || codes.none { it == WalletOutpointCode.SPENT }) return@map r
            dropped = true
            r.copy(utxos = r.utxos.filterIndexed { i, _ -> codes[i] != WalletOutpointCode.SPENT })
        }
        return if (dropped) done.copy(results = results) else done
    }
}
