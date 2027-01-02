package app.aroundtheblock.wallet.core.security

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The PIN's key could not be stretched now (no memory, or no native library): nothing was checked. */
internal class KdfUnavailableException(cause: Throwable) : GeneralSecurityException("the KDF did not run", cause)

/*
 * PIN-LAYER (docs/specs/pin-layer-seed-encryption.md). The app PIN becomes part of the seed's
 * encryption, not only a check in front of it: opening the seed needs BOTH the Keystore key (the
 * outer layer, as today) AND a key stretched from the PIN (this inner layer). Patching out the
 * app's PIN check then opens nothing.
 *
 * Key hierarchy, so a PIN change is ONE write and never touches a seed record:
 *
 *   PIN --Argon2id(salt)--> KEK --AES-256-GCM--> DK (random, 32 bytes)   [the DK blob, in the PIN store]
 *   DK  --AES-256-GCM-->    inner seed envelope                           [then sealed by the Keystore key]
 *
 * - The KDF is [Argon2idHash], the same Argon2id call the PIN store already uses through the Signal
 *   library (t=3, 64 MiB, p=4), with its own random salt. No crypto is written here beyond calling
 *   the JCA's AES-GCM.
 * - The layer takes a PIN of [PIN_MIN_DIGITS] or more digits only (owner, 2026-12-28). A 6 digit
 *   PIN is still brute-forceable offline by anyone who has both blobs AND can use the Keystore key
 *   that seals them: 10^6 guesses at Argon2id's cost. This layer is not a substitute for the
 *   Keystore layer, the auth binding or the PIN rate limit; it removes the "patch the gate" attack
 *   and makes every guess pay the memory-hard cost. Each digit past six multiplies the work by 10.
 * - After a restart the PIN is required; a fingerprint only unlocks a seed this process already
 *   opened with the PIN ([fingerprintMayUnlock], owner, 2026-12-28).
 *
 * Nothing in this file touches Android or storage. The key's life in the PIN store is [PinManager]'s,
 * the records' is `WalletManager`'s.
 */
internal object PinSeedLayer {


    const val DK_BYTES = 32

    /** The fewest digits the layer wraps under (owner, 2026-12-28: "6 or more digits"). */
    const val PIN_MIN_DIGITS = 6
    const val SALT_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8

    /** The DK blob's format byte. */
    const val DK_FORMAT: Byte = 1

    /**
     * The inner seed envelope starts with [INNER_MAGIC] then [INNER_FORMAT]. A stored mnemonic is
     * NFKD UTF-8 text, which never contains a NUL byte, so a decrypted record that starts with 0x00
     * can only be this envelope, never a plain mnemonic.
     */
    const val INNER_MAGIC: Byte = 0
    const val INNER_FORMAT: Byte = 1

    private val DK_AAD = "holdfast/pin-layer/dk/v1".toByteArray(Charsets.US_ASCII)
    private val SEED_AAD = "holdfast/pin-layer/seed/v1".toByteArray(Charsets.US_ASCII)

    /** DK blob size: format ‖ salt ‖ IV ‖ wrapped DK ‖ tag. */
    const val DK_BLOB_BYTES = 1 + SALT_BYTES + IV_BYTES + DK_BYTES + TAG_BYTES

    sealed interface Unwrap {
        /** The data key. **The caller owns it and must `fill(0)` it.** */
        class Opened(val dataKey: ByteArray) : Unwrap

        /** The PIN does not open the blob (the GCM tag did not verify). */
        data object WrongPin : Unwrap

        /** Not a DK blob this format knows. Never read as a wrong PIN. */
        data object Malformed : Unwrap

        /** The KDF could not run (library not loaded, memory refused): nothing was checked. */
        data object KdfUnavailable : Unwrap
    }

    /**
     * True when [pin] may wrap the data key: ASCII digits only, at least [PIN_MIN_DIGITS] of them.
     * Checked before any KDF run, so a refused PIN costs nothing and stores nothing.
     */
    fun pinMeetsRule(pin: ByteArray): Boolean =
        pin.size >= PIN_MIN_DIGITS && pin.all { it in '0'.code.toByte()..'9'.code.toByte() }

    fun newDataKey(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(DK_BYTES).also { random.nextBytes(it) }

    /**
     * Wraps [dataKey] under a key stretched from [pin] with a fresh salt. Throws when the KDF cannot
     * run (a caller must never store a blob it could not make), and throws [IllegalArgumentException]
     * for a PIN that fails [pinMeetsRule], before the KDF runs.
     */
    fun wrapDataKey(dataKey: ByteArray, pin: ByteArray, kdf: Argon2idHash, random: SecureRandom = SecureRandom()): ByteArray {
        require(dataKey.size == DK_BYTES) { "data key must be $DK_BYTES bytes" }
        require(pinMeetsRule(pin)) { "the PIN must be $PIN_MIN_DIGITS or more digits" }
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val kek = kek(pin, salt, kdf)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(DK_AAD)
            cipher.updateAAD(byteArrayOf(DK_FORMAT))
            val body = cipher.doFinal(dataKey)
            return byteArrayOf(DK_FORMAT) + salt + iv + body
        } finally {
            kek.fill(0)
        }
    }

    /** Opens a DK blob with [pin]. Never throws. */
    fun unwrapDataKey(blob: ByteArray, pin: ByteArray, kdf: Argon2idHash): Unwrap {
        if (blob.size != DK_BLOB_BYTES || blob[0] != DK_FORMAT) return Unwrap.Malformed
        val salt = blob.copyOfRange(1, 1 + SALT_BYTES)
        val kek = try {
            kek(pin, salt, kdf)
        } catch (t: Throwable) {
            return Unwrap.KdfUnavailable
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(TAG_BITS, blob, 1 + SALT_BYTES, IV_BYTES))
            cipher.updateAAD(DK_AAD)
            cipher.updateAAD(byteArrayOf(DK_FORMAT))
            val dk = cipher.doFinal(blob, 1 + SALT_BYTES + IV_BYTES, DK_BYTES + TAG_BYTES)
            if (dk.size != DK_BYTES) { dk.fill(0); Unwrap.Malformed } else Unwrap.Opened(dk)
        } catch (e: AEADBadTagException) {
            Unwrap.WrongPin
        } catch (e: GeneralSecurityException) {
            Unwrap.Malformed
        } finally {
            kek.fill(0)
        }
    }

    /**
     * The inner seed envelope: [plain] (the mnemonic, or a passphrase) under [dataKey]. [context]
     * binds it to one wallet record (its scope id), so an envelope copied from one wallet's record
     * into another's does not open there.
     */
    fun sealInner(plain: ByteArray, dataKey: ByteArray, context: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        require(dataKey.size == DK_BYTES) { "data key must be $DK_BYTES bytes" }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(seedAad(context))
        val body = cipher.doFinal(plain)
        return byteArrayOf(INNER_MAGIC, INNER_FORMAT) + iv + body
    }

    /**
     * Opens an inner envelope. **The caller owns the result and must `fill(0)` it.** Throws
     * [GeneralSecurityException] when it is not this format, or the key or context is wrong.
     */
    fun openInner(envelope: ByteArray, dataKey: ByteArray, context: ByteArray): ByteArray {
        if (!isInnerEnvelope(envelope) || envelope.size < 2 + IV_BYTES + TAG_BYTES) {
            throw GeneralSecurityException("not a PIN-layer envelope")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(TAG_BITS, envelope, 2, IV_BYTES))
        cipher.updateAAD(seedAad(context))
        return cipher.doFinal(envelope, 2 + IV_BYTES, envelope.size - 2 - IV_BYTES)
    }

    /** True when what the Keystore layer gave back is an inner envelope, not a plain mnemonic. */
    fun isInnerEnvelope(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == INNER_MAGIC && bytes[1] == INNER_FORMAT

    private fun seedAad(context: ByteArray): ByteArray = SEED_AAD + byteArrayOf(INNER_FORMAT) + context

    private fun kek(pin: ByteArray, salt: ByteArray, kdf: Argon2idHash): ByteArray {
        val out = try {
            kdf.hash(pin, salt)
        } catch (e: OutOfMemoryError) {
            throw KdfUnavailableException(e) // the 64 MiB were not there now: try again, never "wrong PIN"
        } catch (t: Throwable) {
            throw if (t is KdfUnavailableException) t else KdfUnavailableException(t)
        }
        if (out.size != 32) {
            out.fill(0)
            throw GeneralSecurityException("KDF returned ${out.size} bytes, expected 32")
        }
        return out
    }
}

/**
 * PIN-LAYER: may a fingerprint unlock now? Owner, 2026-12-28 ("PIN once after a restart, then
 * fingerprint"), 2026-12-31 (not during a wrong-PIN cooldown) and 2027-01-01 (as in 4.1.6 until the PIN is
 * first entered).
 *
 * [seedOpenInProcess] (`WalletManager.isWalletReady()`): a fingerprint lifts the screen lock over a seed
 * this process already opened. It opens one from disk only while [awaitingFirstPin]
 * ([PinManager.awaitingFirstPin]) AND the wallet's own record is still plain ([recordPlain]); never a
 * layered one. [allowedNow] is [PinManager.fingerprintAllowed]: turned on and no cooldown running.
 */
fun fingerprintMayUnlock(seedOpenInProcess: Boolean, allowedNow: Boolean, awaitingFirstPin: Boolean, recordPlain: Boolean): Boolean =
    allowedNow && (seedOpenInProcess || (awaitingFirstPin && recordPlain))
