package app.aroundtheblock.wallet.core.sync

import android.util.Log
import app.aroundtheblock.wallet.core.send.InFlightSend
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

    // ── PR 343 final review: the tip, as the sync service asks it (armAtTipTended) ──

    /** A wallet that never takes the record's send as its own: its coins are not known, at any height. */
    private val neverTakes = object : app.aroundtheblock.wallet.core.send.InFlightSend.Native {
        override fun heldHeight(txid: String) = app.aroundtheblock.wallet.core.send.HeldTx.NOT_HELD
        override fun place(signedTx: ByteArray, timestampSec: Long) = 1
        override fun verifiedMark() = 1_000L
    }

    /**
     * The checkpoint is frozen at exactly the record limit: the in-flight record cannot be appended at the load, so
     * it is PENDING, and the wallet never takes its send (place answers 1). The wallet built from that checkpoint
     * holds exactly the limit, so the writer answers WRITTEN at the tip, not REFUSED_OVER_LIMIT. Before the fix the
     * "at the tip" pass ran only after a refusal: the record was never given up, the file kept the wallet "over the
     * limit", places 1 and 2 refused for good, and place 3 never ran. The way out was a rebuild from chain.
     */
    @Test fun `a pending record over a checkpoint frozen at the limit is given up at the tip, and the gate opens`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().remove(SendHistory.KEY).commit()
        val record = InFlightSend.Record("cd".repeat(32), byteArrayOf(1, 2, 3), 1L)
        assertTrue(InFlightSend.write(f.ctx, record, f.scope))
        InFlightSend.walletBuilt(f.scope)
        assertEquals(InFlightSend.Placement.PENDING, InFlightSend.noteLoaded(f.ctx, f.scope, neverTakes))
        var sets = 0
        fun atTheTip(atTip: Boolean) = SendHistory.armAtTipTended(
            f.ctx, f.sync, atTip = atTip, writerRefusedOverLimit = false, scope = f.scope,
            tendAtTip = { InFlightSend.tend(f.ctx, atTip = true, scope = f.scope, native = neverTakes) },
            holds = { false },
        ) { sets++; true }

        // Every poll below the tip: offered again, kept, and the gate stays closed.
        assertEquals(InFlightSend.Tended.STILL_PENDING, InFlightSend.tend(f.ctx, atTip = false, scope = f.scope, native = neverTakes))
        assertFalse(atTheTip(atTip = false))
        assertTrue("below the tip the record is kept", InFlightSend.file(f.ctx, f.scope).exists())
        assertEquals(0, sets)

        // At the tip, with the writer answering WRITTEN: the record is given up and place 2 arms.
        assertTrue("the gate opens at the tip", atTheTip(atTip = true))
        assertFalse("the record the wallet never took is deleted at the tip", InFlightSend.file(f.ctx, f.scope).exists())
        assertFalse(SendHistory.overCheckpointLimit(f.ctx, f.scope))
        assertTrue("place 2 writes the saved answer", f.sync.getBoolean(SendHistory.KEY, false))
        assertEquals(1, sets)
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
        // The order (tend at the tip, then place 3 or place 2) is one function here, armAtTipTended, tested above;
        // the service only passes the tip and the writer's last answer (SendStartupWiringGateTest holds that).
        assertTrue(src.contains("app.aroundtheblock.wallet.core.sync.SendHistory.armAtTipTended("))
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

    /** Place 3 through the one copy of the order: tended at the tip first, and never while the record waits. */
    @Test fun `over the limit the record is tended at the tip, and the flag waits for a record not yet placed`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        var tends = 0
        var sets = 0
        fun arm(atTip: Boolean, placement: InFlightSend.Placement?) = SendHistory.armAtTipTended(
            f.ctx, f.sync, atTip = atTip, writerRefusedOverLimit = true, scope = f.scope,
            tendAtTip = { tends++ }, placement = { placement },
        ) { sets++; true }
        assertFalse("not at the tip: nothing", arm(atTip = false, placement = InFlightSend.Placement.NONE))
        assertEquals("the record is not tended as \"at the tip\" below the tip", 0, tends)
        assertFalse("a record still waiting to be placed", arm(atTip = true, placement = InFlightSend.Placement.PENDING))
        assertFalse("a placement not known for the wallet object loaded now", arm(atTip = true, placement = null))
        assertEquals(0, sets)
        assertTrue(arm(atTip = true, placement = InFlightSend.Placement.PLACED))
        assertTrue(arm(atTip = true, placement = InFlightSend.Placement.NONE))
        assertEquals("tended at the tip each time, before the flag", 4, tends)
        assertEquals(2, sets)
        assertFalse("place 3 never writes the key", f.sync.contains(SendHistory.KEY))
        // A placement that cannot be read counts as waiting.
        assertFalse(SendHistory.armAtTipTended(f.ctx, f.sync, atTip = true, writerRefusedOverLimit = true, scope = f.scope,
            tendAtTip = { }, placement = { error("x") }) { sets++; true })
        // A tending pass that throws does not stop the decision, and does not open the gate by itself.
        assertFalse(SendHistory.armAtTipTended(f.ctx, f.sync, atTip = true, writerRefusedOverLimit = true, scope = f.scope,
            tendAtTip = { error("x") }, placement = { InFlightSend.Placement.PENDING }) { sets++; true })
        assertEquals(2, sets)
    }

    /** Finding 6: what cannot be read is the refusing side. Returning the other answer left every test green. */
    @Test fun `a wallet whose stores cannot be read is over the limit, and its account scan is not clear`() {
        val broken = io.mockk.mockk<android.content.Context>(relaxed = true)
        every { broken.getSharedPreferences(any(), any()) } throws IllegalStateException("storage unavailable")
        every { broken.applicationContext } returns broken
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        assertTrue("unreadable: counted as above the limit (place 1 and 2 refuse)", SendHistory.overCheckpointLimit(broken, scope))
        assertFalse("unreadable: an account scan may be owed", SendHistory.accountScanClear(broken, scope))
        assertFalse("a read that throws past the scan's own handling is not clear either",
            SendHistory.accountScanClear(broken, scope) { throw IllegalStateException("unreadable") })
        assertTrue("and a scan that answers \"nothing owed\" is clear", SendHistory.accountScanClear(broken, scope) { null })
        assertFalse(SendHistory.accountScanClear(broken, scope) { AccountScan.SendWait.SCAN_OWED })
        // And so nothing arms on it.
        var sets = 0
        val prefs = FakeSharedPreferences().also { it.edit().putBoolean("has_synced", true).putBoolean(SendHistory.KEY, true).commit() }
        assertFalse(SendHistory.armAtLoad(broken, prefs, hasCheckpoint = true, loadedWhole = true, checkpointClearsHistory = false,
            scope = scope, clearNative = {}, setNative = { sets++; true }))
        assertFalse(SendHistory.armAtTip(broken, prefs, atTip = true, scope = scope, holds = { false }) { sets++; true })
        assertEquals(0, sets)
    }

    /** Finding 6, THE one that matters: a short or missing checkpoint REMOVES the key, in memory and on disk. */
    @Test fun `a start that finds the checkpoint short or missing removes the saved answer and arms nothing`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        var sets = 0
        var clears = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true, checkpointClearsHistory = true,
            scope = f.scope, clearNative = { clears++ }, setNative = { sets++; true }))
        assertFalse("the key must not survive the rebuild that follows: a later start mid-rebuild would arm at load",
            f.sync.contains(SendHistory.KEY))
        assertEquals(0, sets)
        assertEquals("and the flag is turned off in memory", 1, clears)
        // The start after it (the rebuild still running, has_synced removed by the reset): nothing arms at load.
        f.sync.edit().remove("has_synced").commit()
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true, checkpointClearsHistory = false,
            scope = f.scope, clearNative = { clears++ }, setNative = { sets++; true }))
        assertEquals(0, sets)
        // Had the key survived (checkpointClearsHistory wrongly false at the first start), that start WOULD arm:
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        assertTrue("this is the failure the removal prevents",
            SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = true, checkpointClearsHistory = false,
                scope = f.scope, clearNative = { clears++ }, setNative = { sets++; true }))
    }

    /** A load that was not whole never arms from the saved key, whatever the key says. */
    @Test fun `a checkpoint that did not load whole does not arm at load`() {
        val f = AccountScanFixture(tmp.newFolder()).restoredAndSynced()
        f.sync.edit().putBoolean(SendHistory.KEY, true).commit()
        var sets = 0
        assertFalse(SendHistory.armAtLoad(f.ctx, f.sync, hasCheckpoint = true, loadedWhole = false, checkpointClearsHistory = false,
            scope = f.scope, clearNative = {}, setNative = { sets++; true }))
        assertEquals(0, sets)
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
