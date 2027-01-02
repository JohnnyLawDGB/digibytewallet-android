package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.recovery.DigiDollarScan
import app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict
import app.aroundtheblock.wallet.core.recovery.RecoverableValue

/**
 * What Recover funds says when a scan found nothing to move. One pure rule, so the screen and its
 * test read the same thing.
 *
 * "No recoverable funds found" (with a green tick) is an ANSWER, and is said only when every
 * question was answered: every path reached and finished, and DigiDollar asked about every
 * address. A DigiDollar lookup that could not be made (DigiScope's 503, a timeout, a failed pin)
 * is "could not check", not zero (DS-FAIL-NOT-EMPTY): until this, the screen showed the amber
 * "DigiDollar could not be checked" card and, under it, the green "No recoverable funds found".
 */
internal enum class EmptyFindings {
    /** A passphrase was entered and a complete scan found nothing: likely a typo. */
    PASSPHRASE_TYPO,
    /** Some derivation paths could not be reached. */
    PATHS_UNCHECKED,
    /** The lookup server refused a path for its size: not checked, and not a network problem. */
    PATHS_TOO_LARGE,
    /** Coins were found and are not shown: a transaction of this session may be spending them. */
    COINS_LEFT_ALONE,
    /** A path stopped at the scan's cap while still in use. */
    PATHS_CAPPED,
    /** Every path answered, and DigiDollar could not be checked. */
    DIGIDOLLAR_UNCHECKED,
    /** Every question answered: nothing there. */
    NONE_FOUND;

    /** Not an answer: the screen says "Couldn't finish checking", never "none found". */
    val incomplete: Boolean get() = this == PATHS_UNCHECKED || this == PATHS_TOO_LARGE || this == COINS_LEFT_ALONE ||
        this == PATHS_CAPPED || this == DIGIDOLLAR_UNCHECKED

    companion object {
        fun of(
            partialFailurePaths: List<String>,
            cappedPaths: List<String>,
            verdict: PassphraseScanVerdict.Outcome?,
            digiDollar: DigiDollarScan.Result?,
            tooLargePaths: List<String> = emptyList(),
            leftAlone: Int = 0,
        ): EmptyFindings = when {
            leftAlone > 0 -> COINS_LEFT_ALONE
            tooLargePaths.isNotEmpty() -> PATHS_TOO_LARGE
            partialFailurePaths.isNotEmpty() -> PATHS_UNCHECKED
            cappedPaths.isNotEmpty() -> PATHS_CAPPED
            digiDollarUnanswered(digiDollar) -> DIGIDOLLAR_UNCHECKED
            // Only over a scan that answered everything: the typo hint is a "nothing anywhere".
            verdict == PassphraseScanVerdict.Outcome.NONE_ANYWHERE -> PASSPHRASE_TYPO
            else -> NONE_FOUND
        }
    }
}

/**
 * The DigiDollar result an entered phrase's findings carry. The scan gives null when the
 * DigiDollar lookup was not made at all (it threw, or no address could be derived), which is
 * "could not check" and is shown as such, never left out as if there were nothing to say. (The
 * own-wallet tab carries no DigiDollar result on purpose: those dollars are this wallet's own.)
 */
internal fun foreignDigiDollarShown(scanned: DigiDollarScan.Result?): DigiDollarScan.Result =
    scanned ?: DigiDollarScan.Result(cents = 0L, holdings = emptyList(), reachable = false, unlocatableCents = 0L)

/** Whether a scan's DigiDollar answer leaves the question open ([RecoverableValue.answered]). */
internal fun digiDollarUnanswered(digiDollar: DigiDollarScan.Result?): Boolean =
    !RecoverableValue.answered(0, digiDollar)

/** Whether an entered phrase's scan left a question open, for [PassphraseScanVerdict.of]. */
internal fun scanIncomplete(unreachable: List<String>, capped: List<String>, digiDollar: DigiDollarScan.Result?): Boolean =
    unreachable.isNotEmpty() || capped.isNotEmpty() || digiDollarUnanswered(foreignDigiDollarShown(digiDollar))
