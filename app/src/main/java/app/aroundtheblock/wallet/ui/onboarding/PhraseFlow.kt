package app.aroundtheblock.wallet.ui.onboarding

import androidx.annotation.StringRes
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.LostPinRecovery
import app.aroundtheblock.wallet.ui.navigation.WalletToOpen
import app.aroundtheblock.wallet.ui.navigation.pinSetupRoute
import app.aroundtheblock.wallet.ui.navigation.pinThenOpenRoute

/** What the phrase screen does with the answer to a phrase. */
sealed interface PhraseStep {
    /** On to [route], with the phrase screen gone behind it. */
    data class Go(val route: String) : PhraseStep

    /** Back to the unlock screen, which says the phrase was accepted. */
    data object BackToUnlock : PhraseStep

    /** Show [text] and keep the words; [lockedUntil] adds the countdown of the cooldown that runs. */
    data class Say(@StringRes val text: Int?, val lockedUntil: Long? = null) : PhraseStep

    /** The wallet key went with the device lock: the whole screen says so. */
    data object KeyLost : PhraseStep

    /** The app is restarting. */
    data object Wait : PhraseStep
}

fun phraseStep(outcome: LostPinOutcome): PhraseStep = when (outcome) {
    is LostPinOutcome.Opened -> PhraseStep.Go(pinSetupRoute(outcome.pinOnly))
    // The proven wallet is not the one in use, which stays closed: the PIN, then that wallet.
    is LostPinOutcome.OpenAfterPin -> PhraseStep.Go(pinThenOpenRoute(WalletToOpen(outcome.id, outcome.testnet)))
    is LostPinOutcome.Repaired -> PhraseStep.BackToUnlock
    is LostPinOutcome.WrongPhrase -> PhraseStep.Say(R.string.lost_pin_mismatch, outcome.lockedUntil)
    is LostPinOutcome.LockedOut -> PhraseStep.Say(null, outcome.until)
    LostPinOutcome.TestnetPhrase -> PhraseStep.Say(R.string.phrase_is_testnet)
    LostPinOutcome.Mismatch -> PhraseStep.Say(R.string.lost_pin_mismatch)
    LostPinOutcome.Unreadable -> PhraseStep.Say(R.string.lost_pin_unreadable)
    LostPinOutcome.ActiveUnreadable -> PhraseStep.Say(R.string.lost_pin_active_unreadable)
    // NotNeeded: a PIN was set meanwhile, or no record is left: the start decides again.
    LostPinOutcome.Unchecked, LostPinOutcome.NotNeeded -> PhraseStep.Say(R.string.lost_pin_unchecked)
    LostPinOutcome.KeyLost -> PhraseStep.KeyLost
    LostPinOutcome.KeyNotFound -> PhraseStep.Say(KeyGone.NOT_FOUND.text)
    is LostPinOutcome.SwitchTo -> PhraseStep.Wait
}

/**
 * What is said of a wallet whose key went with the phone's screen lock. The first two name the erase steps, so
 * they are only for a key that is proven gone; [NOT_FOUND] says try again and never speaks of erasing.
 */
enum class KeyGone(@StringRes val text: Int) {
    ONLY_WALLET(R.string.unlock_key_gone), OTHERS(R.string.unlock_key_gone_others), NOT_FOUND(R.string.unlock_key_not_found);

    companion object {
        /** [onlyWallet]: known to be the only one on the phone; a list that could not be read is not that. */
        fun of(proven: Boolean, onlyWallet: Boolean): KeyGone = when {
            !proven -> NOT_FOUND
            onlyWallet -> ONLY_WALLET
            else -> OTHERS
        }
    }
}

/** What the screen says a phrase is asked for. [beforeFirstPin]: [LostPinRecovery.beforeFirstPin]. */
@StringRes
fun phraseBody(asks: PhraseAsk, beforeFirstPin: Boolean): Int = when (asks) {
    PhraseAsk.LOST_PIN -> R.string.lost_pin_body
    PhraseAsk.FORGOT_PIN -> if (beforeFirstPin) R.string.forgot_pin_body_before_first_pin else R.string.forgot_pin_body
    PhraseAsk.REPAIR -> R.string.wallet_phrase_body
}

/**
 * After a PIN stored with no wallet opened ([WalletToOpen]: the one whose phrase was proven): where to go,
 * or null when the app restarts into it. Not made the active one, the unlock screen offers it beside the
 * closed wallet. With none to open, the selected network's own onboarding, which keeps the PIN.
 */
fun afterPinOnly(then: WalletToOpen?, open: (WalletToOpen) -> Boolean): String? = when {
    then == null -> onboardingRoute(OnboardingMode.FIRST_RUN)
    open(then) -> null
    else -> "unlock"
}
