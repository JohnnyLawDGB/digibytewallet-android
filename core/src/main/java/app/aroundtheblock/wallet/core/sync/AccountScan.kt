package app.aroundtheblock.wallet.core.sync

import android.content.Context
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts

/**
 * The stores behind [AccountScanPolicy] (NATIVE-FOREIGN-FAMILIES, design 8.2), for one wallet on one
 * network: `watched_accounts` in the wallet's seed record, `accounts_covered` and
 * `accounts_scan_floor` in its `dgb_history_rebuild` prefs, and whether the network has stored sync
 * state. Every name resolves through [WalletStores] and the scope given; the default scope is the
 * process's active wallet.
 */
object AccountScan {
    private const val TAG = "AccountScan"

    data class State(
        val watched: WatchedAccounts.Read,
        val covered: Set<WatchedAccount>,
        val scanFloor: Long,
        val hasStoredSyncState: Boolean,
    ) {
        /** The accounts the record names; none when it names none or cannot be read (the wallet then opens with its three trees). */
        val watchedKnown: Set<WatchedAccount> get() = (watched as? WatchedAccounts.Read.Known)?.accounts ?: emptySet()

        val owed: Boolean get() = AccountScanPolicy.owed(hasStoredSyncState, watchedKnown, covered)

        /** False when `watched_accounts` is there and cannot be read: never taken for "none". */
        val settingReadable: Boolean get() = watched !is WatchedAccounts.Read.Unreadable

        val sendAllowed: Boolean get() = AccountScanPolicy.sendAllowed(owed, settingReadable)

        val rescanCover: AccountScanPolicy.RescanCover
            get() = AccountScanPolicy.rescanCover(hasStoredSyncState, watchedKnown, covered, scanFloor)
    }

    private val NOTHING_WATCHED = State(WatchedAccounts.Read.Known(emptySet()), emptySet(), 0L, false)

    fun state(context: Context, scope: WalletScope = ActiveWallet.scope(context)): State {
        val watched = WatchedAccounts.read(
            context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE),
        )
        // Nearly every wallet: nothing watched, so nothing else is read.
        if (watched is WatchedAccounts.Read.Known && watched.accounts.isEmpty()) return NOTHING_WATCHED
        return State(
            watched = watched,
            covered = WatchedAccount.known(HistoryRebuildOnUpgrade.accountsCovered(context, scope)),
            scanFloor = HistoryRebuildOnUpgrade.accountsScanFloor(context, scope),
            hasStoredSyncState = hasStoredSyncState(context, scope),
        )
    }

    /**
     * This network holds sync state for the wallet: it has reached the tip before, or a block window,
     * a filter-header chain, a scan ledger or a transaction cache is on disk. Whatever of that exists
     * was matched against the address set of its time.
     */
    fun hasStoredSyncState(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean {
        val sync = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE)
        if (sync.getBoolean("has_synced", false)) return true
        // The keys the stores lived under before they moved to files; one still there is stored state.
        if (sync.contains("saved_transactions") || sync.contains("saved_blocks") || sync.contains("saved_filter_headers")) return true
        return listOf(
            SavedBlockStore.file(context, scope), SavedTransactionsStore.file(context, scope),
            FilterHeaderStore.file(context, scope), CfScanLedgerStore.file(context, scope),
        ).any { runCatching { it.exists() }.getOrDefault(true) }   // a file that cannot be asked counts as there
    }

    fun owed(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = state(context, scope).owed

    /**
     * Whether a spend-class action (DGB, DigiDollar and DigiAsset sends, the sweep, recovery moves) may
     * start for this wallet on this network: [AccountScanPolicy.sendAllowed]. Refused while a scan is
     * owed, while the setting is there and cannot be read, and when the state cannot be read at all. Asked before the credential prompt (the app's `SpendAuth.authorizeSpend`) and before
     * anything is built from the wallet's coins ([SpendPreflight.completed]).
     */
    fun sendAllowed(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = try {
        state(context, scope).sendAllowed
    } catch (e: Exception) {
        runCatching { android.util.Log.w(TAG, "account scan state could not be read; no send starts", e) }
        false
    }

    /**
     * Put [sendAllowed] for the process's active wallet in front of every spend built from the wallet's
     * coins ([SpendPreflight]). Called once at process start, before anything can send.
     */
    fun installSendGate(context: Context) {
        val app = context.applicationContext ?: context
        SpendPreflight.installSendGate { sendAllowed(app) }
    }

    /**
     * Called by a rebuild BEFORE it clears anything: the accounts (stored names) the scan it starts
     * covers. [lowerFloorTo] carries the rebuild's floor down to the given height and answers whether
     * that landed; when a floor is stored for the accounts and it does not land, nothing is covered.
     */
    fun coveredByRebuild(context: Context, scope: WalletScope, lowerFloorTo: (Long) -> Boolean): Set<String> {
        val scan = state(context, scope)
        val names = WatchedAccount.storedNames(scan.watchedKnown)
        return when (scan.rescanCover) {
            AccountScanPolicy.RescanCover.NOTHING_WATCHED, AccountScanPolicy.RescanCover.NOT_COVERED -> emptySet()
            AccountScanPolicy.RescanCover.ALREADY_COVERED, AccountScanPolicy.RescanCover.FROM_BIRTH -> names
            AccountScanPolicy.RescanCover.NEEDS_FLOOR -> if (lowerFloorTo(scan.scanFloor)) names else emptySet()
        }
    }

    /**
     * A sync is starting. When it is this network's first, from the wallet's birth with nothing stored
     * ([wasSynced] false, no saved tip), the scan it starts matches every tree the wallet opened with:
     * record them covered, carrying a stored account floor into the scan floor first. Call it before
     * the sync start reads the pending floor. Returns what was covered. Never throws.
     */
    fun coverAtFirstSync(
        context: Context,
        wasSynced: Boolean,
        savedTip: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        lowerFloorTo: (Long) -> Boolean = { HistoryRebuildOnUpgrade.lowerFloorTo(context, it, scope) },
    ): Set<String> = try {
        if (WatchedAccounts.read(context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)) is WatchedAccounts.Read.Unreadable) {
            // The wallet is open with its own three trees, so what this sync stores is matched without
            // any account tree: the record that says otherwise is dropped. Once the value can be read
            // again the scan is owed (and no send starts meanwhile, [State.sendAllowed]).
            HistoryRebuildOnUpgrade.dropAccountsCovered(context, scope)
            emptySet()
        } else if (wasSynced || savedTip > 0L) {
            emptySet()
        } else {
            val scan = state(context, scope)
            val names = WatchedAccount.storedNames(scan.watchedKnown)
            val covers = when (scan.rescanCover) {
                AccountScanPolicy.RescanCover.FROM_BIRTH -> true
                // Stored state can only be a store the sync has not read yet; the floor still has to land.
                AccountScanPolicy.RescanCover.NEEDS_FLOOR -> !scan.hasStoredSyncState && lowerFloorTo(scan.scanFloor)
                else -> false
            }
            if (covers && HistoryRebuildOnUpgrade.coverAccounts(context, names, scope)) names else emptySet()
        }
    } catch (e: Exception) {
        runCatching { android.util.Log.w(TAG, "first sync: the account scan record was not written", e) }
        emptySet()
    }
}
