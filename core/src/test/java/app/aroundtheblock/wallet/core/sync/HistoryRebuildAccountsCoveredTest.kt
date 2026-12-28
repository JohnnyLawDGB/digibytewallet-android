package app.aroundtheblock.wallet.core.sync

import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletManager.AccountsRebuild
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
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

        assertEquals(AccountsRebuild.STARTED, f.walletManager().rebuildForAccounts(floor))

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
        assertEquals(AccountsRebuild.NOT_STARTED, f.walletManager(stopSync = { error("the session did not stop") }).rebuildForAccounts(floor))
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
        assertEquals(AccountsRebuild.STARTED, f.walletManager().rebuildForAccounts(floor))

        assertEquals("accounts were recorded as covered over a clear that did not land", emptySet<String>(), f.covered())
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope) { 3 })
        assertTrue("the rerun is not armed for the next start", HistoryRebuildOnUpgrade.isInProgress(f.ctx, f.scope))

        // The next start: the file can go now; the runner clears, verifies, and only then covers.
        java.io.File(stuck, "held").delete(); stuck.delete()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope) { 5L }.kind)
        assertEquals(both, f.covered())
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(AccountScan.sendAllowed(f.ctx, f.scope) { 3 })
    }

    @Test fun `a rebuild with a negative height stores no floor, clears nothing and covers nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertEquals(AccountsRebuild.NOT_STARTED, f.walletManager().rebuildForAccounts(-5L))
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

    @Test fun `the manual rebuild with an owed scan and no stored floor scans from genesis before it covers`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        f.writeCache()
        assertTrue(f.walletManager().rebuildFromChainRescan())
        assertEquals("the scan is not carried to genesis", 1L, HistoryRebuildOnUpgrade.floorHint(f.ctx, f.scope))
        assertEquals(1_400_000_001L, HistoryRebuildOnUpgrade.floorTime(f.ctx, f.scope))
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        assertEquals(setOf("coinomi_bip44"), f.covered())
    }

    @Test fun `with no floor stored and no room to store one, the manual rebuild clears nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        val r = Refusing(tmp.newFolder())
        r.prefs.prefsFor("dgb_wallet_seed").apply { seed("wallet_origin", "restored"); seed("watched_accounts", mutableSetOf("coinomi_bip44")) }
        r.prefs.prefsFor("dgb_sync_data").seed("has_synced", true)
        r.rebuild.refuseWrites = true
        val answer = AccountScan.coveredByRebuild(r.ctx, r.scope) { error("the floor was carried without being stored") }
        assertEquals("the clears would erase the only sign that a scan is owed", null, answer)

        // And null stops the rebuild: an unreadable state is null too.
        val wm = f.walletManager()
        io.mockk.mockkObject(AccountScan)
        try {
            every { AccountScan.coveredByRebuild(any(), any(), any(), any()) } returns null
            assertFalse(wm.rebuildFromChainRescan())
        } finally {
            io.mockk.unmockkObject(AccountScan)
        }
        assertTrue(f.sync.getBoolean("has_synced", false))
        assertFalse(HistoryRebuildOnUpgrade.isInProgress(f.ctx, f.scope))
    }

    @Test fun `a checkpoint lookup that answers nothing is not a floor that was reached`() {
        // The enable rebuild: nothing cleared, nothing covered.
        val f = owed().also { it.writeCache() }
        assertEquals(AccountsRebuild.NOT_STARTED, f.walletManager(checkpointTime = { 0L }).rebuildForAccounts(floor))
        assertEquals(emptySet<String>(), f.covered())
        assertTrue(f.sync.getBoolean("has_synced", false))
        assertFalse(f.sendAllowed())

        // The manual rebuild runs, for its own reasons, but covers nothing, and the next start finishes it.
        assertTrue(f.walletManager(checkpointTime = { 0L }).rebuildFromChainRescan())
        assertEquals("covered although the anchor was never lowered", emptySet<String>(), f.covered())
        assertFalse(f.sendAllowed())
        assertEquals(floor, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))

        // The same at a start.
        val g = owed().also { it.writeCache() }
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(g.ctx, 1L, g.scope) { 0L }.kind)
        assertEquals(emptySet<String>(), g.covered())
        assertTrue(g.sync.getBoolean("has_synced", false))
        assertFalse(g.sendAllowed())
        // Recovery: a later start whose lookup answers.
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(g.ctx, 1L, g.scope) { 5L }.kind)
        assertEquals(both, g.covered())
    }

    @Test fun `a genesis height scans from height 1`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertEquals(AccountsRebuild.STARTED, f.walletManager().rebuildForAccounts(0L))
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, f.scope))
        assertEquals(1L, HistoryRebuildOnUpgrade.floorHint(f.ctx, f.scope))
        assertEquals(setOf("coinomi_bip44"), f.covered())

        val g = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        assertTrue(g.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 0L, 1_500_000_000L))
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(g.ctx, g.scope))
        assertFalse(g.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), -1L, 1_500_000_000L))
        assertEquals(setOf("coinomi_bip44"), g.record.getStringSet("watched_accounts", null))
    }

    // ── turning accounts on ───────────────────────────────────────────────

    @Test fun `turning accounts on stores the floor first, so a death right after it is retried`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().also { it.writeCache() }
        assertTrue(f.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), floor, 1_500_000_000L))
        // The process dies here.
        assertFalse(f.sendAllowed())
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope) { 1_400_000_000L + it }.kind)
        assertTrue(HistoryRebuildOnUpgrade.floorHint(f.ctx, f.scope) in 1L..floor)
        assertEquals(setOf("coinomi_bip44"), f.covered())
    }

    @Test fun `turning accounts on is refused when the floor cannot be stored`() {
        val r = Refusing(tmp.newFolder())
        r.prefs.prefsFor("dgb_wallet_seed").seed("wallet_origin", "restored")
        r.prefs.prefsFor("dgb_sync_data").seed("has_synced", true)
        r.rebuild.refuseWrites = true
        val wm = WalletManager(r.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = r.scope)
        assertFalse(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), floor, 1_500_000_000L))
        assertFalse("the setting was written with no floor beside it", r.prefs.prefsFor("dgb_wallet_seed").contains("watched_accounts"))
        assertTrue(AccountScan.sendAllowed(r.ctx, r.scope) { 0 })
    }

    @Test fun `turning accounts on takes back a stale coverage of them, and leaves the other network the date`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().scanFloor(floor)
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))
        val other = WalletScope.legacy(true)
        assertTrue(f.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), floor, 1_500_000_000L))
        assertFalse("an account never watched until now reads as scanned", "coinomi_bip44" in f.covered())
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertEquals(1_500_000_000L, HistoryRebuildOnUpgrade.accountsScanDate(f.ctx, other))
        assertEquals(0L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, other))
        // "I don't remember": no date, so genesis.
        val g = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        assertTrue(g.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 0L, null))
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(g.ctx, other))
        assertFalse(HistoryRebuildOnUpgrade.accountsScanDatePending(g.ctx, other))
        assertFalse(g.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), 5L, 0L))
    }

    @Test fun `a lower floor takes back what was scanned from a higher one`() {
        val f = owed()
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope, floor))
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, floor, f.scope))
        assertEquals(both, f.covered())
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, floor - 1, f.scope))
        assertEquals(emptySet<String>(), f.covered())
        assertFalse(f.sendAllowed())
    }

    // ── the record's other network: a date, not a height ──────────────────

    private val testnet = WalletScope.legacy(true)
    /** A table with checkpoints at 0, 1000 and 2000, 100 days apart. */
    private val day = 86_400L
    private val table: (Long) -> Long = { h -> 1_000_000_000L + 100 * day * (if (h >= 2000) 2 else if (h >= 1000) 1 else 0) }

    /** Enabled on mainnet, on [date]; testnet has synced before. */
    private fun enabledOnMainnet(date: Long?) = AccountScanFixture(tmp.newFolder(), testnet).restoredAndSynced().also { f ->
        f.writeCache()
        assertTrue(WalletManager(f.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = WalletScope.legacy(false))
            .addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), floor, date))
    }

    @Test fun `the other network stays owed until its next start turns the date into its own height and scans`() {
        val f = enabledOnMainnet(1_000_000_000L + 150 * day)
        assertTrue(AccountScan.owed(f.ctx, testnet)); assertFalse(f.sendAllowed())
        assertEquals("the date alone covered something", emptySet<String>(), f.firstSync(scanStart = 0L, walletBirth = 0L))

        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, testnet, table).kind)
        assertEquals("not this network's checkpoint before the date", 1000L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, testnet))
        assertFalse(HistoryRebuildOnUpgrade.accountsScanDatePending(f.ctx, testnet))
        assertEquals(table(1000L), HistoryRebuildOnUpgrade.floorTime(f.ctx, testnet))
        assertEquals(setOf("coinomi_bip44"), f.covered())
    }

    @Test fun `the height for a date is the checkpoint more than a week before it`() {
        fun at(days: Long) = AccountScanPolicy.floorForDate(1_000_000_000L + days * day, table)
        assertEquals(1L, at(-5)); assertEquals(1L, at(7)); assertEquals(1L, at(107)); assertEquals(1000L, at(108))
        assertEquals(1000L, at(207)); assertEquals(2000L, at(208)); assertEquals(2000L, at(90_000))
        assertEquals(null, AccountScanPolicy.floorForDate(1_500_000_000L) { 0L })
        assertEquals(null, AccountScanPolicy.floorForDate(0L, table))
    }

    @Test fun `a date that cannot be converted or read covers nothing, and can still be recovered from`() {
        val unanswered = enabledOnMainnet(1_500_000_000L)
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(unanswered.ctx, 1L, testnet) { 0L }.kind)
        assertFalse(unanswered.sendAllowed())
        assertEquals(1_500_000_000L, HistoryRebuildOnUpgrade.accountsScanDate(unanswered.ctx, testnet))
        assertTrue(unanswered.walletManager(checkpointTime = { 0L }).rebuildFromChainRescan())
        assertEquals("a rebuild covered from a date it could not convert", emptySet<String>(), unanswered.covered())
        assertEquals(emptySet<String>(), unanswered.firstSync(scanStart = 0L, walletBirth = 0L))

        val unreadable = enabledOnMainnet(1_500_000_000L)
        unreadable.rebuild.edit().putString("accounts_scan_date", "?").commit()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(unreadable.ctx, 1L, testnet, table).kind)
        assertFalse(unreadable.sendAllowed())
        assertTrue(unreadable.walletManager().rebuildFromChainRescan())
        assertEquals("not from genesis", 1L, HistoryRebuildOnUpgrade.floorHint(unreadable.ctx, testnet))
        assertEquals(setOf("coinomi_bip44"), unreadable.covered())
    }

    @Test fun `an account turned on later whose date and floor are gone is never covered from the wallet's birth`() {
        val f = enabledOnMainnet(1_500_000_000L)
        f.rebuild.edit().clear().commit(); f.sync.edit().clear().commit(); SavedTransactionsStore.delete(f.ctx, testnet)
        assertFalse("precondition: nothing stored", AccountScan.hasStoredSyncState(f.ctx, testnet))
        assertEquals(emptySet<String>(), f.firstSync())
        assertFalse(f.sendAllowed())
        assertTrue(f.walletManager().rebuildFromChainRescan())
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, testnet))
    }

    @Test fun `the rebuild for accounts on the other network honours the earlier date`() {
        val f = enabledOnMainnet(1_000_000_000L + 150 * day)
        assertEquals(AccountsRebuild.STARTED, f.walletManager(checkpointTime = table).rebuildForAccounts(2000L))
        assertEquals(1000L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, testnet))
        assertEquals(1000L, HistoryRebuildOnUpgrade.floorHint(f.ctx, testnet))

        val g = enabledOnMainnet(1_500_000_000L)
        assertEquals(AccountsRebuild.NOT_STARTED, g.walletManager(checkpointTime = { 0L }).rebuildForAccounts(2000L))
        assertFalse(g.sendAllowed())
    }

    @Test fun `a floor saved beside a setting that failed does not pass for scanned when it is picked again`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44")
        assertEquals(AccountsRebuild.STARTED, f.walletManager().rebuildForAccounts(floor))
        f.sync.edit().putBoolean("has_synced", true).commit()
        assertTrue("precondition", f.sendAllowed())
        // What adding 49 from an earlier height leaves when the setting's own write fails.
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 5L, f.scope, setOf("coinomi_bip49"), keepOthersWhenLowered = true))
        assertTrue("44 lost its coverage to an add that did not land", f.sendAllowed())

        assertTrue(f.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 5L, 1_500_000_000L))
        assertFalse("the older blocks were never scanned", f.sendAllowed())
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertEquals(AccountsRebuild.STARTED, f.walletManager().rebuildForAccounts(5L))
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(f.sendAllowed())
        // Really scanned now: the same pick again takes nothing back.
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, 5L, f.scope))
        assertTrue(f.sendAllowed())
    }

    @Test fun `a repeat pick with an earlier date reaches the other network too`() {
        val f = enabledOnMainnet(1_000_000_000L + 150 * day)
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, testnet, table).kind)
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue("precondition", f.sendAllowed())
        val main = WalletManager(f.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = WalletScope.legacy(false))
        fun pick(days: Long) = assertTrue(main.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), floor, 1_000_000_000L + days * day))

        pick(150); pick(160)
        assertTrue("a date no earlier than the one scanned took coverage back", f.sendAllowed())
        pick(20)
        assertFalse(f.sendAllowed())
        f.sync.edit().putBoolean("has_synced", true).commit()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, testnet, table).kind)
        assertEquals(1L, HistoryRebuildOnUpgrade.accountsScanFloor(f.ctx, testnet))
        f.reachTip()
        assertTrue(f.sendAllowed())
    }

    @Test fun `a repeat pick that fails on this network changes nothing on the other`() {
        for (date in listOf<Long?>(1_500_000_000L, null)) {
            val r = Refusing(tmp.newFolder())
            r.prefs.prefsFor("dgb_wallet_seed").apply { seed("wallet_origin", "restored"); seed("watched_accounts", mutableSetOf("coinomi_bip44")) }
            val other = r.prefs.prefsFor("dgb_history_rebuild_testnet")
            other.apply { seed("accounts_covered", mutableSetOf("coinomi_bip44")); seed("accounts_scan_floor", floor) }
            r.rebuild.refuseWrites = true
            val before = other.durable.toMap()
            val wm = WalletManager(r.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = r.scope)
            assertFalse(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 5L, date))
            assertEquals(before, other.durable.toMap())
            // The other network's write refused: this network is not written at all.
            r.rebuild.refuseWrites = false
            other.refuseWrites = true
            assertFalse(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44), 5L, date))
            assertEquals("this network was written after the other refused", 0L, HistoryRebuildOnUpgrade.accountsScanFloor(r.ctx, r.scope))
        }
    }

    @Test fun `a lookup that fails part-way through gives no height`() {
        val date = 1_000_000_000L + 150 * day
        val asked = mutableListOf<Long>()
        assertEquals(1000L, AccountScanPolicy.floorForDate(date) { asked += it; table(it) })
        for (i in asked.indices) {
            var n = 0
            assertEquals("lookup $i answered nothing", null, AccountScanPolicy.floorForDate(date) { if (n++ == i) 0L else table(it) })
        }
        val f = enabledOnMainnet(date)
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, testnet) { if (it > 2000L) 0L else table(it) }.kind)
        assertTrue(AccountScan.owed(f.ctx, testnet)); assertFalse(f.sendAllowed())
        assertTrue(HistoryRebuildOnUpgrade.accountsScanDatePending(f.ctx, testnet))
    }

    @Test fun `when the second network's write fails, nothing already covered is lost on the first`() {
        for (date in listOf<Long?>(1_500_000_000L, null)) {
            val r = Refusing(tmp.newFolder())
            r.prefs.prefsFor("dgb_wallet_seed").apply { seed("wallet_origin", "restored"); seed("watched_accounts", mutableSetOf("coinomi_bip44")) }
            val other = r.prefs.prefsFor("dgb_history_rebuild_testnet")
            for (p in listOf(other, r.rebuild)) p.apply { seed("accounts_covered", mutableSetOf("coinomi_bip44")); seed("accounts_scan_floor", floor) }
            for (n in listOf("dgb_sync_data", "dgb_sync_data_testnet")) r.prefs.prefsFor(n).seed("has_synced", true)
            r.rebuild.refuseWrites = true
            val wm = WalletManager(r.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = r.scope)

            assertFalse(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), 5L, date))

            for (c in listOf(r.ctx, r.nextProcess())) for (s in listOf(r.scope, testnet)) {
                assertEquals(setOf("coinomi_bip44"), HistoryRebuildOnUpgrade.accountsCovered(c, s))
                assertTrue("the answer was 'not added' and a network stopped sending", AccountScan.sendAllowed(c, s) { 1 })
            }
            // The same when only the setting's own write fails.
            r.rebuild.refuseWrites = false
            r.prefs.refuseWritesTo("dgb_wallet_seed")
            assertFalse(wm.addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP49), 5L, date))
            for (s in listOf(r.scope, testnet)) assertTrue(AccountScan.sendAllowed(r.ctx, s) { 1 })
        }
    }

    // ── a send that is not settled ────────────────────────────────────────

    @Test fun `the rebuild for accounts waits for a send that is not settled, up to the cap`() {
        val f = owed().pendingSend().also { it.writeCache() }
        assertEquals(AccountsRebuild.SENDS_PENDING, f.walletManager(nowMs = 1_000L).rebuildForAccounts(floor))
        assertTrue("the saved copy of the send is gone", f.sync.contains("saved_transactions") || SavedTransactionsStore.exists(f.ctx, f.scope))
        assertTrue("the record of the send is gone", app.aroundtheblock.wallet.core.OutgoingTxStore(f.ctx, f.scope).pendingTxids().isNotEmpty())
        assertFalse(f.sendAllowed())
        assertEquals(AccountsRebuild.STARTED,
            f.walletManager(nowMs = 1_000L + HistoryRebuildOnUpgrade.DEFER_CAP_MS).rebuildForAccounts(floor))
        assertEquals(both, f.covered())
    }

    @Test fun `the record of another wallet goes even when the sync data cannot be cleared`() {
        val r = Refusing(tmp.newFolder())
        r.rebuild.apply { seed("accounts_covered", mutableSetOf("coinomi_bip44")) }
        r.prefs.prefsFor("dgb_sync_data").apply { seed("has_synced", true); refuseWrites = true }
        val wm = WalletManager(r.ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), scope = r.scope)
        assertTrue(wm.clearSyncData(keepSendEvidence = false))
        assertFalse(r.rebuild.durable.containsKey("accounts_covered"))

        r.rebuild.seed("accounts_covered", mutableSetOf("coinomi_bip44"))
        r.rebuild.refuseWrites = true
        r.prefs.prefsFor("dgb_sync_data").refuseWrites = false
        assertFalse("a drop that did not land was taken for done", wm.clearSyncData(keepSendEvidence = false))
        assertEquals(setOf("coinomi_bip44"), r.rebuild.durable["accounts_covered"])
    }

    @Test fun `a restore or a create over a record that cannot be dropped is refused before anything is made`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))
        io.mockk.mockkObject(HistoryRebuildOnUpgrade)
        try {
            every { HistoryRebuildOnUpgrade.dropAccountsCovered(any(), any()) } returns false
            val wm = restoringWalletManager(f)
            assertFalse(wm.recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(setOf(WatchedAccount.COINOMI_BIP44))))
            assertFalse(wm.createWallet(phrase))
        } finally {
            io.mockk.unmockkObject(HistoryRebuildOnUpgrade)
        }
        assertFalse(f.record.contains("encrypted_seed_v2"))
        assertFalse(f.record.contains("watched_accounts"))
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
        assertFalse(AccountScan.sendAllowed(r.ctx, r.scope) { 3 })
        assertTrue(AccountScan.owed(r.nextProcess(), r.scope))
        assertFalse(AccountScan.sendAllowed(r.nextProcess(), r.scope) { 3 })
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

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(r.ctx, 1L, r.scope) { 5L }

        assertEquals("a rebuild ran on an arming the file never took", HistoryRebuildOnUpgrade.OutcomeKind.NOT_NEEDED, outcome.kind)
        assertEquals(true, r.prefs.prefsFor("dgb_sync_data").durable["has_synced"])
        assertFalse("this process reads the rerun as armed", HistoryRebuildOnUpgrade.isInProgress(r.ctx, r.scope))
        for (c in listOf(r.ctx, r.nextProcess())) {
            assertTrue(AccountScan.owed(c, r.scope))
            assertFalse(AccountScan.sendAllowed(c, r.scope) { 3 })
        }
    }

    // ── per wallet and per network ────────────────────────────────────────

    @Test fun `the two values are one wallet's on one network`() {
        val other = WalletScope("0123456789abcdef", true)
        val f = AccountScanFixture(tmp.newFolder(), other)
        assertTrue(HistoryRebuildOnUpgrade.setAccountsScanFloor(f.ctx, floor, other))
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, other))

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
        checkpointTimeNative = { 1_400_000_000L + it },
        releaseDatabaseKey = { true },
        scope = f.scope,
    )

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test fun `a restore with the choice covers the network restored on, and only that one`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertTrue(restoringWalletManager(f).recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49))))

        assertEquals(both, f.covered())
        assertEquals(emptySet<String>(), HistoryRebuildOnUpgrade.accountsCovered(f.ctx, WalletScope.legacy(true)))
        assertFalse(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `another wallet's record does not reach the next wallet in the same stores`() {
        val f = owed()
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))

        // A create (or a restore without the choice) over the same wallet slot starts the cache over.
        assertTrue(restoringWalletManager(f).recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.UPGRADE_ROW))

        assertFalse(f.rebuild.contains("accounts_covered"))
        assertFalse(f.rebuild.contains("accounts_scan_floor"))
    }

    // ── a network's first sync ────────────────────────────────────────────

    private fun AccountScanFixture.firstSync(
        wasSynced: Boolean = false, savedTip: Long = 0L, scanStart: Long = 21_500_000L, walletBirth: Long = 21_500_000L, loaded: Int = 3,
    ) = AccountScan.coverAtFirstSync(ctx, wasSynced, savedTip, scanStart, walletBirth, scope) { loaded }

    @Test fun `a first sync from birth with nothing stored covers the accounts`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44", "coinomi_bip49")
        assertFalse("a send before the first sync recorded what it covers", f.sendAllowed())
        assertEquals(both, f.firstSync())
        assertEquals(both, f.covered())
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(f.sendAllowed())
    }

    @Test fun `a first sync covers only the trees the wallet in memory was opened with`() {
        for ((loaded, expected) in listOf(0 to emptySet(), 1 to setOf("coinomi_bip44"), 2 to setOf("coinomi_bip49"), 3 to both)) {
            val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44", "coinomi_bip49")
            assertEquals("loaded $loaded", expected, f.firstSync(loaded = loaded))
            assertEquals(expected, f.covered())
            f.reachTip()
            assertEquals(loaded == 3, f.sendAllowed(loaded))
        }
        // A native library that cannot answer covers nothing.
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44")
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, false, 0L, 0L, 0L, f.scope) { throw UnsatisfiedLinkError() })
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope) { throw UnsatisfiedLinkError() })
    }

    @Test fun `setting added, rebuild refused, sync restarted in the same process - nothing is covered and no send starts`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().also { it.sync.edit().clear().commit() }
        assertTrue(f.walletManager().addWatchedAccounts(setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49), floor, 1_500_000_000L))
        assertEquals(AccountsRebuild.NOT_STARTED, f.walletManager(stopSync = { error("the session did not stop") }).rebuildForAccounts(floor))

        assertEquals(emptySet<String>(), f.firstSync(scanStart = 0L, walletBirth = 0L, loaded = 0))
        f.sync.edit().putBoolean("has_synced", true).commit()

        assertFalse(f.sendAllowed(0))
        assertEquals(HistoryRebuildOnUpgrade.OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope) { 5L }.kind)
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(f.sendAllowed(3))
    }

    @Test fun `a wallet in memory without the trees cannot send, whatever the records say`() {
        val f = owed()
        assertTrue(HistoryRebuildOnUpgrade.coverAccounts(f.ctx, both, f.scope))
        for (loaded in 0..2) assertFalse("loaded $loaded", f.sendAllowed(loaded))
        assertTrue(f.sendAllowed(3))
    }

    @Test fun `a sync that resumes covers nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip44")
        assertEquals(emptySet<String>(), f.firstSync(wasSynced = true))
        assertEquals(emptySet<String>(), f.firstSync(savedTip = 24_000_000L))
        // Stored state the sync start has not read yet is still stored state.
        f.sync.edit().putBoolean("has_synced", true).commit()
        assertEquals(emptySet<String>(), f.firstSync())
        assertEquals(emptySet<String>(), f.covered())
    }

    @Test fun `a first sync with a stored floor covers only when the scan really begins at or below it`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip49").scanFloor(floor)
        val lowered = mutableListOf<Long>()
        assertTrue(AccountScan.carryFloorAtFirstSync(f.ctx, false, 0L, f.scope) { lowered += it; true })
        assertEquals(listOf(floor), lowered)
        assertEquals("carrying the floor is not covering", emptySet<String>(), f.covered())

        assertEquals("the header anchor is above the floor", emptySet<String>(), f.firstSync(scanStart = floor, walletBirth = floor + 1))
        assertEquals("a higher start is stored", emptySet<String>(), f.firstSync(scanStart = floor + 1, walletBirth = floor))
        assertFalse(f.sendAllowed())
        assertEquals(setOf("coinomi_bip49"), f.firstSync(scanStart = floor, walletBirth = floor))
    }

    @Test fun `with no floor, a first sync that begins above the wallet's birth covers nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).watch("coinomi_bip49")
        assertEquals(emptySet<String>(), f.firstSync(scanStart = 21_500_001L, walletBirth = 21_500_000L))
        assertEquals(setOf("coinomi_bip49"), f.firstSync(scanStart = 21_000_000L, walletBirth = 21_500_000L))
    }

    @Test fun `a wallet with no account tree writes nothing at its first sync, and asks nothing native`() {
        val f = AccountScanFixture(tmp.newFolder())
        assertEquals(emptySet<String>(), AccountScan.coverAtFirstSync(f.ctx, false, 0L, 0L, 0L, f.scope) { error("asked") })
        assertFalse(AccountScan.carryFloorAtFirstSync(f.ctx, false, 0L, f.scope) { error("asked") })
        assertTrue(AccountScan.sendAllowed(f.ctx, f.scope) { error("asked") })
        assertTrue(f.rebuild.all.isEmpty())
    }
}
