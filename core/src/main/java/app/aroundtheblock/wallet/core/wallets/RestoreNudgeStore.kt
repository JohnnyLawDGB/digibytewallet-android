package app.aroundtheblock.wallet.core.wallets

import android.content.Context

/**
 * Whether one wallet's "restored, but no funds found?" card is closed for good, in that wallet's
 * own `dgb_restore_nudge<net>` store. Per network, as `has_synced` is: the legacy wallet's one seed
 * serves both, and a testnet transaction says nothing about its mainnet coins. Closed by the user's Dismiss, or by the wallet screen the first
 * time the wallet shows a transaction or a balance. Display only: nothing else reads it.
 *
 * The store holds no "restored" marker: that is the seed record's `wallet_origin`
 * (`WalletManager.wasRestored`). Erased with the wallet's other stores ([WalletStores.WALLET_AND_NETWORK_PREFS]).
 */
object RestoreNudgeStore {
    private const val BASE = "dgb_restore_nudge"
    private const val KEY_CLOSED = "closed"

    private fun prefs(context: Context, scope: WalletScope) =
        context.getSharedPreferences(WalletStores.prefsName(BASE, scope), Context.MODE_PRIVATE)

    fun isClosed(context: Context, scope: WalletScope): Boolean = prefs(context, scope).getBoolean(KEY_CLOSED, false)

    /** Closes [scope]'s card for good. True when the write landed (`commit()`). */
    fun close(context: Context, scope: WalletScope): Boolean =
        prefs(context, scope).edit().putBoolean(KEY_CLOSED, true).commit()
}
