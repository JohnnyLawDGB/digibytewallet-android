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

    /**
     * D7: the wallet is above the checkpoint limit, as far as this start can tell: the writer's refusal is the
     * current state on this network ([SavedTransactionsCheckpoint.isRefused], `dgb_diag`), or an in-flight record is
     * stored (only such a wallet writes one). Anything that cannot be read counts as above the limit.
     */
    fun overCheckpointLimit(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = try {
        SavedTransactionsCheckpoint.isRefused(
            context.getSharedPreferences(
                app.aroundtheblock.wallet.core.wallets.WalletStores.prefsName("dgb_diag", scope), Context.MODE_PRIVATE,
            ),
            scope.testnet,
        ) ||
            app.aroundtheblock.wallet.core.send.InFlightSend.file(context, scope).exists()
    } catch (e: Throwable) {
        true
    }

    /**
     * C8: no account scan owed, unsettled or unreadable for [scope]. Anything that cannot be read is "not clear":
     * [AccountScan.sendWait] answers that itself, and a read that throws past it ([sendWait], which a test
     * replaces) is "not clear" as well.
     */
    fun accountScanClear(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        sendWait: () -> AccountScan.SendWait? = { AccountScan.sendWait(context, scope) },
    ): Boolean =
        try {
            sendWait() == null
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
        rolledBackHeld: Boolean = false,
        overCheckpointLimit: Boolean = false,
        clearNative: () -> Unit = { clearInMemory() },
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
        // Off in memory too, wherever it is off at load (design 5.2): this setup may run again on a wallet
        // object that was armed earlier in the session, and a removed key must not leave the gate open.
        // A send the user was told was not sent, still held ("rolled back", 5.6), keeps it off as well.
        // So does a wallet above the checkpoint limit (D7): its checkpoint is frozen where the writer last landed,
        // and its key, if any, was written before that; it waits for its launch scan at every start (place 3).
        if (!d.arm || rolledBackHeld || overCheckpointLimit) {
            clearNative()
            log("history complete stays off at load")
            return false
        }
        return setSafely(setNative)
    }

    /**
     * Place 3 (D7, design 5.2): a wallet above the transaction-checkpoint limit never commits `has_synced` again,
     * and place 2 refuses it whatever an older `has_synced` says ([armAtTip]). Set in memory when [SyncTip.atTip] holds and the checkpoint writer has just
     * refused the wallet's set as over the limit, with no account scan owed, and no in-flight record still
     * waiting to be placed ([inFlightPending], design 5.6 rule 4: the wallet would not yet hold the send the
     * record names). The key is never written: after each launch this wallet waits for its launch scan.
     */
    fun mayMarkCompleteOverLimit(
        atTip: Boolean,
        writerRefusedOverLimit: Boolean,
        accountScanClear: Boolean,
        inFlightPending: Boolean = false,
    ): Boolean = atTip && writerRefusedOverLimit && accountScanClear && !inFlightPending

    /** Place 3, wired. Returns whether the flag is on after the call. Writes nothing. */
    fun armOverLimitAtTip(
        context: Context,
        atTip: Boolean,
        writerRefusedOverLimit: Boolean,
        scope: WalletScope = ActiveWallet.scope(context),
        inFlightPending: Boolean = false,
        setNative: () -> Boolean = { NativeBridge.setSendHistoryComplete() },
    ): Boolean {
        if (!mayMarkCompleteOverLimit(atTip, writerRefusedOverLimit, accountScanClear(context, scope), inFlightPending)) return false
        return setSafely(setNative)
    }

    /**
     * Place 2, wired (and the sync loop's "ask again" while the flag is off). Returns whether the flag was set.
     *
     * Not for a wallet above the checkpoint limit ([overCheckpointLimit]): such a wallet may still carry a
     * `has_synced` committed before it went over (nothing removes it when the writer starts refusing), so this
     * place would arm it, and write the key, while an in-flight record still waits to be placed (D7). Its only
     * place is 3 ([armOverLimitAtTip]). Nor while a send the user was told was not sent is still held
     * ([rolledBackHeld], design 5.6), as at load.
     */
    fun armAtTip(
        context: Context,
        prefs: SharedPreferences,
        atTip: Boolean,
        scope: WalletScope = ActiveWallet.scope(context),
        overCheckpointLimit: Boolean = overCheckpointLimit(context, scope),
        holds: (String) -> Boolean = { app.aroundtheblock.wallet.core.send.HeldTx.mayHold(NativeBridge.heldTransactionHeight(it)) },
        setNative: () -> Boolean = { NativeBridge.setSendHistoryComplete() },
    ): Boolean {
        if (overCheckpointLimit) return false
        if (rolledBackHeld(prefs, holds)) return false
        if (!mayMarkCompleteAtTip(atTip, prefs.getBoolean("has_synced", false), accountScanClear(context, scope))) return false
        val on = setSafely(setNative)
        if (on) prefs.edit().putBoolean(KEY, true).commit()   // place 1 restores it at the next load
        return on
    }

    /**
     * Places 2 and 3, as the sync service asks them at the tip (PR 343 final review): one copy of the order, so
     * it is tested here and not in the service. [atTip] is [SyncTip.atTipNow]. [writerRefusedOverLimit]: this
     * session's last answer of the checkpoint writer was `REFUSED_OVER_LIMIT`.
     *
     *  1. At the tip the in-flight record (design 5.6) is tended as "at the tip" first ([tendAtTip]): offered once
     *     more, and deleted when the wallet still does not take it as its own.
     *  2. A wallet the writer has just refused as over the limit gets place 3 (in memory only), and not while its
     *     record still waits to be placed or its placement is not known ([placement] null).
     *  3. Every other wallet gets place 2, which reads again whether the wallet is over the limit: a record that
     *     step 1 gave up no longer counts.
     *
     * Returns whether the flag is on after the call.
     */
    fun armAtTipTended(
        context: Context,
        prefs: SharedPreferences,
        atTip: Boolean,
        writerRefusedOverLimit: Boolean,
        scope: WalletScope = ActiveWallet.scope(context),
        tendAtTip: () -> Unit = { app.aroundtheblock.wallet.core.send.InFlightSend.tend(context, atTip = true, scope = scope) },
        placement: () -> app.aroundtheblock.wallet.core.send.InFlightSend.Placement? =
            { app.aroundtheblock.wallet.core.send.InFlightSend.knownPlacement(scope) },
        holds: (String) -> Boolean = { app.aroundtheblock.wallet.core.send.HeldTx.mayHold(NativeBridge.heldTransactionHeight(it)) },
        setNative: () -> Boolean = { NativeBridge.setSendHistoryComplete() },
    ): Boolean {
        // Whatever the writer answered: a wallet whose checkpoint is frozen at exactly the limit is written again
        // at the tip, and its pending record must still be given up there (step 1).
        if (atTip) runCatching(tendAtTip)
        if (writerRefusedOverLimit) {
            val known = runCatching(placement).getOrNull()
            return armOverLimitAtTip(
                context = context,
                atTip = atTip,
                writerRefusedOverLimit = true,
                scope = scope,
                inFlightPending = known == null || !app.aroundtheblock.wallet.core.send.InFlightSend.mayArmOverLimit(known),
                setNative = setNative,
            )
        }
        return armAtTip(context, prefs, atTip, scope, holds = holds, setNative = setNative)
    }

    /** A "rolled back" send (design 5.6) the wallet still holds. Anything that cannot be read counts as held. */
    fun rolledBackHeld(prefs: SharedPreferences, holds: (String) -> Boolean): Boolean = try {
        app.aroundtheblock.wallet.core.RolledBackSends(prefs).all().any { runCatching { holds(it) }.getOrDefault(true) }
    } catch (e: Throwable) {
        true
    }

    /** The native clear [clearInMemory] calls; a JVM test replaces it (the library is absent there). */
    @Volatile internal var nativeClear: () -> Unit = { NativeBridge.clearSendHistoryComplete() }

    /**
     * Turns the flag off in memory; the key goes with the store it lives in. Never throws. Called wherever
     * the saved transactions are cleared while a wallet object may be loaded (design 5.2): [armAtLoad] when
     * it does not arm, the rebuild's clear ([clearTransactionCacheForRebuild]), `WalletManager.clearSyncData`.
     */
    fun clearInMemory(clearNative: () -> Unit = nativeClear) {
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
