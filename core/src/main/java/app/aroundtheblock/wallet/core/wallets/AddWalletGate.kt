package app.aroundtheblock.wallet.core.wallets

import app.aroundtheblock.wallet.core.security.FirstPinPolicy
import app.aroundtheblock.wallet.core.security.PinManager

/** What was entered, in this stay in the app, before a wallet may be added beside the others. */
enum class AddWalletProof { PIN, FINGERPRINT }

/**
 * Who may add a wallet to a phone that holds one. A wallet's phrase is proof enough for "Forgot PIN?", so
 * whoever could add a wallet of their own could replace the PIN: an open app is not enough.
 *
 * It takes the PIN. A fingerprint is no substitute, since the added wallet could then replace the PIN by
 * fingerprint. The one exception ([FirstPinPolicy.ADD_WALLET_BY_FINGERPRINT]) is the update from 4.1.6 until
 * the PIN is first entered ([PinManager.awaitingFirstPin]), where the fingerprint still opens and spends everything there is.
 *
 * [WalletProvisioner.add], the one writer of such a wallet, asks [admits] itself, whatever a screen asked.
 */
class AddWalletGate(
    private val pinManager: PinManager,
    private val byFingerprint: Boolean = FirstPinPolicy.ADD_WALLET_BY_FINGERPRINT,
) {
    fun takesFingerprint(): Boolean = byFingerprint && pinManager.awaitingFirstPin()

    /** What the credential just accepted is good for. The right PIN ends the exception, so while it lasts it was not the PIN. */
    fun proofNow(): AddWalletProof = if (pinManager.awaitingFirstPin()) AddWalletProof.FINGERPRINT else AddWalletProof.PIN

    /** Asked again at the write: a fingerprint accepted earlier is no longer enough once the PIN was entered. */
    fun admits(proof: AddWalletProof?): Boolean = when (proof) {
        AddWalletProof.PIN -> true
        AddWalletProof.FINGERPRINT -> takesFingerprint()
        null -> false
    }
}
