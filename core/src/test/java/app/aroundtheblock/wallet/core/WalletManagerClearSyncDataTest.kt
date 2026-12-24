package app.aroundtheblock.wallet.core

import android.content.Context
import app.aroundtheblock.wallet.core.sync.CfScanLedgerStore
import app.aroundtheblock.wallet.core.sync.FilterHeaderStore
import app.aroundtheblock.wallet.core.sync.SavedBlockStore
import app.aroundtheblock.wallet.core.sync.fakeContext
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import org.junit.rules.TemporaryFolder

/**
 * I2 review (MINOR): [WalletManager.clearSyncData] clears the `dgb_sync_data`
 * prefs blob but — before this fix — never deleted the file-backed
 * [SavedBlockStore] window (moved out of that prefs blob by the I2 fix). Left
 * behind, a fresh wallet (`createWallet`/`recoverWallet`) or a
 * seed-fingerprint-mismatch restore (`restoreFromDisk`) — all three call
 * `clearSyncData()` — would silently inherit a DIFFERENT wallet's saved-blocks
 * window from disk.
 *
 * `clearSyncData()` is `internal` (not `private`) specifically so this test can
 * call it directly, mirroring [WalletManagerRescanClearsCfLedgerTest]'s pattern
 * for [WalletManager.rebuildFromChainRescan].
 */
class WalletManagerClearSyncDataTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun walletManager(ctx: Context) = WalletManager(
        context = ctx,
        keyStoreManager = mockk(relaxed = true),
        utxoManager = mockk(relaxed = true),
        dataEraser = mockk(relaxed = true),
        // Keep NativeBridge's System.loadLibrary out of this JVM test.
        quiesceNative = { },
    )

    @Test
    fun clearSyncData_deletesTheFileBackedSavedBlocksWindow() {
        val ctx = fakeContext()
        every { ctx.filesDir } returns tmp.newFolder("files")

        SavedBlockStore.write(ctx, byteArrayOf(1, 2, 3), SavedBlockStore.currentEpoch())
        assertTrue("precondition: a saved-blocks window is persisted", SavedBlockStore.file(ctx).exists())

        walletManager(ctx).clearSyncData(keepSendEvidence = false)

        assertFalse(
            "clearSyncData left the file-backed saved-blocks window on disk — the " +
                "next wallet (fresh create/recover, or a seed-mismatch restore) would " +
                "inherit a DIFFERENT wallet's block window",
            SavedBlockStore.file(ctx).exists(),
        )
    }

    /** STORE-DURABILITY review: a new wallet (create, recover, seed change) must not inherit the previous
     *  wallet's scan ledger or filter-header chain, nor a tmp of either, nor a write snapshotted before. */
    @Test
    fun clearSyncData_deletesTheFilterHeaderChainAndScanLedger() {
        val ctx = fakeContext()
        val dir = tmp.newFolder("files")
        every { ctx.filesDir } returns dir
        val headerEpoch = FilterHeaderStore.currentEpoch()
        val ledgerEpoch = CfScanLedgerStore.currentEpoch()
        FilterHeaderStore.write(ctx, byteArrayOf(1, 2, 3), headerEpoch)
        CfScanLedgerStore.write(ctx, byteArrayOf(4, 5, 6), ledgerEpoch)
        File(dir, "saved_filter_headers.bin.tmp").writeBytes(byteArrayOf(7))
        File(dir, "saved_cf_ledger.bin.tmp").writeBytes(byteArrayOf(8))

        walletManager(ctx).clearSyncData(keepSendEvidence = false)

        for (name in listOf("saved_filter_headers.bin", "saved_filter_headers.bin.tmp", "saved_cf_ledger.bin", "saved_cf_ledger.bin.tmp")) {
            assertFalse("clearSyncData left $name for the next wallet", File(dir, name).exists())
        }
        // Through delete(): an in-flight write snapshotted before the clear is dropped, not resurrected.
        FilterHeaderStore.write(ctx, byteArrayOf(9), headerEpoch)
        CfScanLedgerStore.write(ctx, byteArrayOf(9), ledgerEpoch)
        assertFalse(FilterHeaderStore.file(ctx).exists())
        assertFalse(CfScanLedgerStore.file(ctx).exists())
    }

    /** A create or a restore clears the sync blob; the display currency it used to hold is kept. */
    @Test
    fun clearSyncData_keepsTheDisplayCurrency() {
        val ctx = fakeContext()
        every { ctx.filesDir } returns tmp.newFolder("files")
        val key = app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs.KEY
        ctx.getSharedPreferences("dgb_sync_data", Context.MODE_PRIVATE).edit().putString(key, "EUR").putBoolean("has_synced", true).commit()

        walletManager(ctx).clearSyncData(keepSendEvidence = false)

        assertEquals("EUR", app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs.read(ctx, ""))
        assertFalse(ctx.getSharedPreferences("dgb_sync_data", Context.MODE_PRIVATE).contains("has_synced"))
    }

    /** TX-QUEUE D5 (review of PR 4): the saved "history complete" goes with the file; the flag of a wallet
     *  object still loaded goes off in memory with it. */
    @Test
    fun clearSyncData_turnsHistoryCompleteOffInMemory() {
        val ctx = fakeContext()
        every { ctx.filesDir } returns tmp.newFolder("files")
        var clears = 0
        val before = app.aroundtheblock.wallet.core.sync.SendHistory.nativeClear
        app.aroundtheblock.wallet.core.sync.SendHistory.nativeClear = { clears++ }
        try {
            walletManager(ctx).clearSyncData(keepSendEvidence = false)
        } finally {
            app.aroundtheblock.wallet.core.sync.SendHistory.nativeClear = before
        }
        assertEquals(1, clears)
    }

    /**
     * PR 4 review 5 (low): the "rolled back" marks live in `dgb_sync_data` and go WITH the checkpoint that may
     * hold the marked send. A checkpoint that could not be deleted keeps its marks; one that was deleted takes
     * them along.
     */
    @Test
    fun clearSyncData_keepsTheRolledBackMarksWhileTheCheckpointSurvives() {
        val ctx = fakeContext()
        val dir = tmp.newFolder("files")
        every { ctx.filesDir } returns dir
        val txid = "ab".repeat(32)
        RolledBackSends(ctx.getSharedPreferences("dgb_sync_data", Context.MODE_PRIVATE)).add(txid)
        // A non-empty directory where the checkpoint lives cannot be deleted.
        File(dir, "saved_transactions.bin").apply { mkdirs(); File(this, "kept").writeText("kept") }

        walletManager(ctx).clearSyncData(keepSendEvidence = false)

        assertTrue("precondition: the checkpoint survived", File(dir, "saved_transactions.bin").exists())
        val sync = ctx.getSharedPreferences("dgb_sync_data", Context.MODE_PRIVATE)
        assertEquals("a surviving checkpoint keeps its marks", setOf(txid), RolledBackSends(sync).all())
    }

    @Test
    fun clearSyncData_takesTheMarksWithADeletedCheckpoint() {
        val ctx = fakeContext()
        val dir = tmp.newFolder("files")
        every { ctx.filesDir } returns dir
        val sync = ctx.getSharedPreferences("dgb_sync_data", Context.MODE_PRIVATE)
        RolledBackSends(sync).add("cd".repeat(32))
        File(dir, "saved_transactions.bin").writeBytes(byteArrayOf(1, 0, 0, 0, 7))

        walletManager(ctx).clearSyncData(keepSendEvidence = false)

        assertFalse(File(dir, "saved_transactions.bin").exists())
        assertTrue(RolledBackSends(sync).all().isEmpty())
    }
}
