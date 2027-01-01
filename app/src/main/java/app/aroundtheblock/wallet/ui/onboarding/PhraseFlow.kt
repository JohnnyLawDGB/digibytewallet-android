package app.aroundtheblock.wallet.ui.onboarding

import androidx.annotation.StringRes
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.ui.navigation.WalletToOpen
import app.aroundtheblock.wallet.ui.navigation.pinSetupRoute
import app.aroundtheblock.wallet.ui.navigation.pinThenOpenRoute

/** What the phrase screen does with the answer to a phrase. */
sealed interface PhraseStep {
    /** On to [route], with the phrase screen gone behind it. */
    data class Go(val route: String) : PhraseStep

    /** Back to the unlock screen; [accepted]: it says the phrase was accepted. */
    data class BackToUnlock(val accepted: Boolean) : PhraseStep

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
    is LostPinOutcome.Repaired -> PhraseStep.BackToUnlock(accepted = true)
    // The unlock screen runs the wipe that is owed now, as after the last wrong PIN.
    LostPinOutcome.WipeOwed -> PhraseStep.BackToUnlock(accepted = false)
    is LostPinOutcome.WrongPhrase -> PhraseStep.Say(R.string.lost_pin_mismatch, outcome.lockedUntil)
    is LostPinOutcome.PassphraseDiffers -> PhraseStep.Say(R.string.phrase_passphrase_differs, outcome.lockedUntil)
    is LostPinOutcome.LockedOut -> PhraseStep.Say(null, outcome.until)
    LostPinOutcome.TestnetPhrase -> PhraseStep.Say(R.string.phrase_is_testnet)
    LostPinOutcome.Mismatch -> PhraseStep.Say(R.string.lost_pin_mismatch)
    LostPinOutcome.Unreadable -> PhraseStep.Say(R.string.lost_pin_unreadable)
    LostPinOutcome.ActiveUnreadable -> PhraseStep.Say(R.string.lost_pin_active_unreadable)
    // NotNeeded: a PIN was set meanwhile, or no record is left: the start decides again.
    LostPinOutcome.Unchecked, LostPinOutcome.NotNeeded -> PhraseStep.Say(R.string.lost_pin_unchecked)
    LostPinOutcome.KeyLost -> PhraseStep.KeyLost
    is LostPinOutcome.SwitchTo -> PhraseStep.Wait
}

/** What the screen says a phrase is asked for. */
@StringRes
fun phraseBody(asks: PhraseAsk): Int = when (asks) {
    PhraseAsk.LOST_PIN -> R.string.lost_pin_body
    PhraseAsk.FORGOT_PIN -> R.string.forgot_pin_body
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
