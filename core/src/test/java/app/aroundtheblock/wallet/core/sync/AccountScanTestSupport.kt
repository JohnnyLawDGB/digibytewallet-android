package app.aroundtheblock.wallet.core.sync

import android.content.Context
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockk
import java.io.File

/** One wallet on one network, as the account-scan tests set it up (NATIVE-FOREIGN-FAMILIES). */
internal class AccountScanFixture(filesDir: File, val scope: WalletScope = WalletScope.legacy(false)) {
    val ctx: Context = fakeContext().also { every { it.filesDir } returns filesDir }

    private val net = if (scope.testnet) "_testnet" else ""
    private val wallet = if (scope.isLegacy) "" else "_${scope.walletId}"

    val record get() = ctx.getSharedPreferences("dgb_wallet_seed$wallet", Context.MODE_PRIVATE)
    val rebuild get() = ctx.getSharedPreferences("dgb_history_rebuild$wallet$net", Context.MODE_PRIVATE)
    val sync get() = ctx.getSharedPreferences("dgb_sync_data$wallet$net", Context.MODE_PRIVATE)

    /** A restored wallet that reached the tip on this network before any account tree was on. */
    fun restoredAndSynced() = apply {
        record.edit().putString("wallet_origin", "restored").putString("encrypted_seed_v2", "00").putString("seed_fingerprint_v2", "me").commit()
        sync.edit().putBoolean("has_synced", true).commit()
        rebuild.edit().putBoolean("done", true).commit()
    }

    /** The setting, as the enable flow's commit leaves it. */
    fun watch(vararg names: String) = apply { record.edit().putStringSet("watched_accounts", names.toMutableSet()).commit() }

    /** The scan has reached the tip on this network. */
    fun reachTip() = apply { sync.edit().putBoolean("has_synced", true).commit() }

    fun scanFloor(height: Long) = apply { rebuild.edit().putLong("accounts_scan_floor", height).commit() }

    /** A recorded send of the wallet's own that is not settled, as the send path leaves it. */
    fun pendingSend() = apply { OutgoingTxStore(ctx, scope).record("aa".repeat(32), 1L, 1L, "dgb1qto") }

    /** [AccountScan.sendAllowed] with a wallet in memory that was opened with [loaded]. */
    fun sendAllowed(loaded: Int = 3): Boolean = AccountScan.sendAllowed(ctx, scope) { loaded }

    fun covered(): Set<String> = HistoryRebuildOnUpgrade.accountsCovered(ctx, scope)

    /** One confirmed record at height 21,000,000, framing only: a cache the wallet could load. */
    fun writeCache() {
        sync.edit().putString("saved_transactions", "01000000" + "02000000" + "406f4001" + "80e0b862" + "abcd").commit()
    }

    /** [checkpointTime]: the compiled table's lookup. [nowMs]: the clock. */
    fun walletManager(
        stopSync: () -> Unit = { },
        checkpointTime: (Long) -> Long = { 1_400_000_000L + it },
        nowMs: Long = 1L,
    ) = WalletManager(
        context = ctx,
        keyStoreManager = mockk(relaxed = true),
        utxoManager = mockk(relaxed = true),
        dataEraser = mockk(relaxed = true),
        quiesceNative = { },
        stopSyncForRebuild = stopSync,
        walletSends = app.aroundtheblock.wallet.core.send.FakeWalletSends(),
        scope = scope,
        checkpointTimeNative = checkpointTime,
        nowMs = { nowMs },
    )
}
