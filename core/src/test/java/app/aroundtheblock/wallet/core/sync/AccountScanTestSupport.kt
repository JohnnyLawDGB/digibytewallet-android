package app.aroundtheblock.wallet.core.sync

import android.content.Context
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
        record.edit().putString("wallet_origin", "restored").putString("encrypted_seed_v2", "00").commit()
        sync.edit().putBoolean("has_synced", true).commit()
        rebuild.edit().putBoolean("done", true).commit()
    }

    /** The setting, as the enable flow's commit leaves it. */
    fun watch(vararg names: String) = apply { record.edit().putStringSet("watched_accounts", names.toMutableSet()).commit() }

    fun scanFloor(height: Long) = apply { rebuild.edit().putLong("accounts_scan_floor", height).commit() }

    fun covered(): Set<String> = HistoryRebuildOnUpgrade.accountsCovered(ctx, scope)

    /** One confirmed record at height 21,000,000, framing only: a cache the wallet could load. */
    fun writeCache() {
        sync.edit().putString("saved_transactions", "01000000" + "02000000" + "406f4001" + "80e0b862" + "abcd").commit()
    }

    fun walletManager(stopSync: () -> Unit = { }) = WalletManager(
        context = ctx,
        keyStoreManager = mockk(relaxed = true),
        utxoManager = mockk(relaxed = true),
        dataEraser = mockk(relaxed = true),
        quiesceNative = { },
        stopSyncForRebuild = stopSync,
        scope = scope,
    )
}
