package app.aroundtheblock.wallet.core.security

/**
 * What applies after the update from 4.1.6 until the PIN is first entered ([PinManager.awaitingFirstPin]),
 * where the owner has still to decide (asked 2027-01-01, third review). Both are off, in this one place.
 */
object FirstPinPolicy {
    /** A fingerprint that opens the wallet clears the wrong-entry counts, as 4.1.6 did. */
    const val FINGERPRINT_CLEARS_COUNT = false

    /** To someone who no longer knows the PIN, the prompt names a new wallet and "Forgot PIN?" instead of sending the funds. */
    const val OFFER_NEW_WALLET = false
}
