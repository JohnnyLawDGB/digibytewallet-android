package app.aroundtheblock.wallet.core.recovery

/**
 * Supplies the wallet's **recovery secret** as a zeroable [ByteArray]: its 64-byte BIP39 seed and, when the
 * wallet has no passphrase, the 32-byte key Komodo Wallet makes from the same phrase
 * (`NativeBridge.recoverySecretFromPhrase`). Or
 * `null` if no wallet seed is available (e.g. no wallet on disk, or decrypt
 * failed).
 *
 * CRITICAL-3 contract: the returned array is owned by the caller, who MUST
 * `fill(0)` it in a `finally` once it has been consumed. Implementations are
 * responsible for converting the on-disk secret (a BIP39 *mnemonic* in this
 * wallet) into the secret and for zeroing any intermediate buffers they
 * allocate (e.g. the decrypted mnemonic bytes).
 *
 * This is the seam the recovery flow uses instead of reaching into the
 * encrypted seed store directly. It is implemented over the existing
 * seed-loading code (see `WalletManager.loadRecoverySecret`).
 */
fun interface SeedProvider {
    /** @return the recovery secret (96 or 64 bytes), or null if unavailable. Caller zeros it. */
    fun loadSeed(): ByteArray?
}
