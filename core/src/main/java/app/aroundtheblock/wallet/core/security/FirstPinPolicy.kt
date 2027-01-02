package app.aroundtheblock.wallet.core.security

/**
 * What a fingerprint may do after the update from 4.1.6 until the PIN is first entered
 * ([PinManager.awaitingFirstPin]): the owner's answers of 2027-01-01, each one constant. All of it ends with
 * the first right PIN. Spec: docs/specs/pin-layer-seed-encryption.md, decisions 9 and 11.
 */
object FirstPinPolicy {
    /** A fingerprint that opens the wallet clears the wrong-entry counts, as 4.1.6 did. */
    const val FINGERPRINT_CLEARS_COUNT = true

    /** To someone who no longer knows the PIN, the prompt names a new wallet and "Forgot PIN?" instead of sending the funds. */
    const val OFFER_NEW_WALLET = true

    /**
     * Adding a wallet takes a fingerprint as well as the PIN. False closes the way from a fingerprint to a new
     * PIN (add a wallet, "Forgot PIN?" with its phrase): adding then takes the PIN alone, and
     * [OFFER_NEW_WALLET], which names that way, offers nothing.
     */
    const val ADD_WALLET_BY_FINGERPRINT = true
}
