package app.aroundtheblock.wallet.core.wallets

/** What a seed record's stored fingerprints say about a typed phrase ([fingerprintVerdict]). */
enum class FingerprintVerdict { SAME, DIFFERENT, NONE_STORED }

/**
 * The one comparison of a typed phrase with a record's stored identity, shared by the add flow's
 * duplicate check ([WalletProvisioner]) and the lost-PIN phrase check
 * ([app.aroundtheblock.wallet.core.security.LostPinRecovery]).
 *
 * - v2 stored ([app.aroundtheblock.wallet.core.SeedFingerprint.v2] of the derived seed): it alone
 *   decides. A v2 that differs is DIFFERENT, never a reason to look further.
 * - v1 only (a record from before the passphrase work): the mnemonic hash decides, and only for a
 *   phrase typed with no passphrase ([typedV1] is null otherwise).
 * - neither: [FingerprintVerdict.NONE_STORED]; the caller decides (the add flow reads it as "not
 *   this wallet", the lost-PIN check compares with the sealed seed).
 */
fun fingerprintVerdict(storedV2: String?, storedV1: String?, typedV2: String, typedV1: String?): FingerprintVerdict = when {
    storedV2 != null -> if (storedV2 == typedV2) FingerprintVerdict.SAME else FingerprintVerdict.DIFFERENT
    storedV1 != null -> if (typedV1 != null && storedV1 == typedV1) FingerprintVerdict.SAME else FingerprintVerdict.DIFFERENT
    else -> FingerprintVerdict.NONE_STORED
}
