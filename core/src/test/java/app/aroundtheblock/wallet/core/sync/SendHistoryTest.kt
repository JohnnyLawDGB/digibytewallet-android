package app.aroundtheblock.wallet.core.sync

import android.util.Log
import io.mockk.every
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

/**
 * TX-QUEUE D5 (PR 4): when Android says a wallet's history is complete, which opens the core's send gate
 * (closed in a new wallet object since TX-CORE-4). Conflict C8: an owed account scan counts as history
 * NOT complete, at load and at the tip.
 */
class SendHistoryTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
    }

    @After fun tearDown() {
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        unmockkStatic(Log::class)
    }

    // ── the rules ─────────────────────────────────────────────────────────

    private fun load(
        keyPresent: Boolean = true, keyOn: Boolean = true, hasSynced: Boolean = true, hasCheckpoint: Boolean = true,
        loadedWhole: Boolean = true, clears: Boolean = false, scanClear: Boolean = true,
    ) = SendHistory.atLoad(keyPresent, keyOn, hasSynced, hasCheckpoint, loadedWhole, clears, scanClear)

    @Test fun `a saved answer with a whole checkpoint is restored at load`() {
        assertEquals(SendHistory.LoadDecision(arm = true), load())
    }

    @Test fun `no checkpoint, a short one, or a key that says off - the gate stays closed`() {
        assertFalse(load(hasCheckpoint = false).arm)
        assertFalse(load(loadedWhole = false).arm)
        assertFalse(load(keyOn = false).arm)
    }

    @Test fun `a short or missing checkpoint removes the key`() {
        assertEquals(SendHistory.LoadDecision(arm = false, removeKey = true), load(clears = true))
        assertEquals(SendHistory.LoadDecision(arm = false, removeKey = false), load(keyPresent = false, clears = true))
    }

    @Test fun `first start after the update - a synced wallet can send at once, one that never synced waits`() {
        assertEquals(SendHistory.LoadDecision(arm = true, writeKey = true), load(keyPresent = false, keyOn = false))
        assertEquals(SendHistory.LoadDecision(arm = false), load(keyPresent = false, keyOn = false, hasSynced = false))
        assertEquals("never written for a wallet whose checkpoint is gone",
            SendHistory.LoadDecision(arm = false), load(keyPresent = false, keyOn = false, hasCheckpoint = false))
    }

    @Test fun `C8 - an owed account scan keeps the history incomplete at load and at the tip`() {
        assertFalse(load(scanClear = false).arm)
        assertEquals("the first-start key is still written: it is about the transactions, the scan is asked each time",
            SendHistory.LoadDecision(arm = false, writeKey = true), load(keyPresent = false, keyOn = false, scanClear = false))
        assertFalse(SendHistory.mayMarkCompleteAtTip(atTip = true, hasSynced = true, accountScanClear = false))
    }

    @Test fun `at the tip only with has_synced committed`() {
        assertTrue(SendHistory.mayMarkCompleteAtTip(atTip = true, hasSynced = true, accountScanClear = true))
        assertFalse(SendHistory.mayMarkCompleteAtTip(atTip = false, hasSynced = true, accountScanClear = true))
        assertFalse(SendHistory.mayMarkCompleteAtTip(atTip = true, hasSynced = false, accountScanClear = true))
    }

    // ── wired over a wallet's stores (C8, with the account-scan fixture) ──

    @Test fun `an owed families account scan - nothing arms, at load or at the tip`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced().watch("coinomi_bip44", "coinomi_bip49").scanFloor(20_000_000L)
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        assertTrue("precondition: the scan is owed", AccountScan.owed(f.ctx, f.scope))
        assertFalse(SendHistory.accountScanClear(f.ctx, f.scope))
        var sets = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = false, scope = f.scope) { sets++; true })
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { sets++; true })
        assertEquals("the native flag was set for a wallet whose account scan is owed", 0, sets)
    }

    @Test fun `with no account watched the saved answer arms, and the tip writes the key`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        assertTrue(SendHistory.accountScanClear(f.ctx, f.scope))
        var sets = 0
        assertFalse("no key yet and... has_synced: the first start writes it", f.sync.contains(SendHistory.KEY))
        assertTrue(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = false, scope = f.scope) { sets++; true })
        assertTrue(f.sync.getBoolean(SendHistory.KEY, false))
        f.sync.edit().remove(SendHistory.KEY).commit()
        assertTrue(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { sets++; true })
        assertTrue("the tip writes the saved answer", f.sync.getBoolean(SendHistory.KEY, false))
        assertEquals(2, sets)
    }

    @Test fun `a bridge that refuses (its rescan) writes no key`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().remove(SendHistory.KEY).commit()
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { false })
        assertFalse(f.sync.contains(SendHistory.KEY))
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { throw UnsatisfiedLinkError("x") })
    }

    @Test fun `the rebuild's clear removes the key`() {
        val src = java.io.File("src/main/java/app/aroundtheblock/wallet/core/sync/HistoryRebuildOnUpgrade.kt").readText()
        val clear = src.substringAfter("fun clearTransactionCacheForRebuild(").substringBefore(".commit()")
        assertTrue(clear.contains(".remove(SendHistory.KEY)"))
    }

    // ── review of PR 4: the flag off in memory wherever the saved history is cleared (design 5.2) ──

    @Test fun `armAtLoad turns the flag off in memory whenever it does not arm - the removed-key branch above all`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        var clears = 0
        var sets = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = true, scope = f.scope, setNative = { sets++; true }, clearNative = { clears++ }))
        assertFalse("the key is removed", f.sync.contains(SendHistory.KEY))
        assertEquals("a wallet object armed earlier keeps its flag on: the gate reads open on a history just declared gone", 1, clears)
        assertEquals(0, sets)
    }

    @Test fun `a rolled-back send still held keeps the flag off at load`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        var clears = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = false, scope = f.scope, setNative = { true }, clearNative = { clears++ },
            rolledBackHeld = true))
        assertEquals(1, clears)
    }

    @Test fun `the rebuild's clear turns the flag off in memory`() {
        var clears = 0
        val before = SendHistory.nativeClear
        SendHistory.nativeClear = { clears++ }
        try {
            val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
            clearTransactionCacheForRebuild(f.ctx, f.scope)
        } finally {
            SendHistory.nativeClear = before
        }
        assertEquals(1, clears)
    }

    @Test fun `D7 place 3 - above the checkpoint limit the flag is set in memory at the tip, never saved`() {
        assertTrue(SendHistory.mayMarkCompleteOverLimit(atTip = true, writerRefusedOverLimit = true, accountScanClear = true))
        assertFalse(SendHistory.mayMarkCompleteOverLimit(atTip = false, writerRefusedOverLimit = true, accountScanClear = true))
        assertFalse(SendHistory.mayMarkCompleteOverLimit(atTip = true, writerRefusedOverLimit = false, accountScanClear = true))
        assertFalse(SendHistory.mayMarkCompleteOverLimit(atTip = true, writerRefusedOverLimit = true, accountScanClear = false))
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().remove(SendHistory.KEY).commit()
        var sets = 0
        assertTrue(SendHistory.armOverLimitAtTip(f.ctx, atTip = true, writerRefusedOverLimit = true, scope = f.scope) { sets++; true })
        assertEquals(1, sets)
        assertFalse("never saved: the wallet waits for its launch scan after a restart", f.sync.contains(SendHistory.KEY))
    }

    @Test fun `D7 - not while an in-flight record is still waiting to be placed`() {
        assertFalse(SendHistory.mayMarkCompleteOverLimit(atTip = true, writerRefusedOverLimit = true, accountScanClear = true, inFlightPending = true))
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        var sets = 0
        assertFalse(SendHistory.armOverLimitAtTip(f.ctx, atTip = true, writerRefusedOverLimit = true, scope = f.scope,
            inFlightPending = true) { sets++; true })
        assertEquals(0, sets)
    }

    /**
     * D7: a wallet above the limit keeps a key written before it went over (`has_synced` never commits again, so
     * the key is never rewritten or removed), beside a checkpoint frozen where the writer last landed. At load the
     * flag stays off; it waits for its launch scan (place 3).
     */
    @Test fun `D7 - a wallet above the limit does not arm at load, whatever an old key says`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        assertFalse(SendHistory.overCheckpointLimit(f.ctx, f.scope))
        f.ctx.getSharedPreferences("dgb_diag", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean(SavedTransactionsCheckpoint.KEY_DIAG_REFUSED, true).commit()
        assertTrue(SendHistory.overCheckpointLimit(f.ctx, f.scope))
        var clears = 0
        var sets = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = false, scope = f.scope, setNative = { sets++; true }, clearNative = { clears++ },
            overCheckpointLimit = SendHistory.overCheckpointLimit(f.ctx, f.scope)))
        assertEquals(0, sets)
        assertEquals(1, clears)
    }

    /**
     * Review 5 of PR 4 (medium): `dgb_diag` has no network suffix, and the legacy wallet uses the same file on
     * both networks. A testnet checkpoint that landed used to clear the mainnet wallet's refusal, so the mainnet
     * wallet above the limit, with no in-flight record left, armed at load from its frozen checkpoint.
     */
    @Test fun `D7 - a testnet checkpoint that lands does not end the mainnet wallet's over-limit state`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        val blob = byteArrayOf(1, 0, 0, 0, 0x42)
        val mainnet = object : app.aroundtheblock.wallet.core.WalletTxPersister.Source {
            override fun transactionCount() = SavedTransactionsCheckpoint.MAX_RECORDS + 1
            override fun serialized(): ByteArray? = null
        }
        val testnet = object : app.aroundtheblock.wallet.core.WalletTxPersister.Source {
            override fun transactionCount() = 1L
            override fun serialized(): ByteArray? = blob
        }
        assertEquals(app.aroundtheblock.wallet.core.WalletTxPersister.Result.REFUSED_OVER_LIMIT,
            app.aroundtheblock.wallet.core.WalletTxPersister(f.ctx, mainnet, scope = f.scope).persistCheckpoint())
        assertTrue(SendHistory.overCheckpointLimit(f.ctx, f.scope))
        val testnetScope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(true)
        assertEquals(app.aroundtheblock.wallet.core.WalletTxPersister.Result.WRITTEN,
            app.aroundtheblock.wallet.core.WalletTxPersister(f.ctx, testnet, scope = testnetScope).persistCheckpoint())
        assertFalse("the testnet wallet is under the limit", SendHistory.overCheckpointLimit(f.ctx, testnetScope))
        assertTrue("the mainnet wallet is still above it", SendHistory.overCheckpointLimit(f.ctx, f.scope))
        var sets = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true,
            checkpointClearsHistory = false, scope = f.scope, setNative = { sets++; true }, clearNative = {},
            overCheckpointLimit = SendHistory.overCheckpointLimit(f.ctx, f.scope)))
        assertEquals(0, sets)
        // And the other way: the mainnet writer landing again does not end the testnet wallet's refusal.
        val testnetOver = object : app.aroundtheblock.wallet.core.WalletTxPersister.Source {
            override fun transactionCount() = SavedTransactionsCheckpoint.MAX_RECORDS + 1
            override fun serialized(): ByteArray? = null
        }
        app.aroundtheblock.wallet.core.WalletTxPersister(f.ctx, testnetOver, scope = testnetScope).persistCheckpoint()
        app.aroundtheblock.wallet.core.WalletTxPersister(f.ctx, testnet, scope = f.scope).persistCheckpoint()
        assertFalse(SendHistory.overCheckpointLimit(f.ctx, f.scope))
        assertTrue(SendHistory.overCheckpointLimit(f.ctx, testnetScope))
    }

    @Test fun `D7 - a stored in-flight record alone says the wallet is above the limit`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        app.aroundtheblock.wallet.core.send.InFlightSend.write(
            f.ctx, app.aroundtheblock.wallet.core.send.InFlightSend.Record("cd".repeat(32), byteArrayOf(1), 1L), f.scope,
        )
        assertTrue(SendHistory.overCheckpointLimit(f.ctx, f.scope))
    }

    /**
     * Review 2 of PR 4 (medium): a wallet that synced and later grew past the limit keeps `has_synced`. The
     * sync loop's "ask again" at the tip (place 2) used to arm it and write the key while its in-flight record
     * still waited to be placed. Place 2 refuses every wallet above the limit; place 3 is its only place.
     */
    @Test fun `D7 - place 2 never arms a wallet above the limit, whatever has_synced says`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().remove(SendHistory.KEY).commit()
        assertTrue("precondition: has_synced committed before it went over", f.sync.getBoolean("has_synced", false))
        app.aroundtheblock.wallet.core.send.InFlightSend.write(
            f.ctx, app.aroundtheblock.wallet.core.send.InFlightSend.Record("cd".repeat(32), byteArrayOf(1), 1L), f.scope,
        )
        var sets = 0
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { sets++; true })
        assertEquals(0, sets)
        assertFalse("no key for a wallet above the limit", f.sync.contains(SendHistory.KEY))
        // The writer's refusal alone says so too.
        app.aroundtheblock.wallet.core.send.InFlightSend.delete(f.ctx, f.scope)
        f.ctx.getSharedPreferences("dgb_diag", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean(SavedTransactionsCheckpoint.KEY_DIAG_REFUSED, true).commit()
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope) { sets++; true })
        assertEquals(0, sets)
    }

    @Test fun `place 2 waits while a rolled-back send is still held, as at load`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        app.aroundtheblock.wallet.core.RolledBackSends(f.sync).add("ef".repeat(32))
        var sets = 0
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope, holds = { true }) { sets++; true })
        assertFalse(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope, holds = { throw UnsatisfiedLinkError("x") }) { sets++; true })
        assertEquals(0, sets)
        assertTrue(SendHistory.armAtTip(f.ctx, f.sync, atTip = true, scope = f.scope, holds = { false }) { sets++; true })
    }

    @Test fun `the sync service arms an over-limit wallet at the tip`() {
        val src = java.io.File("../app/src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText()
        assertTrue(src.contains("lastCheckpointResult == WalletTxPersister.Result.REFUSED_OVER_LIMIT"))
        assertTrue(src.contains("SendHistory.armOverLimitAtTip("))
        // D7: the in-flight record is tended at the tip before the flag, and its placement is asked.
        val arm = src.substringAfter("private fun armSendHistoryOverLimitAtTip()").substringBefore("private fun tendInFlightSend()")
        assertTrue(arm.indexOf("InFlightSend.tend(") in 0 until arm.indexOf("SendHistory.armOverLimitAtTip("))
        assertTrue(arm.contains("inFlightPending = !app.aroundtheblock.wallet.core.send.InFlightSend.mayArmOverLimit("))
        assertTrue("the load-time arm asks whether the wallet is above the limit",
            src.contains("overCheckpointLimit = app.aroundtheblock.wallet.core.sync.SendHistory.overCheckpointLimit("))
        // Review 8: anchored on the poll loop and the tip check, not on the exact lines between them (review 7
        // added a comment block there and the old literal match went stale). SendHistoryPollGateTest (app)
        // holds the tending outside every `!hasReachedSynced` branch.
        val poll = src.substringAfter("while (isActive) {")
        val tend = poll.indexOf("tendInFlightSend()")
        assertTrue("each poll tends the record before the tip check",
            tend >= 0 && tend < poll.indexOf("if (!hasReachedSynced || sendHistoryOff)"))
    }

    @Test fun `marks that cannot be read count as held`() {
        val broken = object : android.content.SharedPreferences by FakeSharedPreferences() {
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String> =
                throw ClassCastException("not a set")
        }
        assertTrue("an unreadable mark must keep the gate shut (the refusing side)",
            SendHistory.rolledBackHeld(broken) { false })
    }
}
