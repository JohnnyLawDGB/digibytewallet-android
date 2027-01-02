package app.aroundtheblock.wallet.core.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

data class EncryptedData(val ciphertext: ByteArray, val iv: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedData) return false
        return ciphertext.contentEquals(other.ciphertext) && iv.contentEquals(other.iv)
    }

    override fun hashCode(): Int {
        var result = ciphertext.contentHashCode()
        result = 31 * result + iv.contentHashCode()
        return result
    }
}

/**
 * @param alias Keystore alias of the seed-wrapping key. Production always uses [KEY_ALIAS];
 *   instrumented tests pass their own so their create/delete cycles can never touch the key that
 *   wraps a real wallet on the test device (`KeyStoreManagerTest` used to delete `dgb_wallet_master`
 *   in `@Before`, which bricks any wallet already on that device).
 */
class KeyStoreManager(
    private val context: Context? = null,
    private val alias: String = KEY_ALIAS,
) {
    companion object {
        private const val TAG = "KeyStoreManager"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "dgb_wallet_master"
        private const val GCM_TAG_LENGTH = 128
        /** Suffix of the AUTH-BOUND seed key's alias (docs/specs/keystore-auth-binding.md). */
        const val AUTH_ALIAS_SUFFIX = "_v2"
    }

    private val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    fun createKey() {
        if (keyStore.containsAlias(alias)) return

        // No setUserAuthenticationRequired — the key must be usable at any
        // point during app lifecycle without requiring a recent device unlock.
        // Android Keystore auth binding (10-second window) has caused crashes
        // on API 28 (UserNotAuthenticatedException), API 33 (no lock screen),
        // and API 35 (auth state inconsistency). The app enforces its own
        // PIN lock for access control. The seed is still AES-256-GCM encrypted
        // with a hardware-backed key — just not bound to device unlock timing.
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            .apply { init(spec) }
            .generateKey()
        logHardwareBacking(key)
    }

    // THREAT_MODEL asserts the seed key is hardware-backed; until now nothing checked. A device
    // whose Keystore silently fell back to software gets the same code path, so the only way to
    // know is to ask the key. Diagnostic only: the probe must never block wallet creation.
    private fun logHardwareBacking(key: SecretKey) {
        runCatching {
            val info = SecretKeyFactory.getInstance(key.algorithm, KEYSTORE_PROVIDER)
                .getKeySpec(key, KeyInfo::class.java) as KeyInfo
            val level = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                " securityLevel=${info.securityLevel}"
            } else ""
            Log.i(TAG, "master key created: isInsideSecureHardware=${info.isInsideSecureHardware}$level")
        }.onFailure { e ->
            Log.w(TAG, "master key created: hardware-backing probe failed (${e::class.java.simpleName})")
        }
    }

    fun encrypt(data: ByteArray): EncryptedData {
        val key = keyStore.getKey(alias, null)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(data)
        return EncryptedData(ciphertext, cipher.iv)
    }

    fun decrypt(encryptedData: EncryptedData): ByteArray {
        val key = keyStore.getKey(alias, null)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(GCM_TAG_LENGTH, encryptedData.iv)
        cipher.init(Cipher.DECRYPT_MODE, key, spec)
        return cipher.doFinal(encryptedData.ciphertext)
    }

    fun deleteKey() {
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
        if (keyStore.containsAlias(authAlias)) {
            keyStore.deleteEntry(authAlias)
        }
    }

    // ── Auth-bound seed key (docs/specs/keystore-auth-binding.md) ──────────────
    //
    // A SECOND alias, bound to a recent device unlock, that the seed blob migrates
    // onto (WalletManager.migrateSeedKeyIfNeeded). The legacy unbound key above
    // remains only until migration completes. The database password has a key of
    // its own (dgb_db_passphrase, DatabaseKeyProvisioner), never bound — the
    // database opens in the background. Records written before that key existed
    // were wrapped under the legacy key above; each is moved onto its own key, read
    // back and verified, before the migration may delete the legacy key.

    private val authAlias: String get() = alias + AUTH_ALIAS_SUFFIX

    /** The system says the phone has no screen lock. Unlike ![isDeviceSecure], false when it could not be asked. */
    fun deviceLockIsOff(): Boolean = try {
        (context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceSecure == false
    } catch (e: Exception) {
        false
    }

    /** True when the device has a secure lock screen — binding is only possible then;
     *  keygen with auth required on an unsecured device throws (the API 33 crash). */
    fun isDeviceSecure(): Boolean = try {
        (context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)
            ?.isDeviceSecure == true
    } catch (e: Exception) {
        false
    }

    fun hasAuthBoundKey(): Boolean = try {
        keyStore.containsAlias(authAlias)
    } catch (e: Exception) {
        false
    }

    /** KS-BIND: whether a key is stored under the auth-bound alias; null when the Keystore could not
     *  be asked (unlike [hasAuthBoundKey], a hiccup is not reported as "absent"). */
    fun authBoundKeyExists(): Boolean? = try {
        keyStore.containsAlias(authAlias)
    } catch (e: Exception) {
        null
    }

    /**
     * Create the auth-bound key per [seedKeyBindingFor]. Returns true when the key
     * exists (created now or before). NEVER throws — a device where binding cannot
     * work keeps the legacy behavior (returns false), it does not crash onboarding.
     *
     * Synchronized: the check and the generation are one step, so two callers on one manager never
     * both find the alias absent and generate twice (the second would replace the first key).
     */
    @Synchronized
    fun createAuthBoundKey(): Boolean {
        when (boundKeyStep(authBoundKeyExists())) {
            BoundKeyStep.USE -> return true
            BoundKeyStep.LEAVE -> return false
            BoundKeyStep.MAKE -> Unit
        }
        val binding = seedKeyBindingFor(Build.VERSION.SDK_INT, isDeviceSecure())
        if (binding == SeedKeyBinding.NONE) {
            // Silent zeros hide broken detectors: say WHY binding is off, once per attempt.
            Log.i(TAG, "auth binding unavailable (no device lock screen) — legacy key retained")
            return false
        }
        return try {
            val builder = KeyGenParameterSpec.Builder(
                authAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
            if (binding == SeedKeyBinding.TIMEOUT_PARAMS && Build.VERSION.SDK_INT >= 30) {
                builder.setUserAuthenticationParameters(
                    SEED_KEY_AUTH_WINDOW_SECS,
                    KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setUserAuthenticationValidityDurationSeconds(SEED_KEY_AUTH_WINDOW_SECS)
            }
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                .apply { init(builder.build()) }
                .generateKey()
            logHardwareBacking(key)
            val windowSecs = SEED_KEY_AUTH_WINDOW_SECS
            Log.i(TAG, "auth-bound wallet key created (binding=$binding, window=${windowSecs}s)")
            true
        } catch (e: Exception) {
            // The whole point of the probe-and-fallback design: any keygen failure
            // (vendor quirks included) degrades to the legacy key, never a crash.
            Log.w(TAG, "auth-bound keygen failed (${e::class.java.simpleName}) — staying on legacy key")
            false
        }
    }

    /** @throws KeystoreUserAuthRequiredException when the auth window has lapsed
     *  @throws KeystoreKeyInvalidatedException when the device lock was removed */
    fun encryptAuthBound(data: ByteArray): EncryptedData = mapAuthErrors {
        val key = keyStore.getKey(authAlias, null)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        EncryptedData(cipher.doFinal(data), cipher.iv)
    }

    /** @throws KeystoreUserAuthRequiredException / [KeystoreKeyInvalidatedException] — see [encryptAuthBound] */
    fun decryptAuthBound(encryptedData: EncryptedData): ByteArray = mapAuthErrors {
        val key = keyStore.getKey(authAlias, null)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(GCM_TAG_LENGTH, encryptedData.iv)
        cipher.init(Cipher.DECRYPT_MODE, key, spec)
        cipher.doFinal(encryptedData.ciphertext)
    }

    /** Delete ONLY the legacy unbound key — the last step of a verified migration. */
    fun deleteLegacyKey() {
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    // KS-BIND: the whole cause chain is read, not only the top-level exception (see keystoreAuthFailureOf).
    private inline fun <T> mapAuthErrors(block: () -> T): T = mapKeystoreAuthErrors(block)

    fun isKeyValid(): Boolean {
        return try {
            keyStore.containsAlias(alias) && keyStore.getKey(alias, null) != null
        } catch (e: Exception) {
            false // Key invalidated (e.g., new biometric enrolled)
        }
    }
}

/**
 * The Keystore operations a wrapped secret needs, by alias. A seam: the database password's
 * record ([app.aroundtheblock.wallet.core.db.DatabaseKeyProvisioner]) is moved between keys, read
 * back and verified through this interface, so the order of those steps — and what a failure at
 * each one leaves behind — can be shown on a plain JVM against a fake. [AndroidKeyVault] in
 * production.
 *
 * Every method throws when the Keystore cannot be asked. [contains] answering false is a positive
 * statement that no key has that alias; [encrypt] and [decrypt] throw [KeyVaultKeyAbsentException]
 * when they find no key under the alias.
 */
interface KeyVault {
    fun contains(alias: String): Boolean

    /** Makes an AES-256-GCM key under [alias] that needs no user authentication; nothing if one exists. */
    fun createUnboundKey(alias: String)

    fun encrypt(alias: String, data: ByteArray): EncryptedData

    fun decrypt(alias: String, data: EncryptedData): ByteArray

    /** Removes the key under [alias], if there is one. */
    fun delete(alias: String)
}

/** No key is stored under [alias]. Names the alias only; an alias is not a secret. */
class KeyVaultKeyAbsentException(alias: String) : java.security.GeneralSecurityException("no key under $alias")

/** [KeyVault] over the Android Keystore. Each call asks the Keystore afresh. */
object AndroidKeyVault : KeyVault {
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(alias: String): SecretKey =
        keyStore().getKey(alias, null) as? SecretKey ?: throw KeyVaultKeyAbsentException(alias)

    override fun contains(alias: String): Boolean = keyStore().containsAlias(alias)

    override fun createUnboundKey(alias: String) {
        if (contains(alias)) return
        // No setUserAuthenticationRequired: the database opens in the background, before any unlock.
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    override fun encrypt(alias: String, data: ByteArray): EncryptedData {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        return EncryptedData(cipher.doFinal(data), cipher.iv)
    }

    override fun decrypt(alias: String, data: EncryptedData): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(GCM_TAG_BITS, data.iv))
        return cipher.doFinal(data.ciphertext)
    }

    override fun delete(alias: String) {
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }
}

internal enum class BoundKeyStep { USE, MAKE, LEAVE }

/**
 * What to do about the auth-bound key, by whether one exists (null: the Keystore could not be asked). "Could
 * not be asked" is not "absent": generating then would replace a key a stored record is sealed under.
 */
internal fun boundKeyStep(exists: Boolean?): BoundKeyStep = when (exists) {
    true -> BoundKeyStep.USE
    false -> BoundKeyStep.MAKE
    null -> BoundKeyStep.LEAVE
}
