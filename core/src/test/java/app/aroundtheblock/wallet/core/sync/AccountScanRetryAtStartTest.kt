package app.aroundtheblock.wallet.core.sync

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.OutcomeKind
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
import java.io.File

/**
 * NATIVE-FOREIGN-FAMILIES, design 8.2: an owed account scan is retried at the next start, by the
 * start-up rebuild runner, before anything loads the transaction cache, from the stored floor, and
 * it asks the user nothing. Owed with no stored floor is never run from a guessed height.
 */
class AccountScanRetryAtStartTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
    }

    @After fun tearDown() {
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        unmockkStatic(Log::class)
    }

    private val floor = 20_000_000L
    private val checkpointTime: (Long) -> Long = { h -> 1_400_000_000L + h }

    private fun owed() = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        .watch("coinomi_bip44", "coinomi_bip49").scanFloor(floor).also { it.writeCache() }

    @Test fun `owed with a floor at start runs the rebuild once, from the floor, and covers the accounts`() {
        val f = owed()
        assertTrue("precondition", AccountScan.owed(f.ctx, f.scope))

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime)

        assertEquals(OutcomeKind.RAN, outcome.kind)
        assertFalse("the cache the smaller address set was matched with is still there", SavedTransactionsStore.exists(f.ctx, f.scope))
        assertFalse(f.sync.contains("saved_transactions"))
        assertFalse("the wallet still reads as synced", f.sync.contains("has_synced"))
        assertEquals(setOf("coinomi_bip44", "coinomi_bip49"), f.covered())
        assertFalse(AccountScan.owed(f.ctx, f.scope))
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(AccountScan.sendAllowed(f.ctx, f.scope) { 3 })
        val state = HistoryRebuildOnUpgrade.readState(f.ctx, f.scope)
        assertTrue(state.done); assertFalse(state.inProgress)
        assertTrue("the scan floor was not carried down to the stored floor: ${state.floorHint}", state.floorHint in 1L..floor)
        assertTrue("the lowered floor is not pending for the sync start", state.floorPending)
        assertTrue("the header anchor was not lowered with it", state.floorTime in 1L..checkpointTime(floor))
    }

    @Test fun `the retry comes before the wallet load reads the cache`() {
        // A process whose start-time evaluation did not run: the wallet load evaluates first.
        val f = owed()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.beforeWalletLoad(f.ctx, 1L, f.scope, checkpointTime).kind)
        assertFalse(HistoryRebuildOnUpgrade.isInProgress(f.ctx, f.scope))
        assertFalse(SavedTransactionsStore.exists(f.ctx, f.scope))

        // And restoreFromDisk asks before it reads (the order WalletManagerHistoryRebuildTest pins).
        val body = File("src/main/java/app/aroundtheblock/wallet/core/WalletManager.kt").readText()
            .substringAfter("fun restoreFromDisk(").substringBefore("\n    fun ")
        val eval = body.indexOf("HistoryRebuildOnUpgrade.beforeWalletLoad(")
        val read = body.indexOf("SavedTransactionsStore.load(context, scope)")
        assertTrue("scanner is blind", eval >= 0 && read >= 0)
        assertTrue(eval < read)
    }

    @Test fun `the runner retries before it asks whether its own one-time rebuild is done`() {
        val evaluate = File("src/main/java/app/aroundtheblock/wallet/core/sync/HistoryRebuildOnUpgrade.kt").readText()
            .substringAfter("private fun evaluate(").substringBefore("private fun accountsForThisRun(")
        val retry = evaluate.indexOf("accountsForThisRun(context, nowMs, scope, checkpointTimeAtOrBelow)")
        val done = evaluate.indexOf("if (state.done) return")
        assertTrue("scanner is blind", retry >= 0 && done >= 0)
        assertTrue("a wallet whose one-time rebuild is done would never be retried", retry < done)
    }

    @Test fun `owed with no floor is never scanned from a guessed height, and stays refused`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44").also { it.writeCache() }
        assertTrue("precondition", AccountScan.owed(f.ctx, f.scope))

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime)

        assertEquals(OutcomeKind.NOT_NEEDED, outcome.kind)
        assertTrue("the cache was cleared for a scan with no floor", f.sync.contains("saved_transactions") || SavedTransactionsStore.exists(f.ctx, f.scope))
        assertTrue(f.sync.getBoolean("has_synced", false))
        assertEquals(emptySet<String>(), f.covered())
        assertEquals(0L, HistoryRebuildOnUpgrade.floorHint(f.ctx, f.scope))
        assertTrue(AccountScan.owed(f.ctx, f.scope))
        assertFalse(AccountScan.sendAllowed(f.ctx, f.scope) { 3 })
    }

    @Test fun `a second start after a successful run does nothing`() {
        val f = owed()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime).kind)
        val after = f.rebuild.all.toMap()

        // The next process: the scan has started and written its own cache.
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        f.writeCache()
        f.sync.edit().putBoolean("has_synced", true).commit()

        assertEquals(OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 2L, f.scope, checkpointTime).kind)
        assertTrue("the second start cleared the cache again", f.sync.contains("saved_transactions") || SavedTransactionsStore.exists(f.ctx, f.scope))
        assertTrue(f.sync.getBoolean("has_synced", false))
        assertEquals("the second start wrote to the rebuild record", after, f.rebuild.all.toMap())
        assertFalse(AccountScan.owed(f.ctx, f.scope))
    }

    @Test fun `one start evaluates once - a wallet load later in the process does not run it again`() {
        val f = owed()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime).kind)
        f.writeCache()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.beforeWalletLoad(f.ctx, 2L, f.scope, checkpointTime).kind)
        assertTrue("the cache this process wrote after the run was cleared", f.sync.contains("saved_transactions"))
    }

    @Test fun `a wallet with no account tree starts exactly as before`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().also { it.writeCache() }
        val before = f.rebuild.all.toMap()

        assertEquals(OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime).kind)

        assertEquals(before, f.rebuild.all.toMap())
        assertTrue(f.sync.contains("saved_transactions") || SavedTransactionsStore.exists(f.ctx, f.scope))
        assertTrue(f.sync.getBoolean("has_synced", false))
    }

    @Test fun `a setting that cannot be read starts no scan`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().scanFloor(floor).also { it.writeCache() }
        f.record.edit().putStringSet("watched_accounts", mutableSetOf("a_later_account")).commit()

        assertEquals(OutcomeKind.NOT_NEEDED, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime).kind)
        assertEquals(emptySet<String>(), f.covered())
        assertTrue(f.sync.getBoolean("has_synced", false))
    }

    @Test fun `when the floor cannot be written nothing is armed, nothing is cleared, and the scan stays owed`() {
        val stores = HashMap<String, android.content.SharedPreferences>()
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getSharedPreferences(any(), any()) } answers {
            val name = firstArg<String>()
            stores.getOrPut(name) { FakeSharedPreferences() }
        }
        every { ctx.applicationContext } returns ctx
        every { ctx.filesDir } returns tmp.newFolder()
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        ctx.getSharedPreferences("dgb_wallet_seed", 0).edit()
            .putString("wallet_origin", "restored").putStringSet("watched_accounts", mutableSetOf("coinomi_bip44")).commit()
        ctx.getSharedPreferences("dgb_sync_data", 0).edit().putBoolean("has_synced", true)
            .putString("saved_transactions", "01000000" + "02000000" + "406f4001" + "80e0b862" + "abcd").commit()
        val rebuild = FakeSharedPreferences().apply {
            edit().putBoolean("done", true).putLong("accounts_scan_floor", floor).commit()
        }
        // From here every write to the rebuild record is refused (the in-memory view still takes it).
        stores["dgb_history_rebuild"] = FailingCommitPrefs(rebuild)

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(ctx, 1L, scope, checkpointTime)

        assertTrue("the cache was cleared although the floor did not land",
            ctx.getSharedPreferences("dgb_sync_data", 0).contains("saved_transactions"))
        assertTrue(ctx.getSharedPreferences("dgb_sync_data", 0).getBoolean("has_synced", false))
        assertEquals(emptySet<String>(), HistoryRebuildOnUpgrade.accountsCovered(ctx, scope))
        assertTrue(AccountScan.owed(ctx, scope))
        assertFalse(AccountScan.sendAllowed(ctx, scope) { 3 })
        assertEquals(OutcomeKind.NOT_NEEDED, outcome.kind)
    }

    @Test fun `when arming is refused after the floor landed, the rerun and the floor are put back`() {
        val ctx = mockk<Context>(relaxed = true)
        val stores = HashMap<String, android.content.SharedPreferences>()
        every { ctx.getSharedPreferences(any(), any()) } answers { stores.getOrPut(firstArg<String>()) { FakeSharedPreferences() } }
        every { ctx.applicationContext } returns ctx
        every { ctx.filesDir } returns tmp.newFolder()
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        stores["dgb_wallet_seed"] = FakeSharedPreferences().apply {
            edit().putString("wallet_origin", "restored").putStringSet("watched_accounts", mutableSetOf("coinomi_bip44")).commit()
        }
        stores["dgb_sync_data"] = FakeSharedPreferences().apply {
            edit().putBoolean("has_synced", true).putString("saved_transactions", "01000000" + "02000000" + "406f4001" + "80e0b862" + "abcd").commit()
        }
        val inner = FakeSharedPreferences().apply { edit().putBoolean("done", true).putLong("accounts_scan_floor", floor).commit() }
        val log = mutableListOf<String>()
        // Only the arming commit is refused; its values stay in memory, as the platform's do.
        stores["dgb_history_rebuild"] = object : android.content.SharedPreferences by inner {
            override fun edit(): android.content.SharedPreferences.Editor {
                val e = inner.edit()
                var arms = false
                return object : android.content.SharedPreferences.Editor by e {
                    override fun putBoolean(key: String, value: Boolean) = apply { if (key == "in_progress" && value) arms = true; e.putBoolean(key, value) }
                    override fun putLong(key: String, value: Long) = apply { e.putLong(key, value) }
                    override fun putStringSet(key: String, values: MutableSet<String>?) = apply { e.putStringSet(key, values) }
                    override fun remove(key: String) = apply { e.remove(key) }
                    override fun commit(): Boolean { e.commit(); log += if (arms) "arm refused" else "landed"; return !arms }
                }
            }
        }

        val outcome = HistoryRebuildOnUpgrade.runAtProcessStart(ctx, 1L, scope, checkpointTime)

        assertEquals("the case did not go floor, arm, disarm", listOf("landed", "arm refused", "landed"), log)
        assertEquals("a rebuild ran on an arming the file never took", OutcomeKind.NOT_NEEDED, outcome.kind)
        val state = HistoryRebuildOnUpgrade.readState(ctx, scope)
        assertTrue(state.done); assertFalse(state.inProgress)
        assertEquals(0L, state.floorHint); assertEquals(0L, state.floorTime); assertFalse(state.floorPending)
        assertTrue(stores.getValue("dgb_sync_data").getBoolean("has_synced", false))
        assertFalse(AccountScan.sendAllowed(ctx, scope) { 3 })
    }

    @Test fun `a send that is not settled defers the retry, up to the cap`() {
        val f = owed().pendingSend()
        val cap = HistoryRebuildOnUpgrade.DEFER_CAP_MS
        for (now in listOf(1_000L, 1_000L + cap - 1)) {
            HistoryRebuildOnUpgrade.resetProcessStateForTest()
            assertEquals(OutcomeKind.DEFERRED, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, now, f.scope, checkpointTime).kind)
            assertTrue("the saved copy of the send is gone", f.sync.contains("saved_transactions") || SavedTransactionsStore.exists(f.ctx, f.scope))
            assertFalse(HistoryRebuildOnUpgrade.isInProgress(f.ctx, f.scope))
            assertEquals(emptySet<String>(), f.covered())
            assertFalse(f.sendAllowed())
        }
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1_000L + cap, f.scope, checkpointTime).kind)
        assertFalse("the search has not reached the tip", f.sendAllowed()); f.reachTip()
        assertTrue(f.sendAllowed())
        assertEquals("the next deferral would start with an expired cap", 0L, HistoryRebuildOnUpgrade.readState(f.ctx, f.scope).deferredSinceMs)
    }

    @Test fun `a one-time rebuild due over an owed scan with no floor goes from genesis, and clears nothing it cannot floor`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44").also { it.writeCache() }
        f.rebuild.edit().putBoolean("done", false).commit()
        assertEquals(OutcomeKind.RAN, HistoryRebuildOnUpgrade.runAtProcessStart(f.ctx, 1L, f.scope, checkpointTime).kind)
        assertEquals(1L, HistoryRebuildOnUpgrade.floorHint(f.ctx, f.scope))
        assertEquals(checkpointTime(1L), HistoryRebuildOnUpgrade.floorTime(f.ctx, f.scope))
        assertEquals(setOf("coinomi_bip44"), f.covered())
    }
}
