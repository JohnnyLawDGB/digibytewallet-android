package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * The Digi-ID identity properties and the seed record's writers (COINOMI-DIGIID-APP A1):
 *
 *  - a restore writes the record and its properties in ONE commit, and a commit that does not land
 *    leaves neither;
 *  - a new record holds exactly what it was given (a create over stale keys writes the created row);
 *  - every rewrite of the same wallet's record (the NUL-passphrase rewrite, the seed-key migration)
 *    keeps all four keys, readable or not; opening the wallet writes none;
 *  - conflict C4: the toggle keeps `watched_accounts`, the families' adder keeps the Digi-ID keys,
 *    and a refused commit of either is put back without taking the other's keys with it.
 *
 * Pure JVM, on the harness of [SeedRecordWatchedAccountsTest].
 */
class SeedRecordIdentityFieldsTest {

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

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val passphrase = Bip39Passphrase.prepare("correct horse")!!
    private val coinomi = WalletIdentityProperties.forRestored(PhraseSource.COINOMI)
    private val identityKeys = WalletIdentityStore.KEYS + WatchedAccounts.KEY

    private inner class Harness {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val seedStore = RecordingPrefs(prefs.prefsFor("dgb_wallet_seed"))
        val root: File = tmp.newFolder()

        fun walletManager(
            store: android.content.SharedPreferences = seedStore,
            authBound: Boolean = true,
        ) = WalletManager(
            context = keyTestContext(prefs, root, store),
            keyStoreManager = keyStoreManagerOver(vault, authBound),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> true },
            recoverNative = { _, _, _, _ -> true },
            seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
            rescanNative = { },
            birthHeightNative = { 21_500_000L },
            checkpointTimeNative = { 1_400_000_000L + it },
            releaseDatabaseKey = { true },
            restoreNative = { _, _, _, _ -> true },
            stopSyncNative = { },
            peerCountNative = { 0 },
            loadTxNative = { 0 },
            sleep = { },
            storesLeft = { false },
        )

        val durable get() = seedStore.inner.durable
    }

    private fun Map<String, Any?>.identityValues() = filterKeys { it in identityKeys }

    // ── a new record ──────────────────────────────────────────────────────

    @Test fun `a restore as Coinomi writes the record and its properties in one commit`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, coinomi))

        val recordWrites = h.seedStore.writes.filter { w -> "encrypted_seed_v2" in w.keys || identityKeys.any { it in w.keys } }
        assertEquals("the record and its properties were not one write: ${recordWrites.map { it.keys }}", 1, recordWrites.size)
        val write = recordWrites.single()
        assertTrue("the write was unchecked", write.checked)
        assertTrue(write.keys.containsAll(listOf("encrypted_seed_v2", "digiid_site_key_root", "digiid_digiscope_identity", WatchedAccounts.KEY)))
        assertEquals("standard", h.durable["digiid_site_key_root"])
        assertEquals("site", h.durable["digiid_digiscope_identity"])
        assertFalse(h.durable.containsKey("digiid_previous_site_key_root"))
        assertEquals(WalletIdentityStore.Read.Known(coinomi), h.walletManager(reopened(h.seedStore.inner)).identityProperties())
    }

    @Test fun `each restore answer lands as its row`() {
        for (source in PhraseSource.entries) {
            val h = Harness()
            val row = WalletIdentityProperties.forRestored(source)
            assertTrue(source.name, h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, row))
            assertEquals(source.name, WalletIdentityStore.Read.Known(row), h.walletManager(reopened(h.seedStore.inner)).identityProperties())
        }
    }

    @Test fun `a commit that does not land leaves neither the record nor the properties`() {
        for (accounts in listOf(emptySet(), setOf(WatchedAccount.COINOMI_BIP44))) {
            val h = Harness()
            h.prefs.refuseWritesTo("dgb_wallet_seed")
            val wm = h.walletManager()

            assertFalse(wm.recoverWallet(phrase, 1_600_000_000L, null, coinomi.copy(watchedAccounts = accounts)))

            assertFalse(wm.hasSavedWallet())
            assertTrue("part of the record is on disk: ${h.durable.keys}", h.durable.isEmpty())
            assertEquals("the process reads properties the file never took",
                WalletIdentityStore.Read.Known(WalletIdentityProperties.UPGRADE_ROW), wm.identityProperties())
        }
    }

    @Test fun `a create over a file still holding another wallet's properties writes the created row`() {
        val h = Harness()
        h.seedStore.inner.apply {
            seed("digiid_site_key_root", "standard")
            seed("digiid_digiscope_identity", "site")
            seed("digiid_previous_site_key_root", "digibyte")
        }

        assertTrue(h.walletManager().createWallet(phrase))

        assertEquals("digibyte", h.durable["digiid_site_key_root"])
        assertEquals("shared", h.durable["digiid_digiscope_identity"])
        assertFalse("a stale saved root survived the create", h.durable.containsKey("digiid_previous_site_key_root"))
        assertEquals(WalletIdentityStore.Read.Known(WalletIdentityProperties.forCreated()), h.walletManager(reopened(h.seedStore.inner)).identityProperties())
    }

    @Test fun `a restore over a file holding an unreadable value holds exactly what it was given`() {
        val h = Harness()
        h.seedStore.inner.seed("digiid_site_key_root", "a_later_root")
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST)))
        assertEquals(WalletIdentityStore.Read.Known(WalletIdentityProperties.UPGRADE_ROW), h.walletManager(reopened(h.seedStore.inner)).identityProperties())
    }

    @Test fun `a record stored for a created wallet refuses another wallet's row and writes nothing`() {
        for (row in listOf(coinomi, WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET).copy(watchedAccounts = emptySet()))) {
            val h = Harness()
            assertFalse(h.walletManager().storeRecordOnly(phrase, null, 1_600_000_000L, WalletOrigin.CREATED, row))
            assertTrue("something was written: ${h.durable.keys}", h.durable.isEmpty())
        }
    }

    @Test fun `a record stored for a restored wallet carries its properties in its one commit`() {
        val h = Harness()
        assertTrue(h.walletManager().storeRecordOnly(phrase, null, 1_600_000_000L, WalletOrigin.RESTORED, coinomi))
        val recordWrites = h.seedStore.writes.filter { w -> "encrypted_seed_v2" in w.keys || identityKeys.any { it in w.keys } }
        assertEquals(1, recordWrites.size)
        assertEquals(WalletIdentityStore.Read.Known(coinomi), h.walletManager(reopened(h.seedStore.inner)).identityProperties())
    }

    // ── rewrites of the same wallet keep every property ───────────────────

    /** A Coinomi-restored record with sign-in turned off and on again (so a saved root is there too). */
    private fun Harness.coinomiRecordWithSavedRoot(pass: ByteArray? = passphrase, authBound: Boolean = true): Map<String, Any?> {
        assertTrue(walletManager(authBound = authBound).recoverWallet(phrase, 1_600_000_000L, pass, coinomi))
        assertTrue(walletManager(authBound = authBound).setCoinomiSignIn(false))
        assertTrue(walletManager(authBound = authBound).setCoinomiSignIn(true))
        val values = durable.identityValues()
        assertEquals("precondition: all four keys are there: $values", 4, values.size)
        return values
    }

    @Test fun `the NUL-passphrase rewrite keeps all four keys`() {
        val h = Harness()
        val before = h.coinomiRecordWithSavedRoot()
        val store = reopened(h.seedStore.inner)
        val enc = h.vault.encrypt(BOUND_ALIAS, "abc\u0000evil".toByteArray())
        store.edit().putString("encrypted_pass_v2", hex(enc.ciphertext)).putString("encrypted_pass_iv_v2", hex(enc.iv)).commit()

        assertTrue("precondition: the record was rewritten", h.walletManager(store).migrateLegacyNulPassphrase())

        assertEquals("the rewrite changed which key signs", before, store.durable.identityValues())
    }

    @Test fun `the NUL-passphrase rewrite keeps values it cannot read, too`() {
        val h = Harness()
        h.coinomiRecordWithSavedRoot()
        val store = reopened(h.seedStore.inner)
        val enc = h.vault.encrypt(BOUND_ALIAS, "abc\u0000evil".toByteArray())
        store.edit().putString("encrypted_pass_v2", hex(enc.ciphertext)).putString("encrypted_pass_iv_v2", hex(enc.iv)).commit()
        store.seed("digiid_site_key_root", "a_later_root")
        store.seed("digiid_digiscope_identity", 7)
        val before = store.durable.identityValues()

        assertTrue(h.walletManager(store).migrateLegacyNulPassphrase())

        assertEquals(before, store.durable.identityValues())
    }

    @Test fun `the seed-key migration keeps all four keys`() {
        val h = Harness()
        val before = h.coinomiRecordWithSavedRoot(authBound = false)
        assertTrue("precondition: the record is under the legacy key", h.durable.containsKey("encrypted_seed"))
        val onDisk = reopened(h.seedStore.inner)

        assertNotNull(h.walletManager(onDisk, authBound = true).decryptStoredMnemonic())

        assertTrue("precondition: the seed moved to the auth-bound key", onDisk.durable.containsKey("encrypted_seed_v2"))
        assertEquals("the key migration changed which key signs", before, onDisk.durable.identityValues())
    }

    @Test fun `opening the wallet writes none of them`() {
        // A record from before this work: opening it writes no property.
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.UPGRADE_ROW))
        val old = reopened(h.seedStore.inner).also { s -> s.edit().apply { WalletIdentityStore.KEYS.forEach { remove(it) } }.commit() }
        assertTrue(h.walletManager(old).restoreFromDisk())
        assertTrue("the open wrote a property: ${old.durable.keys}", identityKeys.none { old.durable.containsKey(it) })

        // A record that has them: the open leaves them as they are.
        val h2 = Harness()
        val before = h2.coinomiRecordWithSavedRoot(pass = null)
        val store = reopened(h2.seedStore.inner)
        assertTrue(h2.walletManager(store).restoreFromDisk())
        assertEquals(before, store.durable.identityValues())
    }

    // ── conflict C4: each feature's writer keeps the other's keys ─────────

    @Test fun `the toggle keeps the account trees and every field of the record`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET)))
        val store = reopened(h.seedStore.inner)
        store.seed(WatchedAccounts.ADDED_LATER_KEY, true)
        val others = store.durable.filterKeys { it !in WalletIdentityStore.KEYS }

        assertTrue(h.walletManager(store).setCoinomiSignIn(true))
        assertEquals(others, store.durable.filterKeys { it !in WalletIdentityStore.KEYS })
        assertTrue(h.walletManager(store).setCoinomiSignIn(false))
        assertEquals(others, store.durable.filterKeys { it !in WalletIdentityStore.KEYS })
    }

    @Test fun `a toggle whose commit is refused is put back, and the account trees stay`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET)))
        val store = reopened(h.seedStore.inner)
        val before = HashMap(store.durable)
        store.refuseWrites = true
        val wm = h.walletManager(store)

        assertFalse(wm.setCoinomiSignIn(true))

        assertEquals("the file changed", before, store.durable)
        assertEquals("the process reads a value the file never took", before, HashMap(store.all))
        assertEquals(WatchedAccounts.Read.Known(WatchedAccount.entries.toSet()), wm.watchedAccounts())
    }

    @Test fun `adding account trees keeps the Digi-ID keys`() {
        val h = Harness()
        val start = WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST).withCoinomiSignIn(true)
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, start))
        val store = reopened(h.seedStore.inner)
        val digiId = store.durable.filterKeys { it in WalletIdentityStore.KEYS }
        assertEquals("precondition: all three Digi-ID keys are there", 3, digiId.size)

        assertTrue(h.walletManager(store).addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 20_000_000L, 1_500_000_000L))

        assertEquals(digiId, store.durable.filterKeys { it in WalletIdentityStore.KEYS })
        assertEquals(
            WalletIdentityStore.Read.Known(start.copy(watchedAccounts = setOf(WatchedAccount.COINOMI_BIP44))),
            h.walletManager(reopened(store)).identityProperties(),
        )
    }

    @Test fun `an add of account trees whose commit is refused keeps the Digi-ID keys`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST).withCoinomiSignIn(true)))
        val store = reopened(h.seedStore.inner)
        val before = HashMap(store.durable)
        store.refuseWrites = true

        assertFalse(h.walletManager(store).addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), 20_000_000L, 1_500_000_000L))

        assertEquals(before, store.durable)
        assertEquals(before.filterKeys { it in WalletIdentityStore.KEYS }, store.all.filterKeys { it in WalletIdentityStore.KEYS })
    }

    // ── the toggle's own refusals ─────────────────────────────────────────

    @Test fun `the toggle is refused, and writes nothing, over a value it cannot read`() {
        for ((key, value) in listOf("digiid_site_key_root" to "a_later_root", WatchedAccounts.KEY to mutableSetOf("a_later_account"))) {
            val h = Harness()
            assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, coinomi))
            val store = reopened(h.seedStore.inner)
            store.seed(key, value)
            val before = HashMap(store.durable)

            val wm = h.walletManager(store)
            assertEquals(key, WalletIdentityStore.Read.Unreadable(setOf(key)), wm.identityProperties())
            assertFalse(key, wm.setCoinomiSignIn(false))

            assertEquals(key, before, store.durable)
        }
    }

    @Test fun `the toggle is refused with no wallet record`() {
        val h = Harness()
        assertFalse(h.walletManager().setCoinomiSignIn(true))
        assertTrue(h.durable.isEmpty())
    }
}
