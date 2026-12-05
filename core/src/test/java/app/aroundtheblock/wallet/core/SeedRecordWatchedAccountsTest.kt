package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
 * `watched_accounts` and the seed record's writers (NATIVE-FOREIGN-FAMILIES, design 8.1 and risk 9):
 *
 *  - a restore that chose account trees writes the record and the set in ONE commit, and a commit
 *    that does not land leaves neither;
 *  - the wallet is opened with the bits the record names, at the restore and at every later open;
 *  - every rewrite of the same wallet's record (the NUL-passphrase rewrite, the seed-key migration)
 *    keeps the key, readable or not;
 *  - a created wallet can never have it: a create writes none (also over a file holding a stale
 *    key), its native call takes no bits, and the adder refuses a record that was not restored.
 *
 * Pure JVM, on the harness of [SeedRecordWriteTest].
 */
class SeedRecordWatchedAccountsTest {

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
    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)
    private val bothNames = setOf("coinomi_bip44", "coinomi_bip49")

    private inner class Harness {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val seedStore = RecordingPrefs(prefs.prefsFor("dgb_wallet_seed"))
        val root: File = tmp.newFolder()
        /** The `accounts` argument each native open was given, in order: "recover:3", "restore:0". */
        val opens = mutableListOf<String>()
        var creates = 0

        fun walletManager(
            store: android.content.SharedPreferences = seedStore,
            authBound: Boolean = true,
        ) = WalletManager(
            context = keyTestContext(prefs, root, store),
            keyStoreManager = keyStoreManagerOver(vault, authBound),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> creates++; true },
            recoverNative = { _, _, _, accounts -> opens += "recover:$accounts"; true },
            seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
            rescanNative = { },
            birthHeightNative = { 21_500_000L },
            checkpointTimeNative = { 1_400_000_000L + it },
            releaseDatabaseKey = { true },
            restoreNative = { _, _, _, accounts -> opens += "restore:$accounts"; true },
            stopSyncNative = { },
            peerCountNative = { 0 },
            loadTxNative = { 0 },
            sleep = { },
            storesLeft = { false },
        )

        val durable get() = seedStore.inner.durable
    }

    // ── the restore-time choice ───────────────────────────────────────────

    @Test fun `a restore with the choice writes the record and the set in one commit`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(both)))

        val recordWrites = h.seedStore.writes.filter { "encrypted_seed_v2" in it.keys || WatchedAccounts.KEY in it.keys }
        assertEquals("the record and the set were not one write: ${recordWrites.map { it.keys }}", 1, recordWrites.size)
        val write = recordWrites.single()
        assertTrue("the write was unchecked", write.checked)
        assertTrue(WatchedAccounts.KEY in write.keys && "encrypted_seed_v2" in write.keys && "wallet_origin" in write.keys)
        assertEquals(bothNames, h.durable[WatchedAccounts.KEY])
        assertEquals("restored", h.durable["wallet_origin"])
        assertEquals("the wallet was not opened with the trees it was restored with", listOf("recover:3"), h.opens)
        assertEquals(WatchedAccounts.Read.Known(both), h.walletManager().watchedAccounts())
    }

    @Test fun `a restore without the choice writes no key and opens three trees`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, passphrase, WalletIdentityProperties.UPGRADE_ROW))
        assertFalse(h.durable.containsKey(WatchedAccounts.KEY))
        assertEquals(listOf("recover:0"), h.opens)
        assertEquals(WatchedAccounts.Read.Known(emptySet()), h.walletManager().watchedAccounts())
    }

    @Test fun `a failed commit leaves neither the record nor the set`() {
        val h = Harness()
        h.prefs.refuseWritesTo("dgb_wallet_seed")
        val wm = h.walletManager()

        assertFalse(wm.recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(both)))

        assertFalse("'wallet exists' over a record that never reached the disk", wm.hasSavedWallet())
        assertTrue("part of the record is on disk: ${h.durable.keys}", h.durable.isEmpty())
        assertEquals("the process reads a setting the file never took", WatchedAccounts.Read.Known(emptySet()), wm.watchedAccounts())
    }

    @Test fun `every later open passes the bits the record names`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(setOf(WatchedAccount.COINOMI_BIP49))))
        h.opens.clear()

        assertTrue(h.walletManager(reopened(h.seedStore.inner)).restoreFromDisk())

        assertEquals(listOf("restore:2"), h.opens)
    }

    @Test fun `a record with no key opens exactly as before - accounts 0`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.UPGRADE_ROW))
        h.opens.clear()
        assertTrue(h.walletManager(reopened(h.seedStore.inner)).restoreFromDisk())
        assertEquals(listOf("restore:0"), h.opens)
    }

    @Test fun `an unreadable value opens the three trees and is left exactly as it is`() {
        val h = Harness()
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(both)))
        val onDisk = reopened(h.seedStore.inner)
        val unreadable = mutableSetOf("coinomi_bip44", "a_later_account")
        onDisk.seed(WatchedAccounts.KEY, unreadable)
        h.opens.clear()

        val wm = h.walletManager(onDisk)
        assertTrue(wm.restoreFromDisk())

        assertEquals(listOf("restore:0"), h.opens)
        assertEquals(WatchedAccounts.Read.Unreadable, wm.watchedAccounts())
        assertFalse("an unreadable value was overwritten", wm.addWatchedAccounts(both, 20_000_000L, 1_500_000_000L))
        assertEquals(unreadable, onDisk.durable[WatchedAccounts.KEY])
    }

    // An unreadable value: `accounts_covered` is dropped for this network BEFORE the wallet is opened
    // with three trees, and the wallet is not opened until that write has landed.

    private fun Harness.unreadableRecordWithCovered(): InMemoryPrefs {
        assertTrue(walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(both)))
        assertEquals("precondition: the restore recorded the accounts as covered", bothNames, prefs.prefsFor("dgb_history_rebuild").durable["accounts_covered"])
        val onDisk = reopened(seedStore.inner)
        onDisk.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "a_later_account"))
        opens.clear()
        return onDisk
    }

    @Test fun `an unreadable value drops what was covered before the open, so a scan is owed once it reads again`() {
        val h = Harness()
        val onDisk = h.unreadableRecordWithCovered()
        val ctx = keyTestContext(h.prefs, h.root, onDisk)
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)

        assertTrue(h.walletManager(onDisk).restoreFromDisk())

        assertEquals(listOf("restore:0"), h.opens)
        assertFalse("history stored with three trees is still recorded as scanned with the accounts",
            h.prefs.prefsFor("dgb_history_rebuild").durable.containsKey("accounts_covered"))
        assertFalse(app.aroundtheblock.wallet.core.sync.AccountScan.sendAllowed(ctx, scope) { 3 })

        // The sync runs and stores state; then the value reads again.
        h.prefs.prefsFor("dgb_sync_data").edit().putBoolean("has_synced", true).commit()
        onDisk.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49"))
        assertTrue(app.aroundtheblock.wallet.core.sync.AccountScan.owed(ctx, scope))
        assertFalse(app.aroundtheblock.wallet.core.sync.AccountScan.sendAllowed(ctx, scope) { 3 })
    }

    @Test fun `when that drop does not land the wallet is not opened, and no send starts`() {
        val h = Harness()
        val onDisk = h.unreadableRecordWithCovered()
        h.prefs.refuseWritesTo("dgb_history_rebuild")

        assertFalse("the wallet was opened with three trees over a scan record that says otherwise", h.walletManager(onDisk).restoreFromDisk())
        // The refused commit left the key out of this process's view; a second try in the SAME process
        // must not take "not in memory" for "gone from the file".
        assertFalse("a second open in the same process took the failed drop for done", h.walletManager(onDisk).restoreFromDisk())
        assertTrue("the process's view no longer shows a value the file still holds", h.prefs.prefsFor("dgb_history_rebuild").contains("accounts_covered"))

        assertTrue("a native open ran: ${h.opens}", h.opens.isEmpty())
        // Re-read from disk, as the next process does: the record survived, the value is still
        // unreadable, nothing was stored without the trees, and every send is refused.
        val disk = InMemoryPrefsFactory()
        h.prefs.prefsFor("dgb_history_rebuild").durable.forEach { (k, v) -> disk.prefsFor("dgb_history_rebuild").seed(k, v) }
        h.prefs.prefsFor("dgb_sync_data").durable.forEach { (k, v) -> disk.prefsFor("dgb_sync_data").seed(k, v) }
        assertEquals(bothNames, disk.prefsFor("dgb_history_rebuild").durable["accounts_covered"])
        val ctx = keyTestContext(disk, h.root, reopened(onDisk))
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        assertFalse(app.aroundtheblock.wallet.core.sync.AccountScan.sendAllowed(ctx, scope) { 3 })
        assertFalse("sync state was stored by a wallet that was never opened",
            app.aroundtheblock.wallet.core.sync.AccountScan.hasStoredSyncState(ctx, scope))
    }

    @Test fun `a changed seed drops the other wallet's coverage before the open, and is not opened when that fails`() {
        for (refuse in listOf(true, false)) {
            val h = Harness()
            assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, passphrase, WalletIdentityProperties.forRestoredUnasked(both)))
            val onDisk = reopened(h.seedStore.inner)
            onDisk.seed("seed_fingerprint_v2", "another wallet's")
            onDisk.seed("seed_fingerprint", "another wallet's")
            h.prefs.prefsFor("dgb_history_rebuild").apply { seed("accounts_scan_floor", 20_000_000L); seed("accounts_scan_date", 1_500_000_000L) }
            h.opens.clear()
            if (refuse) h.prefs.refuseWritesTo("dgb_history_rebuild")
            var native = false

            assertEquals(!refuse, h.walletManager(onDisk).restoreFromDisk { native = true })

            assertEquals("a refusal must not arm the crash bracket", !refuse, native)
            assertEquals(if (refuse) emptyList() else listOf("restore:3"), h.opens)
            assertEquals(refuse, h.prefs.prefsFor("dgb_history_rebuild").durable.containsKey("accounts_covered"))
            assertEquals("the setting stays and where its scan starts is gone", 20_000_000L, h.prefs.prefsFor("dgb_history_rebuild").durable["accounts_scan_floor"])
            assertEquals(1_500_000_000L, h.prefs.prefsFor("dgb_history_rebuild").durable["accounts_scan_date"])
        }
    }

    // ── rewrites of the same wallet's record keep the key ─────────────────

    /** A restored record with the set, whose stored passphrase is then [stored] (as an old build could leave it). */
    private fun Harness.restoredWithStoredPassphrase(stored: ByteArray): Pair<WalletManager, InMemoryPrefs> {
        assertTrue(walletManager().recoverWallet(phrase, 1_600_000_000L, passphrase, WalletIdentityProperties.forRestoredUnasked(both)))
        val onDisk = reopened(seedStore.inner)
        val enc = vault.encrypt(BOUND_ALIAS, stored)
        onDisk.edit().putString("encrypted_pass_v2", hex(enc.ciphertext)).putString("encrypted_pass_iv_v2", hex(enc.iv)).commit()
        return walletManager(onDisk) to onDisk
    }

    @Test fun `the NUL-passphrase rewrite keeps the key`() {
        val h = Harness()
        val (wm, store) = h.restoredWithStoredPassphrase("abc\u0000evil".toByteArray())

        assertTrue("precondition: the record was rewritten", wm.migrateLegacyNulPassphrase())

        assertEquals("the rewrite dropped the account trees: the coins on them would vanish", bothNames, store.durable[WatchedAccounts.KEY])
        val after = h.walletManager(reopened(store))
        assertEquals(WatchedAccounts.Read.Known(both), after.watchedAccounts())
        assertArrayEquals("abc".toByteArray(), after.decryptStoredPassphrase())
        assertTrue(after.wasRestored())
    }

    @Test fun `the NUL-passphrase rewrite keeps a value it cannot read, too`() {
        val h = Harness()
        val (_, store) = h.restoredWithStoredPassphrase("abc\u0000evil".toByteArray())
        val unreadable = mutableSetOf("a_later_account")
        store.seed(WatchedAccounts.KEY, unreadable)

        assertTrue(h.walletManager(store).migrateLegacyNulPassphrase())

        assertEquals(unreadable, store.durable[WatchedAccounts.KEY])
    }

    @Test fun `the seed-key migration keeps the key`() {
        val h = Harness()
        // A record sealed under the legacy key (a device where binding was unavailable when it was made).
        assertTrue(h.walletManager(authBound = false).recoverWallet(phrase, 1_600_000_000L, passphrase, WalletIdentityProperties.forRestoredUnasked(both)))
        assertTrue("precondition: the record is under the legacy key", h.durable.containsKey("encrypted_seed"))
        val onDisk = reopened(h.seedStore.inner)

        // The next foreground read re-wraps it onto the auth-bound key.
        assertNotNull(h.walletManager(onDisk, authBound = true).decryptStoredMnemonic())

        assertTrue("precondition: the seed moved to the auth-bound key", onDisk.durable.containsKey("encrypted_seed_v2"))
        assertFalse(onDisk.durable.containsKey("encrypted_seed"))
        assertEquals("the key migration dropped the account trees", bothNames, onDisk.durable[WatchedAccounts.KEY])
        assertEquals(WatchedAccounts.Read.Known(both), h.walletManager(reopened(onDisk)).watchedAccounts())
    }

    // ── a created wallet can never have it ────────────────────────────────

    @Test fun `a create over a file holding a stale key writes none`() {
        val h = Harness()
        // What a wallet removed without its file being deleted would leave behind.
        h.seedStore.inner.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49"))

        assertTrue(h.walletManager().createWallet(phrase))

        assertFalse("a created wallet inherited another wallet's account trees", h.durable.containsKey(WatchedAccounts.KEY))
        assertEquals("created", h.durable["wallet_origin"])
        assertEquals(1, h.creates)
        assertTrue("a create went through a native open that takes account bits: ${h.opens}", h.opens.isEmpty())
        // And at its next open: three trees.
        assertTrue(h.walletManager(reopened(h.seedStore.inner)).restoreFromDisk())
        assertEquals(listOf("restore:0"), h.opens)
    }

    @Test fun `a restore over a file holding a stale key holds exactly what it was given`() {
        val h = Harness()
        h.seedStore.inner.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49"))
        assertTrue(h.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(setOf(WatchedAccount.COINOMI_BIP44))))
        assertEquals(setOf("coinomi_bip44"), h.durable[WatchedAccounts.KEY])

        val h2 = Harness()
        h2.seedStore.inner.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44"))
        assertTrue(h2.walletManager().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.UPGRADE_ROW))
        assertFalse(h2.durable.containsKey(WatchedAccounts.KEY))
    }

    @Test fun `adding to a created record is refused`() {
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase))

        assertFalse(wm.addWatchedAccounts(both, 20_000_000L, 1_500_000_000L))

        assertFalse(h.durable.containsKey(WatchedAccounts.KEY))
        assertEquals(WatchedAccounts.Read.Known(emptySet()), wm.watchedAccounts())
    }

    @Test fun `adding to a record that does not say how it was made is refused`() {
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase))
        val before412 = reopened(h.seedStore.inner).also { it.edit().remove("wallet_origin").commit() }

        assertFalse(h.walletManager(before412).addWatchedAccounts(both, 20_000_000L, 1_500_000_000L))
        assertFalse(before412.durable.containsKey(WatchedAccounts.KEY))
    }

    @Test fun `adding to a restored record lands once and only adds`() {
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.UPGRADE_ROW))
        val before = h.seedStore.inner.durable.filterKeys { it != WatchedAccounts.KEY && it != WatchedAccounts.ADDED_LATER_KEY }

        assertTrue(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 20_000_000L, 1_500_000_000L))
        assertTrue(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), 20_000_000L, 1_500_000_000L))

        assertEquals(bothNames, h.durable[WatchedAccounts.KEY])
        assertEquals("adding the setting changed another field of the record", before, h.durable.filterKeys { it != WatchedAccounts.KEY && it != WatchedAccounts.ADDED_LATER_KEY })
        assertTrue("the adds were not checked writes",
            h.seedStore.writes.filter { WatchedAccounts.KEY in it.keys }.all { it.checked })
    }

    @Test fun `a record stored for a created wallet refuses account trees and writes nothing`() {
        val h = Harness()
        val wm = h.walletManager()

        assertFalse(wm.storeRecordOnly(phrase, null, 1_600_000_000L, WalletOrigin.CREATED, WalletIdentityProperties.forRestoredUnasked(both)))

        assertTrue("something was written: ${h.durable.keys}", h.durable.isEmpty())
        assertTrue("a key was made for a record that was refused: ${h.vault.keys.keys}", h.vault.keys.isEmpty())
        assertFalse(wm.hasSavedWallet())
    }

    @Test fun `a record stored for a restored wallet carries the set in its one commit`() {
        val h = Harness()
        assertTrue(h.walletManager().storeRecordOnly(phrase, null, 1_600_000_000L, WalletOrigin.RESTORED, WalletIdentityProperties.forRestoredUnasked(both)))

        val recordWrites = h.seedStore.writes.filter { "encrypted_seed_v2" in it.keys || WatchedAccounts.KEY in it.keys }
        assertEquals(1, recordWrites.size)
        assertEquals(bothNames, h.durable[WatchedAccounts.KEY])
        assertTrue("storing a record loaded a wallet: ${h.opens}", h.opens.isEmpty())
    }
}
