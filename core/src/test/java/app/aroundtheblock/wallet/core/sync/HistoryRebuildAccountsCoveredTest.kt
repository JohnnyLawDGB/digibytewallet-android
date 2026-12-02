package app.aroundtheblock.wallet.core.sync

import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

/**
 * `accounts_covered` and `accounts_scan_floor` (NATIVE-FOREIGN-FAMILIES, design 8.2): when each is
 * written, that a rebuild's clears keep them, and that a scan is recorded as covering the account
 * trees only when its floor reaches theirs.
 */
class HistoryRebuildAccountsCoveredTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
    }

    @After fun tearDown() {
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        unmockkStatic(Log::class)
    }

    private val both = setOf("coinomi_bip44", "coinomi_bip49")
    private val floor = 20_000_000L

    private fun owed() = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44", "coinomi_bip49").scanFloor(floor)

    // ── the rebuild for accounts ──────────────────────────────────────────

    @Test fun `a rebuild that returns true writes the set`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44", "coinomi_bip49")
        f.writeCache()

        assertTrue(f.walletManager().rebuildForAccounts(floor))

        assertEquals(both, f.covered())
        assertEquals("the floor the user chose is stored for a retry", floor, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        val state = HistoryRebuildOnUpgrade.readState(f.ctx, f.scope)
        assertTrue("the scan does not start at or below the chosen height: ${state.floorHint}", state.floorHint in 1L..floor)
        assertTrue(state.floorPending)
        assertFalse(f.sync.contains("has_synced"))
        assertFalse(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `a rebuild that returns false writes nothing`() {
        val f = owed()
        assertFalse(f.walletManager(stopSync = { error("the session did not stop") }).rebuildForAccounts(floor))
        assertEquals(emptySet<String>(), f.covered())
        assertTrue("nothing was cleared, so the wallet still holds its stored state", f.sync.getBoolean("has_synced", false))
        assertTrue(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `a rebuild whose clear does not land writes nothing - the scan stays owed and no send starts`() {
        val f = owed()
        f.writeCache()
        // A store file that will not go: the clear reads it back and reports that it did not land.
        val stuck = SavedBlockStore.file(f.ctx, f.scope)
        stuck.mkdirs(); java.io.File(stuck, "held").writeText("x")
        assertFalse("precondition: the clear does not land", clearTransactionCacheForRebuild(f.ctx, f.scope))
        f.sync.edit().putBoolean("has_synced", true).commit(); f.writeCache()

        // The rebuild still answers true: its clears started, so the app must restart.
        assertTrue(f.walletManager().rebuildForAccounts(floor))

        assertEquals("accounts were recorded as covered over a clear that did not land", emptySet<String>(), f.covered())
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope))
        assertTrue("the rerun is not armed for the next start", HistoryRebuildOnUpgrade.isInProgress(f.ctx, f.scope))

        // The next start: the file can go now; the runner clears, verifies, and only then covers.
        java.io.File(stuck, "held").delete(); stuck.delete()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope) { 0L }.kind)
        assertEquals(both, f.covered())
        assertTrue(AccountScan.sendAllowed(f.ctx, f.scope))
    }

    @Test fun `a rebuild with no height stores no floor, clears nothing and covers nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertFalse(f.walletManager().rebuildForAccounts(0L))
        assertFalse(f.walletManager().rebuildForAccounts(-5L))
        assertEquals(0L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        assertEquals(emptySet<String>(), f.covered())
        assertTrue(f.sync.getBoolean("has_synced", false))
    }

    @Test fun `the account floor is only ever lowered`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 1_000L, f.scope))
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 5_000L, f.scope))
        assertEquals(1_000L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 400L, f.scope))
        assertEquals(400L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        assertFalse(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 0L, f.scope))
        assertEquals(400L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
    }

    // ── the manual rebuild (the Reconcile screen) ─────────────────────────

    @Test fun `the manual rebuild with accounts on and a stored floor carries the floor and writes the set`() {
        val f = owed()
        f.writeCache()

        assertTrue(f.walletManager().rebuildFromChainRescan())

        assertEquals(both, f.covered())
        val state = HistoryRebuildOnUpgrade.readState(f.ctx, f.scope)
        assertTrue("a rebuild from the wallet's birth was recorded as covering accounts that start earlier: ${state.floorHint}",
            state.floorHint in 1L..floor)
        assertFalse(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `the manual rebuild with an owed scan and no stored floor does not record the accounts as covered`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        f.writeCache()
        assertTrue(f.walletManager().rebuildFromChainRescan())
        assertEquals(emptySet<String>(), f.covered())
    }

    @Test fun `the manual rebuild of a wallet with no account tree writes neither key`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.writeCache()
        assertTrue(f.walletManager().rebuildFromChainRescan())
        assertFalse(f.rebuild.contains("accounts_covered"))
        assertFalse(f.rebuild.contains("accounts_scan_floor"))
    }

    @Test fun `a rebuild's clears keep what is covered and the floor`() {
        val f = owed()
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))

        assertTrue(clearTransactionCacheForRebuild(f.ctx, f.scope))
        assertEquals(both, f.covered())
        assertEquals(floor, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))

        assertTrue(f.walletManager().rebuildFromChainRescan())
        assertEquals("a later rebuild uncovered the accounts", both, f.covered())
        assertEquals(floor, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
    }

    @Test fun `covered is add-only`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, setOf("coinomi_bip44"), f.scope))
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, setOf("coinomi_bip49"), f.scope))
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, emptySet(), f.scope))
        assertEquals(both, f.covered())
    }

    // ── a commit that does not land never leaves this process ahead of the file ──
    // InMemoryPrefs models it: with refuseWrites the in-memory view takes the edit, `durable` (the file)
    // does not, and commit() answers false.

    private class Refusing(root: java.io.File) {
        val prefs = app.aroundtheblock.wallet.core.InMemoryPrefsFactory()
        val ctx = app.aroundtheblock.wallet.core.wipeTestContext(prefs, root)
        val scope = WalletScope.legacy(false)
        val rebuild get() = prefs.prefsFor("dgb_history_rebuild")
        /** What the next process reads: a context over the durable copies only. */
        fun nextProcess(): android.content.Context {
            val disk = app.aroundtheblock.wallet.core.InMemoryPrefsFactory()
            for (name in prefs.names()) prefs.prefsFor(name).durable.forEach { (k, v) -> disk.prefsFor(name).seed(k, v) }
            return app.aroundtheblock.wallet.core.wipeTestContext(disk, java.io.File(ctx.filesDir.parentFile, "."))
        }
    }

    @Test fun `a refused drop of covered is refused again in the same process, and the file still says covered`() {
        val r = Refusing(tmp.newFolder())
        r.rebuild.seed("accounts_covered", mutableSetOf("coinomi_bip44"))
        r.rebuild.refuseWrites = true

        assertFalse(HistoryRebuildOnUpgrade.dropAccountsCovered(r.ctx, r.scope))
        assertFalse("the second call trusted memory over the file", HistoryRebuildOnUpgrade.dropAccountsCovered(r.ctx, r.scope))

        assertEquals(setOf("coinomi_bip44"), r.rebuild.durable["accounts_covered"])
        assertEquals("this process reads the record as dropped while the file holds it", setOf("coinomi_bip44"), HistoryRebuildOnUpgrade.accountsCovered(r.ctx, r.scope))
        assertEquals(setOf("coinomi_bip44"), HistoryRebuildOnUpgrade.accountsCovered(r.nextProcess(), r.scope))
        r.rebuild.refuseWrites = false
        assertTrue(HistoryRebuildOnUpgrade.dropAccountsCovered(r.ctx, r.scope))
        assertFalse(r.rebuild.durable.containsKey("accounts_covered"))
    }

    @Test fun `a refused covered write leaves the scan owed, in this process and the next`() {
        val r = Refusing(tmp.newFolder())
        r.prefs.prefsFor("dgb_wallet_seed").apply { seed("wallet_origin", "restored"); seed("watched_accounts", mutableSetOf("coinomi_bip44")) }
        r.prefs.prefsFor("dgb_sync_data").seed("has_synced", true)
        r.rebuild.refuseWrites = true

        assertFalse(HistoryRebuildOnUpgrade.coverAccounts(r.ctx, setOf("coinomi_bip44"), r.scope))
        assertFalse("the second call took the failed write for done", HistoryRebuildOnUpgrade.coverAccounts(r.ctx, setOf("coinomi_bip44"), r.scope))

        assertEquals(emptySet<String>(), HistoryRebuildOnUpgrade.accountsCovered(r.ctx, r.scope))
        assertTrue(AccountScan.owed(r.ctx, r.scope))
        assertFalse(AccountScan.sendAllowed(r.ctx, r.scope))
        assertTrue(AccountScan.owed(r.nextProcess(), r.scope))
        assertFalse(AccountScan.sendAllowed(r.nextProcess(), r.scope))
    }

    @Test fun `a refused floor write is refused again, and no rebuild runs on a floor the file does not hold`() {
        val r = Refusing(tmp.newFolder())
        r.rebuild.refuseWrites = true

        assertFalse(HistoryRebuildOnUpgrade.setAccountsScanFloor(r.ctx, floor, r.scope))
        assertFalse("the second call took the failed write for done", HistoryRebuildOnUpgrade.setAccountsScanFloor(r.ctx, floor, r.scope))
        assertEquals(0L, HistoryRebuildOnUpgrade.accountsScanFloor(r.ctx, r.scope))
        assertFalse(r.rebuild.durable.containsKey("accounts_scan_floor"))

        // A lower floor refused over a stored one: the stored one stays, in memory and in the file.
        r.rebuild.refuseWrites = false
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(r.ctx, floor, r.scope))
        r.rebuild.refuseWrites = true
        assertFalse(HistoryRebuildOnUpgrade.setAccountsScanFloor(r.ctx, 5L, r.scope))
        assertFalse(HistoryRebuildOnUpgrade.setAccountsScanFloor(r.ctx, 5L, r.scope))
        assertEquals(floor, HistoryRebuildOnUpgrade.accountsScanFloor(r.ctx, r.scope))
        assertEquals(floor, r.rebuild.durable["accounts_scan_floor"])
    }

    @Test fun `an owed scan whose arming is refused runs nothing in this process and stays owed in the next`() {
        val r = Refusing(tmp.newFolder())
        r.prefs.prefsFor("dgb_wallet_seed").apply { seed("wallet_origin", "restored"); seed("watched_accounts", mutableSetOf("coinomi_bip44")) }
        r.prefs.prefsFor("dgb_sync_data").apply { seed("has_synced", true); seed("saved_transactions", "01000000" + "02000000" + "406f4001" + "80e0b862" + "abcd") }
        r.rebuild.apply { seed("done", true); seed("accounts_scan_floor", floor) }
        r.rebuild.refuseWrites = true

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(r.ctx, 1L, r.scope) { 0L }

        assertEquals("a rebuild ran on an arming the file never took", HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, outcome.kind)
        assertEquals(true, r.prefs.prefsFor("dgb_sync_data").durable["has_synced"])
        assertFalse("this process reads the rerun as armed", HistoryRebuildOnUpgrade.isInProgress(r.ctx, r.scope))
        for (c in listOf(r.ctx, r.nextProcess())) {
            assertTrue(AccountScan.owed(c, r.scope))
            assertFalse(AccountScan.sendAllowed(c, r.scope))
        }
    }

    // ── per wallet and per network ────────────────────────────────────────

    @Test fun `the two values are one wallet's on one network`() {
        val other = WalletScope("0123456789abcdef", true)
        val f = AccountScanFixture(tmp.newFolder(), other)
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, other))
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, floor, other))

        assertEquals(both, f.ctx.getSharedPreferences("dgb_history_rebuild_0123456789abcdef_testnet", 0).getStringSet("accounts_covered", null))
        for (elsewhere in listOf(WalletScope("0123456789abcdef", false), WalletScope.legacy(true), WalletScope.legacy(false))) {
            assertEquals(emptySet<String>(), HistoryRebuildOnUpgrade.accountsCovered(f.ctx, elsewhere))
            assertEquals(0L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, elsewhere))
        }
    }

    @Test fun `the legacy wallet's setting covers both networks, and each network is owed on its own`() {
        val main = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertTrue(AccountScan.owed(main.ctx, WalletScope.legacy(false)))
        // Testnet has never synced: nothing stored, nothing owed; its first sync covers it.
        assertFalse(AccountScan.owed(main.ctx, WalletScope.legacy(true)))
        assertEquals(setOf(WatchedAccount.COINOMI_BIP44), AccountScan.state(main.ctx, WalletScope.legacy(true)).watchedKnown)
    }

    // ── a restore, and another wallet ─────────────────────────────────────

    private fun restoringWalletManager(f: AccountScanFixture) = WalletManager(
        context = f.ctx,
        keyStoreManager = keyStoreManagerOver(FakeVault()),
        utxoManager = mockk(relaxed = true),
        dataEraser = mockk(relaxed = true),
        quiesceNative = { },
        createNative = { _, _ -> true },
        recoverNative = { _, _, _, _ -> true },
        seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
        rescanNative = { },
        birthHeightNative = { 21_500_000L },
        releaseDatabaseKey = { true },
        scope = f.scope,
    )

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test fun `a restore with the choice covers the network restored on, and only that one`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertTrue(restoringWalletManager(f).recoverWallet(phrase, 1_600_000_000L, null, setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)))

        assertEquals(both, f.covered())
        assertEquals(emptySet<String>(), HistoryRebuildOnUpgrade.accountsCovered(f.ctx, WalletScope.legacy(true)))
        assertFalse(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `another wallet's record does not reach the next wallet in the same stores`() {
        val f = owed()
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))

        // A create (or a restore without the choice) over the same wallet slot starts the cache over.
        assertTrue(restoringWalletManager(f).recoverWallet(phrase, 1_600_000_000L, null))

        assertFalse(f.rebuild.contains("accounts_covered"))
        assertFalse(f.rebuild.contains("accounts_scan_floor"))
    }

    // ── a network's first sync ────────────────────────────────────────────

    @Test fun `a first sync from birth with nothing stored covers the accounts`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44", "coinomi_bip49")
        assertEquals(both, AccountScan.coverAtFirstSync(f.ctx, wasSynced = false, savedTip = 0L, scope = f.scope))
        assertEquals(both, f.covered())
    }

    @Test fun `a sync that resumes covers nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44")
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, wasSynced = true, savedTip = 0L, scope = f.scope))
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, wasSynced = false, savedTip = 24_000_000L, scope = f.scope))
        assertEquals(emptySet<String>(), f.covered())

        // Stored state the sync start has not read yet is still stored state.
        f.sync.edit().putBoolean("has_synced", true).commit()
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, wasSynced = false, savedTip = 0L, scope = f.scope))
        assertEquals(emptySet<String>(), f.covered())
    }

    @Test fun `a first sync with a stored account floor carries the floor before it covers`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip49").scanFloor(floor)
        val lowered = mutableListOf<Long>()

        assertEquals(setOf("coinomi_bip49"), AccountScan.coverAtFirstSync(f.ctx, false, 0L, f.scope) { lowered += it; true })
        assertEquals(listOf(floor), lowered)

        val g = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip49").scanFloor(floor)
        assertEquals("covered although the scan would start above the account floor",
            emptySet<String>(), AccountScan.coverAtFirstSync(g.ctx, false, 0L, g.scope) { false })
        assertEquals(emptySet<String>(), g.covered())
    }

    @Test fun `a wallet with no account tree writes nothing at its first sync`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, false, 0L, f.scope))
        assertTrue(f.rebuild.all.isEmpty())
    }
}
