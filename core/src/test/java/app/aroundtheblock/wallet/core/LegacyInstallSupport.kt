package app.aroundtheblock.wallet.core

import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.db.DatabaseKeyProvisioner
import app.aroundtheblock.wallet.core.db.DatabaseKeyState
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import io.mockk.mockk
import org.junit.Assert.assertNotNull
import java.io.File

internal val LEGACY_INSTALL_MNEMONIC: ByteArray =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        .toByteArray(Charsets.UTF_8)
internal val LEGACY_INSTALL_DB_PASSWORD: ByteArray = ByteArray(32) { (it * 7 + 3).toByte() }

/**
 * An install from before the seed-key migration: seed and database password both under the legacy
 * key, in a [FakeVault] (real AES-GCM). Shared by DatabaseKeyMigrationTest, BindSeedKeyNowTest and
 * SeedKeyMigrationConcurrencyTest.
 *
 * [deviceSecure] false is a phone with no screen lock (no auth-bound key can be made). [ksm] replaces
 * the [KeyStoreManager] over [vault]; [seedView] wraps the seed record as the wallet manager sees it.
 */
internal class LegacyInstall(
    private val newFolder: () -> File,
    passphrase: ByteArray? = null,
    deviceSecure: Boolean = true,
    ksm: ((FakeVault) -> KeyStoreManager)? = null,
    private val seedView: ((InMemoryPrefs) -> SharedPreferences)? = null,
) {
    val vault = FakeVault()
    val prefs = InMemoryPrefsFactory()
    val seedStore = prefs.prefsFor("dgb_wallet_seed")
    val dbRecords = prefs.prefsFor(DatabaseKeyProvisioner.RECORDS)
    val provisioner = DatabaseKeyProvisioner(dbRecords, vault)
    val ksm: KeyStoreManager = ksm?.invoke(vault) ?: keyStoreManagerOver(vault, authBound = deviceSecure)
    val dbRecordCiphertext: ByteArray
    val passCiphertext: ByteArray?

    init {
        vault.createUnboundKey(LEGACY_ALIAS)
        val seed = vault.encrypt(LEGACY_ALIAS, LEGACY_INSTALL_MNEMONIC)
        seedStore.seed("encrypted_seed", hex(seed.ciphertext))
        seedStore.seed("encrypted_seed_iv", hex(seed.iv))
        seedStore.seed("wallet_creation_time", 1_767_225_600L)
        passCiphertext = passphrase?.let { p ->
            val enc = vault.encrypt(LEGACY_ALIAS, p)
            seedStore.seed("encrypted_pass", hex(enc.ciphertext))
            seedStore.seed("encrypted_pass_iv", hex(enc.iv))
            enc.ciphertext
        }
        val wrapped = vault.encrypt(LEGACY_ALIAS, LEGACY_INSTALL_DB_PASSWORD)
        dbRecordCiphertext = wrapped.ciphertext
        dbRecords.seed("encrypted_key", "${hex(wrapped.ciphertext)}:${hex(wrapped.iv)}")
        vault.events.clear()
    }

    /** A wallet manager over this install. [keyStoreManager]: its own Keystore manager, as production
     *  builds a fresh one per WalletManager (AppModule's WalletManagerFactory); [ksm] by default. */
    fun walletManager(keyStoreManager: KeyStoreManager = ksm) = WalletManager(
        context = keyTestContext(prefs, newFolder(), seedView?.invoke(seedStore)),
        keyStoreManager = keyStoreManager,
        utxoManager = mockk(relaxed = true),
        dataEraser = mockk(relaxed = true),
        quiesceNative = { },
        releaseDatabaseKey = { provisioner.releaseLegacyWrap() },
    )

    /** The seed's key migration runs on the legacy decrypt path, as at an unlock. */
    fun migrateSeed() {
        val decrypted = walletManager().decryptStoredMnemonic()
        assertNotNull("precondition: the stored seed decrypts", decrypted)
    }

    /** What the next process reads: the record on disk, through a fresh provisioner. */
    fun databasePasswordOnNextStart(): DatabaseKeyState =
        DatabaseKeyProvisioner(reopened(dbRecords), vault).resolve()
}
