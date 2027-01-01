package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.R

/**
 * The "restored, but no funds found?" card on the wallet screen (SECURUS-MIGRATION). A phrase from
 * another wallet app can hold its coins on address formats a normal restore does not look at. The
 * card offers two things, and starts neither: "Look in this wallet" opens the account-trees flow
 * (design 9.4; it searches on the phone, and a DigiAsset it finds is looked up at DigiStamp and
 * DigiScope, like any other), and the existing other-formats check
 * opens Recover funds, which sends the phrase's derived addresses to the lookup server it names and
 * asks nothing before its own tap. With the account trees on the card still shows (design 9.4: the
 * coins may be on a format the wallet does not track), without "Look in this wallet".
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

/**
 * A write that must land once: owed from [owe] until one [attemptIfOwed] sees [write] answer true.
 * A write that answers false or throws stays owed and is tried again by the next attempt. Nothing
 * is written while nothing is owed. Attempts are serialised, so two callers never write at once.
 */
class OwedWrite(private val write: () -> Boolean) {
    @Volatile private var owed = false

    val isOwed: Boolean get() = owed

    fun owe() {
        owed = true
    }

    /** True when nothing is owed after this call. */
    @Synchronized
    fun attemptIfOwed(): Boolean {
        if (!owed) return true
        val landed = runCatching { write() }.getOrDefault(false)
        if (landed) owed = false
        return landed
    }
}

/**
 * The card's text: what each of its buttons does, and the server the check really asks
 * ([serverName], `LookupServer.of(DgbNodeClient.endpoint()).name`). [lookHere] is whether the card
 * offers "Look in this wallet" (the account trees are off); without it the text does not mention
 * it. [text] resolves a string.
 */
internal fun restoreNudgeBody(serverName: String, lookHere: Boolean, text: (Int, Array<out Any>) -> String): String {
    val check = text(R.string.restore_other_check, emptyArray())
    return if (lookHere) {
        text(R.string.restore_nudge_body, arrayOf(text(R.string.restore_nudge_look_here, emptyArray()), check, serverName))
    } else {
        text(R.string.restore_nudge_body_on, arrayOf(check, serverName))
    }
}
