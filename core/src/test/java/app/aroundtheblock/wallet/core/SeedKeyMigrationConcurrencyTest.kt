package app.aroundtheblock.wallet.core

import android.content.SharedPreferences
import android.util.Log
import app.aroundtheblock.wallet.core.security.EncryptedData
import app.aroundtheblock.wallet.core.security.KeyStoreManager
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The seed's key migration, run by two threads at once (KS-LOCK-WARN's bind on return can meet an
 * unlock's or a signer's [WalletManager.decryptStoredMnemonic]). Invariant: exactly one migration
 * runs; the bound key is generated once; the seed on disk reads back under the key that exists; the
 * legacy envelope and key go only after a verified v2.
 *
 * The fake Keystore does what the real `createAuthBoundKey` would without a lock: it checks for the
 * alias, then generates, REPLACING any key under it. The test forces the losing interleaving:
 *  - both threads check before either generates;
 *  - "B" generates (replacing "A"'s key) only once "A" has verified its v2 under the first key;
 *  - "A"'s v2 commit lands only once "B"'s has.
 * Without the migration lock that leaves "A"'s v2 on disk under a key that no longer exists, with
 * the legacy key deleted: the seed is gone. With it, the second migration finds the finished state.
 * Every wait is bounded, so the locked run, where those meetings never happen, ends too.
 *
 * Each manager has its own [KeyStoreManager] (as in production), so nothing but the migration lock
 * can serialise them; and exactly one seal under the bound key is allowed, so a second migration that
 * does not re-check for the first's v2 inside the lock is caught too.
 */
class SeedKeyMigrationConcurrencyTest {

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

    private val wait = 1_500L
    private val bothChecked = CyclicBarrier(2)
    private val aVerified = CountDownLatch(1)
    private val bCommitted = CountDownLatch(1)
    /** One monitor for the fakes, which are not thread-safe. Never held while a thread waits below. */
    private val fakes = Any()
    private var generated = 0

    private fun named(n: String) = Thread.currentThread().name == n

    private fun racingKeystore(vault: FakeVault): KeyStoreManager {
        fun <T> v(block: () -> T): T = synchronized(fakes) { block() }
        val ksm = mockk<KeyStoreManager>()
        every { ksm.decrypt(any()) } answers { v { vault.decrypt(LEGACY_ALIAS, firstArg()) } }
        every { ksm.encrypt(any()) } answers { v { vault.encrypt(LEGACY_ALIAS, firstArg()) } }
        every { ksm.hasAuthBoundKey() } answers { v { BOUND_ALIAS in vault.keys } }
        every { ksm.authBoundKeyExists() } answers { v { BOUND_ALIAS in vault.keys } }
        every { ksm.isDeviceSecure() } returns true
        every { ksm.isKeyValid() } answers { v { LEGACY_ALIAS in vault.keys } }
        every { ksm.createAuthBoundKey() } answers {
            val existed = v { BOUND_ALIAS in vault.keys }
            runCatching { bothChecked.await(wait, TimeUnit.MILLISECONDS) }
            if (!existed) {
                if (named("B")) aVerified.await(wait, TimeUnit.MILLISECONDS)
                v {
                    vault.keys[BOUND_ALIAS] = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                    vault.events += "generate:$BOUND_ALIAS"
                    generated++
                }
            }
            true
        }
        every { ksm.encryptAuthBound(any()) } answers { v { vault.encrypt(BOUND_ALIAS, firstArg()) } }
        every { ksm.decryptAuthBound(any()) } answers {
            v { vault.decrypt(BOUND_ALIAS, firstArg()) }.also { if (named("A")) aVerified.countDown() }
        }
        every { ksm.deleteLegacyKey() } answers { v { vault.delete(LEGACY_ALIAS) } }
        return ksm
    }

    /** The seed record as the wallet manager sees it: thread-safe, and "A"'s v2 commit waits for "B"'s. */
    private fun orderedSeedStore(inner: InMemoryPrefs): SharedPreferences = object : SharedPreferences by inner {
        override fun contains(key: String?) = synchronized(fakes) { inner.contains(key) }
        override fun getString(key: String?, defValue: String?) = synchronized(fakes) { inner.getString(key, defValue) }
        override fun getLong(key: String?, defValue: Long) = synchronized(fakes) { inner.getLong(key, defValue) }
        override fun getInt(key: String?, defValue: Int) = synchronized(fakes) { inner.getInt(key, defValue) }
        override fun getBoolean(key: String?, defValue: Boolean) = synchronized(fakes) { inner.getBoolean(key, defValue) }
        override fun getAll(): MutableMap<String, *> = synchronized(fakes) { inner.all }
        override fun edit(): SharedPreferences.Editor {
            val editor = synchronized(fakes) { inner.edit() }
            val touched = LinkedHashSet<String>()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?) = apply { touched += key; editor.putString(key, value) }
                override fun putLong(key: String, value: Long) = apply { touched += key; editor.putLong(key, value) }
                override fun putInt(key: String, value: Int) = apply { touched += key; editor.putInt(key, value) }
                override fun putBoolean(key: String, value: Boolean) = apply { touched += key; editor.putBoolean(key, value) }
                override fun putStringSet(key: String, values: MutableSet<String>?) = apply { touched += key; editor.putStringSet(key, values) }
                override fun remove(key: String) = apply { touched += key; editor.remove(key) }
                override fun clear() = apply { editor.clear() }
                override fun commit(): Boolean {
                    val v2 = "encrypted_seed_v2" in touched
                    if (v2 && named("A")) bCommitted.await(wait, TimeUnit.MILLISECONDS)
                    return synchronized(fakes) { editor.commit() }.also { if (v2 && named("B")) bCommitted.countDown() }
                }
                override fun apply() { commit() }
            }
        }
    }

    @Test fun `two migrations at once - one bound key, the seed reads back, legacy removed only after a verified v2`() {
        val install = LegacyInstall({ synchronized(tmp) { tmp.newFolder() } }, ksm = ::racingKeystore, seedView = ::orderedSeedStore)
        // Each manager has its OWN Keystore manager over the one Keystore, as production builds them
        // (a fresh KeyStoreManager per WalletManager). One shared mock would serialise the race on
        // createAuthBoundKey's own @Synchronized monitor, and this test would see nothing.
        val managers = listOf(install.walletManager(racingKeystore(install.vault)), install.walletManager(racingKeystore(install.vault)))
        val start = CountDownLatch(1)
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = listOf("A", "B").mapIndexed { i, name ->
            Thread({
                try {
                    start.await()
                    managers[i].decryptStoredMnemonic()?.fill(0)
                } catch (t: Throwable) {
                    failures += t
                }
            }, name)
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(30_000) }
        assertTrue("a migration thread did not finish", threads.none { it.isAlive })
        assertEquals("a migration thread threw: $failures", emptyList<Throwable>(), failures)

        val held = install.seedStore.durable
        assertFalse("the legacy envelope stayed", held.containsKey("encrypted_seed"))
        assertFalse("the legacy key stayed", LEGACY_ALIAS in install.vault.keys)
        val stored = EncryptedData(unhex(held["encrypted_seed_v2"] as String), unhex(held["encrypted_seed_iv_v2"] as String))
        val back = runCatching { install.vault.decrypt(BOUND_ALIAS, stored) }
        assertTrue("the seed on disk no longer reads back under the bound key: it is lost (${back.exceptionOrNull()})", back.isSuccess)
        assertArrayEquals(LEGACY_INSTALL_MNEMONIC, back.getOrThrow())
        assertEquals("the auth-bound key was generated more than once", 1, generated)
        assertEquals("more than one migration sealed the seed (the second did not find the first's v2)",
            1, install.vault.events.count { it == "encrypt:$BOUND_ALIAS" })

        val events = install.vault.events.toList()
        val deletedAt = events.indexOf("delete:$LEGACY_ALIAS")
        val verifiedAt = events.subList(0, deletedAt.coerceAtLeast(0)).lastIndexOf("decrypt:$BOUND_ALIAS")
        assertTrue("the legacy key was deleted before a verified v2", deletedAt >= 0 && verifiedAt >= 0)
    }

    private fun unhex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
