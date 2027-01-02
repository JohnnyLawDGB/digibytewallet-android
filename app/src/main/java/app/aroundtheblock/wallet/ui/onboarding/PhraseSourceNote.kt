package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties

/**
 * Whether [answer] shows the note about the coin search: exactly when the record a restore writes
 * for it watches other account trees, which cannot be undone. Read off the table the restore writes
 * from ([WalletIdentityProperties.forRestored]), so the note and the record cannot disagree. No
 * answer shows no note.
 */
internal fun showsCoinSearchNote(answer: PhraseSource?): Boolean =
    answer != null && WalletIdentityProperties.forRestored(answer).watchedAccounts.isNotEmpty()

/** Whether the screen says where a Komodo Wallet phrase's coins are found: for the answers such a user gives. */
internal fun showsKomodoNote(answer: PhraseSource?): Boolean =
    answer == PhraseSource.OTHER_WALLET || answer == PhraseSource.NOT_SURE

/**
 * Whether the question screen has nothing to ask about and must send the user back to phrase entry:
 * no phrase is held, and that is not because a write is running or has landed. A failed restore or
 * add wiped the phrase ([OnboardingUiState.Error]), or the ViewModel was made anew
 * ([OnboardingUiState.Idle]). Never while a phrase is held; never on [OnboardingUiState.Loading] or
 * [OnboardingUiState.WalletCreated], where the flow is on its way out by itself.
 */
internal fun questionNeedsPhraseEntry(phraseHeld: Boolean, uiState: OnboardingUiState): Boolean =
    !phraseHeld && uiState !is OnboardingUiState.Loading && uiState !is OnboardingUiState.WalletCreated
