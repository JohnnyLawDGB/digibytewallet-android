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
