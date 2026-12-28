package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.security.EncryptedData
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * KS-LOCK-WARN. [WalletManager.bindSeedKeyNowIfPending], called when the user comes back from
 * Android's screen-lock settings. Invariants: it never throws; it decrypts nothing on a phone with no
 * lock; a lapsed auth window leaves the record exactly as it was (false); on success the seed is under
 * the auth-bound key only (true) and still reads back. Pure JVM over [LegacyInstall].
 */
class BindSeedKeyNowTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun silenceLog() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun restoreLog() = unmockkStatic(Log::class)

    private fun install(deviceSecure: Boolean = true) = LegacyInstall({ tmp.newFolder() }, deviceSecure = deviceSecure)

    private fun decrypts(install: LegacyInstall) = install.vault.events.filter { it.startsWith("decrypt:") }

    private fun boundSeed(install: LegacyInstall): ByteArray {
        val held = install.seedStore.durable
        return install.vault.decrypt(BOUND_ALIAS, EncryptedData(unhex(held["encrypted_seed_v2"] as String), unhex(held["encrypted_seed_iv_v2"] as String)))
    }

    @Test fun `no record - false, and no key is touched`() {
        val install = install()
        install.seedStore.edit().clear().commit()
        install.vault.events.clear()

        assertFalse(install.walletManager().bindSeedKeyNowIfPending())
        assertEquals("a wallet with no record touched the Keystore", emptyList<String>(), decrypts(install))
        assertFalse("a wallet with no record made a bound key", BOUND_ALIAS in install.vault.keys)
    }

    @Test fun `already bound - true, and nothing is decrypted again`() {
        val install = install()
        install.migrateSeed()
        assertTrue("precondition: the seed moved", install.seedStore.contains("encrypted_seed_v2"))
        install.vault.events.clear()
        val before = LinkedHashMap(install.seedStore.durable)

        assertTrue(install.walletManager().bindSeedKeyNowIfPending())
        assertEquals("an already-bound wallet decrypted its seed again", emptyList<String>(), decrypts(install))
        assertEquals("an already-bound record was rewritten", before, install.seedStore.durable)
    }

    @Test fun `no screen lock - false, and the seed is never decrypted`() {
        val install = install(deviceSecure = false)
        val before = LinkedHashMap(install.seedStore.durable)

        assertFalse(install.walletManager().bindSeedKeyNowIfPending())
        assertEquals("the seed was decrypted on a phone with no screen lock", emptyList<String>(), decrypts(install))
        assertEquals("the record changed on a phone with no screen lock", before, install.seedStore.durable)
        assertTrue("the legacy key went on a phone with no screen lock", LEGACY_ALIAS in install.vault.keys)
    }

    @Test fun `window lapsed - false, the record is unchanged and the legacy key stays`() {
        val install = install()
        install.vault.failure = { op, alias, _ ->
            if (op == "encrypt" && alias == BOUND_ALIAS) KeystoreUserAuthRequiredException(RuntimeException("no recent unlock")) else null
        }
        val before = LinkedHashMap(install.seedStore.durable)

        assertFalse(install.walletManager().bindSeedKeyNowIfPending())
        assertEquals("a lapsed window changed the record", before, install.seedStore.durable)
        assertTrue("a lapsed window lost the legacy key", LEGACY_ALIAS in install.vault.keys)
        install.vault.failure = { _, _, _ -> null }
        assertArrayEquals("after a lapsed window the seed no longer reads back", LEGACY_INSTALL_MNEMONIC,
            install.walletManager().decryptStoredMnemonic())
    }

    @Test fun `a Keystore that throws anything - false, never an exception`() {
        val ksm = mockk<app.aroundtheblock.wallet.core.security.KeyStoreManager>(relaxed = true)
        every { ksm.isDeviceSecure() } throws IllegalStateException("keyguard gone")
        val throwing = LegacyInstall({ tmp.newFolder() }, ksm = { ksm })
        assertFalse(throwing.walletManager().bindSeedKeyNowIfPending())
        assertTrue("precondition: the record is still there", throwing.seedStore.contains("encrypted_seed"))
    }

    @Test fun `success - true, the seed is under the bound key only and reads back`() {
        val install = install()

        assertTrue(install.walletManager().bindSeedKeyNowIfPending())
        val held = install.seedStore.durable
        assertFalse("the legacy seed envelope stayed after a bind", held.containsKey("encrypted_seed"))
        assertFalse("the legacy key stayed after a bind", LEGACY_ALIAS in install.vault.keys)
        assertArrayEquals("the bound seed does not read back", LEGACY_INSTALL_MNEMONIC, boundSeed(install))
    }

    private fun unhex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
