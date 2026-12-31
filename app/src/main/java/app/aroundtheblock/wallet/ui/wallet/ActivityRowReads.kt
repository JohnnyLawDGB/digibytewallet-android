package app.aroundtheblock.wallet.ui.wallet

import android.content.Context
import app.aroundtheblock.wallet.core.TransactionRows
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.AssetTxAmount
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.core.model.DigiDollarEvent
import app.aroundtheblock.wallet.core.sync.ChainTipPolicy
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import app.aroundtheblock.wallet.ui.components.TxKind
import app.aroundtheblock.wallet.ui.components.classifyTxKind

/** What a row shows beyond the core's own figures. */
internal class RowDetails(
    val kind: TxKind,
    val ddEvent: DigiDollarEvent? = null,
    val assetAmount: AssetTxAmount? = null,
    /** [assetAmount] is at the asset's own decimals, not at a 0 that stands in for them ([scaleKnown]). */
    val assetScaleKnown: Boolean = false,
    /** It moves more than one asset: [assetAmount] is their combined count under one of their names. */
    val severalAssets: Boolean = false,
)

/**
 * What the activity list reads for a row, one copy: the list ([WalletViewModel]) and the CSV export both take it
 * from here, so the file cannot say something else than the screen. Display only, as [TransactionRows] is.
 */
internal object ActivityRowReads {

    /** The tip confirmations count from, for the [newest] rows the list shows. [nativeTip] is recorded as last seen. */
    fun confirmationTip(context: Context, nativeTip: Long, newest: List<TransactionRows.Row>): Long {
        // Exclude unconfirmed txs: their blockHeight is TX_UNCONFIRMED (native INT32_MAX = 2_147_483_647).
        val maxTxHeight = newest.map { it.blockHeight }.filter { it > 0 && it < Int.MAX_VALUE.toLong() }.maxOrNull() ?: 0L
        if (nativeTip > 0) ChainTipStore.record(context, nativeTip)
        return ChainTipPolicy.effectiveChainTip(
            nativeTip = nativeTip,
            persistedTip = ChainTipStore.read(context),
            maxTxHeight = maxTxHeight,
        )
    }

    /** DigiAsset if the wallet tracks an asset output for it, else DigiDollar per the native classifier, else plain DGB. */
    fun kind(txid: String, assetTxids: Set<String>): TxKind =
        classifyTxKind(txid in assetTxids, runCatching { NativeBridge.digiDollarTxType(txid) }.getOrDefault(0))

    /**
     * What a DigiDollar transaction did, read from the transaction itself (its DigiDollar type, and whose outputs it
     * pays and spends): a mint, a transfer sent or received, a transfer to the wallet itself, a redemption. The DGB
     * movement is not read for it: a mint sends DGB away while dollars arrive, a redemption brings DGB back while
     * dollars are burned. Null for any other row, and when it cannot be told.
     */
    fun ddEvent(txid: String, kind: TxKind?): DigiDollarEvent? {
        if (kind != TxKind.DIGIDOLLAR) return null
        return DigiDollarEvent.of(runCatching { NativeBridge.digiDollarEvent(txid) }.getOrNull())
            ?.takeIf { it.kind != DigiDollarEvent.Kind.NONE }
    }

    /** The units an asset row moved (ownership-bucketed, direction-aware); null when they cannot be told. */
    suspend fun assetAmount(assets: AssetManager, tx: TransactionEntity, ownedScripts: Set<String>): AssetTxAmount? =
        runCatching { assets.assetAmountForTx(tx.txid, tx.amount < 0, ownedScripts) }.getOrNull()

    /**
     * Whether [shown], the decimals of an asset's metadata row, are its own: they are what its issuance fixes
     * ([proven]), or no issuance has been reached and the row holds some. A 0 with no proof is what a row reads
     * before the asset is known, and no proof (`AssetManager.provenDecimals`).
     */
    fun scaleKnown(shown: Int, proven: Int?): Boolean = if (proven != null) shown == proven else shown > 0
}
