package app.aroundtheblock.wallet.ui.wallet

/**
 * The "restored, but no funds found?" card on the wallet screen (SECURUS-MIGRATION). A phrase from
 * another wallet app can hold its coins on address formats a normal restore does not look at; the
 * card offers the existing other-formats check. It only OFFERS: the check sends the phrase's
 * derived addresses to the lookup service, so nothing here ever starts it.
 */
enum class RestoreNudge {
    /** Show the card. */
    SHOW,
    /** Not now: the answer may change (not synced yet, wallet not loaded). */
    HIDE,
    /** Never again for this wallet: dismissed, or the wallet has shown a transaction or a balance. */
    CLOSED;

    companion object {
        /**
         * The decision for one wallet, from what that wallet shows now.
         *
         * @param restored the wallet's record says a restore made it (a create, or an older record
         *   that does not say, never shows the card).
         * @param synced the wallet's persisted `has_synced`, read BEFORE the counts below, so a
         *   true here means the counts are those of a finished scan.
         * @param walletLoaded the native wallet is loaded: zero counts from an unloaded wallet say nothing.
         * @param closed the stored answer ([app.aroundtheblock.wallet.core.wallets.RestoreNudgeStore]).
         */
        fun of(
            restored: Boolean,
            synced: Boolean,
            walletLoaded: Boolean,
            transactionCount: Int,
            balanceSat: Long,
            digiDollarCents: Long,
            closed: Boolean,
        ): RestoreNudge = when {
            closed || !restored -> CLOSED
            !walletLoaded -> HIDE
            // Found something, synced or not: the restore looked in the right place.
            transactionCount > 0 || balanceSat > 0L || digiDollarCents > 0L -> CLOSED
            !synced -> HIDE
            else -> SHOW
        }
    }
}
