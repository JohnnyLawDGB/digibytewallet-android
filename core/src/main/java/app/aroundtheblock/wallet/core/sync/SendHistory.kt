package app.aroundtheblock.wallet.core.sync

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope

/**
 * TX-QUEUE, "history first" (D5, design 5.2): the send gate is closed in a new wallet object (TX-CORE-4)
 * until the platform says the wallet's history is complete. This is the one place Android says so.
 *
 * - **Where it is said.** At load, from the saved key [KEY] (`dgb_sync_data`), when a transaction
 *   checkpoint exists and loaded whole; and at the tip ([SyncTip.atTip]) once `has_synced` is committed.
 *   The peer manager never says so: it reports "synced" when the headers arrive.
 * - **What also keeps it off (C8).** An account scan that is owed or not settled
 *   ([AccountScan.sendWait] not null): the wallet's history then lacks the coins of the account trees it
 *   watches, so it is not complete, whatever the transaction checkpoint says. Asked every time.
 * - **The key** is written when the flag is set at the tip (with `has_synced` already committed, so the key
 *   is never on without it; written there and not with `has_synced` itself, because one of the two sites
 *   that commit `has_synced` does not yet ask [SyncTip.atTip]), and removed wherever the saved transactions
 *   are cleared: the whole `dgb_sync_data` file (create, restore, the crash-loop breaker), the rebuild's
 *   clear ([clearTransactionCacheForRebuild]), and a start that finds the checkpoint short or missing.
 *
 * Every decision is a pure function below, so the rules are tested without a device.
 */
object SendHistory {
    private const val TAG = "SendHistory"

    /** In `dgb_sync_data`: the history was complete when `has_synced` was last committed. */
    const val KEY = "send_history_complete"

    data class LoadDecision(
        /** Set "history complete" on the wallet in memory now. */
        val arm: Boolean,
        /** Write [KEY] on (the first start after the update, for a wallet that was synced). */
        val writeKey: Boolean = false,
        /** Remove [KEY]: the saved transactions are short or missing. */
        val removeKey: Boolean = false,
    )

    /**
     * Place 1 of design 5.2. [checkpointClearsHistory]: the start found the transaction checkpoint short
     * or missing (`TRANSACTION_CHECKPOINT_SHORT`, `MISSING_TRANSACTION_CHECKPOINT`); the other reset
     * reasons keep the transactions and do not clear the key.
     */
    fun atLoad(
        keyPresent: Boolean,
        keyOn: Boolean,
        hasSynced: Boolean,
        hasCheckpoint: Boolean,
        loadedWhole: Boolean,
        checkpointClearsHistory: Boolean,
        accountScanClear: Boolean,
    ): LoadDecision = when {
        checkpointClearsHistory -> LoadDecision(arm = false, removeKey = keyPresent)
        !hasCheckpoint || !loadedWhole -> LoadDecision(arm = false)
        keyPresent -> LoadDecision(arm = keyOn && accountScanClear)
        // First start after the update: a wallet that was synced, with its checkpoint loaded whole, can send at
        // once. One that never synced waits for the tip.
        hasSynced -> LoadDecision(arm = accountScanClear, writeKey = true)
        else -> LoadDecision(arm = false)
    }

    /** Places 2 and 3: at the tip, with `has_synced` committed and no account scan owed. */
    fun mayMarkCompleteAtTip(atTip: Boolean, hasSynced: Boolean, accountScanClear: Boolean): Boolean =
        atTip && hasSynced && accountScanClear

    /** C8: no account scan owed, unsettled or unreadable for [scope]. Anything that cannot be read is "not clear". */
    fun accountScanClear(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean =
        try {
            AccountScan.sendWait(context, scope) == null
        } catch (e: Throwable) {
            false
        }

    /**
     * Place 1, wired: decides, writes or removes the key, and sets the flag when [atLoad] says so.
     * Returns whether the flag was set.
     */
    fun armAtLoad(
        context: Context,
        prefs: SharedPreferences,
        hasCheckpoint: Boolean,
        loadedWhole: Boolean,
        checkpointClearsHistory: Boolean,
        scope: WalletScope = ActiveWallet.scope(context),
        setNative: () -> Boolean = { NativeBridge.setSendHistoryComplete() },
    ): Boolean {
        val d = atLoad(
            keyPresent = prefs.contains(KEY),
            keyOn = prefs.getBoolean(KEY, false),
            hasSynced = prefs.getBoolean("has_synced", false),
            hasCheckpoint = hasCheckpoint,
            loadedWhole = loadedWhole,
            checkpointClearsHistory = checkpointClearsHistory,
            accountScanClear = accountScanClear(context, scope),
        )
        if (d.removeKey) prefs.edit().remove(KEY).commit()
        if (d.writeKey) prefs.edit().putBoolean(KEY, true).commit()
        if (!d.arm) {
            log("history complete stays off at load")
            return false
        }
        return setSafely(setNative)
    }

    /** Places 2 and 3, wired. Returns whether the flag is on after the call. */
    fun armAtTip(
        context: Context,
        prefs: SharedPreferences,
        atTip: Boolean,
        scope: WalletScope = ActiveWallet.scope(context),
        setNative: () -> Boolean = { NativeBridge.setSendHistoryComplete() },
    ): Boolean {
        if (!mayMarkCompleteAtTip(atTip, prefs.getBoolean("has_synced", false), accountScanClear(context, scope))) return false
        val on = setSafely(setNative)
        if (on) prefs.edit().putBoolean(KEY, true).commit()   // place 1 restores it at the next load
        return on
    }

    /** Turns the flag off in memory; the key goes with the store it lives in. Never throws. */
    fun clearInMemory(clearNative: () -> Unit = { NativeBridge.clearSendHistoryComplete() }) {
        try { clearNative() } catch (e: Throwable) { log("history complete not cleared in memory (${e.javaClass.simpleName})") }
    }

    private fun setSafely(setNative: () -> Boolean): Boolean = try {
        setNative().also { log(if (it) "history complete: sends may start" else "history complete refused by the bridge") }
    } catch (e: Throwable) {
        log("history complete not set (${e.javaClass.simpleName})")
        false
    }

    private fun log(msg: String) { runCatching { android.util.Log.i(TAG, msg) } }
}
