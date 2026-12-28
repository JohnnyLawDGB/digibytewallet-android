package app.aroundtheblock.wallet.core.security

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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
 *   opened with the PIN ([biometricMayUnlock], owner, 2026-12-28).
 *
 * Nothing in this file touches Android, storage or the unlock path. It is the format and the
 * decision rule only; the wiring is a later change (owner decisions in the spec).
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

    sealed interface Rewrap {
        /** The same data key under [newPin]: store THIS in place of the old blob, in one write. */
        class Done(val blob: ByteArray) : Rewrap
        data class Refused(val why: Unwrap) : Rewrap

        /** The new PIN fails [pinMeetsRule]: nothing was unwrapped, the old blob stands. */
        data object NewPinTooShort : Rewrap
    }

    /**
     * PIN change: the same DK, wrapped under the new PIN. Needs the old PIN (the DK is not kept
     * anywhere else). No seed record changes. Never throws for a wrong or unreadable old blob; a KDF
     * that cannot run for the new PIN is [Rewrap.Refused] with [Unwrap.KdfUnavailable]. A new PIN
     * under [PIN_MIN_DIGITS] digits is [Rewrap.NewPinTooShort], checked first.
     */
    fun rewrapDataKey(blob: ByteArray, oldPin: ByteArray, newPin: ByteArray, kdf: Argon2idHash, random: SecureRandom = SecureRandom()): Rewrap {
        if (!pinMeetsRule(newPin)) return Rewrap.NewPinTooShort
        val opened = unwrapDataKey(blob, oldPin, kdf)
        if (opened !is Unwrap.Opened) return Rewrap.Refused(opened)
        return try {
            Rewrap.Done(wrapDataKey(opened.dataKey, newPin, kdf, random))
        } catch (t: Throwable) {
            Rewrap.Refused(Unwrap.KdfUnavailable)
        } finally {
            opened.dataKey.fill(0)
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
        val out = kdf.hash(pin, salt)
        if (out.size != 32) {
            out.fill(0)
            throw GeneralSecurityException("KDF returned ${out.size} bytes, expected 32")
        }
        return out
    }
}

/**
 * PIN-LAYER: what to do with one wallet record at an unlock, given what is in hand. Pure; the
 * whole migration and fallback policy is this table (docs/specs/pin-layer-seed-encryption.md).
 */
internal enum class PinLayerStep {
    /** Layered record, PIN in hand, DK blob stored: unwrap the DK with the PIN, open the record. */
    OPEN_WITH_PIN,

    /** Layered record but no PIN in hand (a biometric or other PIN-less unlock): ask for the PIN. */
    NEEDS_PIN,

    /** Layered record and no DK blob anywhere (the PIN store was lost): only the phrase recovers it. */
    RESTORE_FROM_PHRASE,

    /** Plain record, PIN in hand, DK blob stored: wrap the record with that DK (verify, then replace). */
    WRAP_WITH_STORED_DK,

    /**
     * Plain record, PIN in hand, no DK blob yet: make a DK, store its blob in the PIN store FIRST,
     * then wrap the record. A stop between the two leaves a DK that wraps nothing: harmless.
     */
    CREATE_DK_THEN_WRAP,

    /** Plain record, no PIN in hand: open it exactly as today; it moves at the next PIN unlock. */
    OPEN_AS_TODAY,

    /**
     * Plain record, PIN in hand but shorter than [PinSeedLayer.PIN_MIN_DIGITS]: open it exactly as
     * today and ask for a new PIN of 6 or more digits. The record is layered at that PIN change, never
     * under the short PIN. Every PIN screen has taken exactly 6 digits since onboarding was written,
     * so no wallet made by this app should reach this row; it is here so none is ever locked out.
     */
    ASK_FOR_LONGER_PIN,
}

/**
 * [pinMeetsRule] matters only for a plain record with a PIN in hand. A layered record was wrapped
 * under a PIN that met the rule, so a short PIN there is simply a wrong PIN ([OPEN_WITH_PIN] reports it).
 */
internal fun pinLayerStepFor(recordLayered: Boolean, dkBlobStored: Boolean, pinInHand: Boolean, pinMeetsRule: Boolean): PinLayerStep = when {
    recordLayered && !dkBlobStored -> PinLayerStep.RESTORE_FROM_PHRASE
    recordLayered && !pinInHand -> PinLayerStep.NEEDS_PIN
    recordLayered -> PinLayerStep.OPEN_WITH_PIN
    !pinInHand -> PinLayerStep.OPEN_AS_TODAY
    !pinMeetsRule -> PinLayerStep.ASK_FOR_LONGER_PIN
    dkBlobStored -> PinLayerStep.WRAP_WITH_STORED_DK
    else -> PinLayerStep.CREATE_DK_THEN_WRAP
}

/**
 * PIN-LAYER: may a fingerprint (or any PIN-less credential) unlock now? Owner, 2026-12-28: "PIN once
 * after a restart, then fingerprint".
 *
 * - [seedLoadedInProcess] (`WalletManager.isWalletReady()`): this process already opened the seed,
 *   with the PIN. A fingerprint then only lifts the screen lock over a seed already in memory
 *   (`unlockFromUi()`), as it does today. It reads nothing at rest, so it adds no way around the layer.
 * - Not loaded (a restart, including Android ending the app in the background): a layered record needs
 *   the PIN, because nothing stored opens it without one. No PIN-derived key is kept on disk or in a
 *   biometric-bound Keystore key for this, on purpose: that would be a second way in that skips the PIN.
 * - A plain record (layer not applied yet) keeps today's behaviour, so this changes nothing while the
 *   layer is switched off.
 */
internal fun biometricMayUnlock(seedLoadedInProcess: Boolean, recordLayered: Boolean): Boolean =
    seedLoadedInProcess || !recordLayered
