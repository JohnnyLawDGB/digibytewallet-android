package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.core.model.DigiDollarEvent
import app.aroundtheblock.wallet.ui.components.RowDirection
import app.aroundtheblock.wallet.ui.components.TxKind
import app.aroundtheblock.wallet.ui.components.rowLook
import app.aroundtheblock.wallet.ui.wallet.RowDetails
import java.math.BigDecimal
import java.time.Instant

/**
 * The payment history as CSV text. The columns are a contract shared with iOS: design
 * `docs/superpowers/specs/2026-12-31-address-book-notes-export-design.md`, section "CSV".
 *
 * Pure, and the same whatever the phone's language is: no figure goes through a formatter that knows a locale.
 * Nothing is computed here. A cell is a figure the activity list shows, written out, or [UNKNOWN]. One column is not on the
 * list, `wallet_change_dgb`: `amount_dgb` leaves a send's fee out and has it in on other rows, so it cannot be added up.
 */
internal object HistoryCsv {
    /** Tells a spreadsheet that the file is UTF-8. */
    const val BOM = "\uFEFF"
    const val HEADER = "date_utc,type,amount_dgb,fee_dgb,wallet_change_dgb,digidollar,asset_id,asset_amount,address,name,note,txid,confirmations"
    const val MIME = "text/csv"

    /** RFC 4180's line end. */
    const val EOL = "\r\n"

    /** A figure this payment has and the wallet does not know. An empty cell is one it does not have, or the app does not show. */
    const val UNKNOWN = "unknown"

    /** One row's line, without its [EOL]. [change] is [app.aroundtheblock.wallet.core.TransactionRows.walletChange]. [name] and [note] are the user's own, "" for none. */
    fun line(tx: TransactionEntity, change: Long?, details: RowDetails, name: String, note: String): String {
        val direction = rowLook(tx.amount, details.kind, details.ddEvent).direction
        val asset = details.kind == TxKind.DIGIASSET
        return listOf(
            Instant.ofEpochSecond(tx.timestamp).toString(),
            type(details, direction),
            dgb(tx.amount),
            if (tx.fee == TransactionEntity.FEE_UNKNOWN) UNKNOWN else dgb(tx.fee),
            change?.let(::dgb) ?: UNKNOWN,
            if (details.kind == TxKind.DIGIDOLLAR) dollars(details.ddEvent, direction) else "",
            if (asset && !details.severalAssets) text(details.assetAmount?.assetId ?: UNKNOWN) else "",
            if (asset) units(details, direction) else "",
            text(tx.toAddress),
            text(name),
            text(note),
            text(tx.txid),
            tx.confirmations.toString(),
        ).joinToString(",")
    }

    /** The name the save dialog offers: the day of the export, in UTC as the dates are, and no wallet's name. */
    fun fileName(now: Instant): String = "holdfast-history-${now.toString().substringBefore('T')}.csv"

    private fun type(details: RowDetails, direction: RowDirection): String {
        val moved = if (direction == RowDirection.OUT) "sent" else "received"
        return when (details.kind) {
            TxKind.DGB -> moved
            TxKind.DIGIASSET -> "asset_$moved"
            TxKind.DIGIDOLLAR -> when (details.ddEvent?.kind) {
                DigiDollarEvent.Kind.MINTED -> "digidollar_minted"
                DigiDollarEvent.Kind.SENT -> "digidollar_sent"
                DigiDollarEvent.Kind.RECEIVED -> "digidollar_received"
                DigiDollarEvent.Kind.SELF_TRANSFER -> "digidollar_to_self"
                DigiDollarEvent.Kind.REDEEMED -> "digidollar_redeemed"
                // What it did cannot be told, so the sign of its DGB movement is not made to say it.
                DigiDollarEvent.Kind.NONE, null -> "digidollar"
            }
        }
    }

    /** All eight decimals, from the whole number of satoshis. */
    private fun dgb(sats: Long): String = BigDecimal.valueOf(sats, 8).toPlainString()

    private fun dollars(event: DigiDollarEvent?, direction: RowDirection): String =
        if (event == null || event.cents <= 0L) UNKNOWN else minus(direction) + BigDecimal.valueOf(event.cents, 2).toPlainString()

    /** Several assets have no one id and no amount in common, though the list shows their count under one name. The list shows an asset whose decimals are not known yet at none. In a file that would be a wrong figure. */
    private fun units(details: RowDetails, direction: RowDirection): String =
        details.assetAmount?.takeIf { details.assetScaleKnown && !details.severalAssets }?.let { minus(direction) + it.quantityText } ?: UNKNOWN

    private fun minus(direction: RowDirection) = if (direction == RowDirection.OUT) "-" else ""

    /**
     * A text cell: one that would break the line, for a comma, semicolon or tab reader, is quoted, with its own quotes doubled, and one a spreadsheet would run
     * as a formula gets a `'`. So does a formula character further in that a reader could make the start of a cell: our
     * quotes mean nothing to one that splits on semicolons (Excel in many languages) or tabs, so after a `;`, a tab or a
     * line break, whatever spaces and quotes lie between, the `'` stands right before it.
     */
    internal fun text(value: String): String {
        val whole = if (value.startsWith("\t") || value.startsWith("\r")) "'$value" else value
        val safe = CELL_START.replace(whole) { it.value + "'" }
        return if (safe.any { it in BREAKS }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    /** Up to a formula character. Its last four are the full-width forms, which a Chinese or Japanese spreadsheet reads as the plain ones. */
    private val CELL_START = Regex("(?:^|[;\\t\\r\\n\\x0B\\f\\x85\\u2028\\u2029])[\\p{Z}\\p{Cf}\\t\\r\\n\"]*(?=[=+\\-@\\uFF1D\\uFF0B\\uFF0D\\uFF20])")
    private const val BREAKS = "\",;\t\r\n"
}
