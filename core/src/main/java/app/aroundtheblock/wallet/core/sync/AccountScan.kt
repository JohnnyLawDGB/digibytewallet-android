package app.aroundtheblock.wallet.core.sync

import android.content.Context
import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.SendGate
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
        /** A date is stored and not yet converted to this network's floor, readable or not. */
        val datePending: Boolean = false,
        /** An account was turned on after the restore: the wallet's birth says nothing about its floor. */
        val addedLater: Boolean = false,
        /** This network has reached the tip since its history was last started over (a rebuild drops the mark). */
        val reachedTip: Boolean = false,
    ) {
        /** The accounts the record names; none when it names none or cannot be read (the wallet then opens with its three trees). */
        val watchedKnown: Set<WatchedAccount> get() = (watched as? WatchedAccounts.Read.Known)?.accounts ?: emptySet()

        val owed: Boolean get() = AccountScanPolicy.owed(hasStoredSyncState, watchedKnown, covered)

        /** False when `watched_accounts` is there and cannot be read: never taken for "none". */
        val settingReadable: Boolean get() = watched !is WatchedAccounts.Read.Unreadable

        val allCovered: Boolean get() = covered.containsAll(watchedKnown)

        /** [loadedBits]: the `BR_WALLET_ACCOUNT_*` bits the wallet in memory was opened with; asked only when something is watched. */
        fun sendAllowed(loadedBits: () -> Int): Boolean = AccountScanPolicy.sendAllowed(
            owed, settingReadable, allCovered,
            treesLoaded = watchedKnown.isEmpty() || WatchedAccount.bits(watchedKnown).let { (loadedBits() and it) == it },
            searched = watchedKnown.isEmpty() || reachedTip,
        )

        val rescanCover: AccountScanPolicy.RescanCover
            get() = AccountScanPolicy.rescanCover(hasStoredSyncState, watchedKnown, covered, scanFloor, datePending, addedLater)
    }

    private val NOTHING_WATCHED = State(WatchedAccounts.Read.Known(emptySet()), emptySet(), 0L, false)

    fun state(context: Context, scope: WalletScope = ActiveWallet.scope(context)): State {
        val record = context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)
        val watched = WatchedAccounts.read(record)
        // Nearly every wallet: nothing watched, so nothing else is read.
        if (watched is WatchedAccounts.Read.Known && watched.accounts.isEmpty()) return NOTHING_WATCHED
        return State(
            watched = watched,
            covered = WatchedAccount.known(HistoryRebuildOnUpgrade.accountsCovered(context, scope)),
            scanFloor = HistoryRebuildOnUpgrade.accountsScanFloor(context, scope),
            hasStoredSyncState = hasStoredSyncState(context, scope),
            datePending = HistoryRebuildOnUpgrade.accountsScanDatePending(context, scope),
            addedLater = record.contains(WatchedAccounts.ADDED_LATER_KEY),
            reachedTip = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE)
                .getBoolean("has_synced", false),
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

    /** Why [sendAllowed] refuses, for a screen to say. */
    enum class SendWait {
        /** The setting, or the scan record, cannot be read. */
        UNREADABLE,

        /** A watched account's scan has not run on this network. */
        SCAN_OWED,

        /** The scan is recorded, but the wallet in memory was opened without one of its trees. */
        RESTART,

        /** The scan is running: the history has not reached the tip since it was started over. */
        SEARCHING,
    }

    /** The reason no spend may start now, or null when one may: [sendAllowed]'s rule, with the reason kept. */
    fun sendWait(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        loadedBits: () -> Int = { NativeBridge.walletAccounts() },
    ): SendWait? {
        val scan = try { state(context, scope) } catch (e: Throwable) { return SendWait.UNREADABLE }
        return when {
            !scan.settingReadable -> SendWait.UNREADABLE
            scan.owed || !scan.allCovered -> SendWait.SCAN_OWED
            runCatching { scan.sendAllowed(loadedBits) }.getOrDefault(false) -> null
            runCatching { scan.copy(reachedTip = true).sendAllowed(loadedBits) }.getOrDefault(false) -> SendWait.SEARCHING
            else -> SendWait.RESTART
        }
    }

    fun owed(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = state(context, scope).owed

    /**
     * Whether a spend-class action (DGB, DigiDollar and DigiAsset sends, the sweep, recovery moves) may
     * start for this wallet on this network: [AccountScanPolicy.sendAllowed]. Refused while a scan is
     * owed, while the setting is there and cannot be read, while a watched account is not recorded as
     * scanned, while the wallet in memory was opened without one of the account trees the setting names,
     * while the scan has not reached the tip,
     * and when any of that cannot be read. Asked before the credential prompt (the app's
     * `SpendAuth.authorizeSpend`) and before anything is built from the wallet's coins
     * ([SpendPreflight.completed]).
     */
    fun sendAllowed(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        loadedBits: () -> Int = { NativeBridge.walletAccounts() },
    ): Boolean = try {
        state(context, scope).sendAllowed(loadedBits)
    } catch (e: Throwable) {   // a native library that cannot answer is an Error, and a refusal too
        runCatching { android.util.Log.w(TAG, "account scan state could not be read; no send starts", e) }
        false
    }

    /**
     * Put [sendAllowed] for the process's active wallet in front of every spend built from the wallet's
     * coins ([SpendPreflight]), and behind it the wallet's send gate (TX-QUEUE: one send at a time, and
     * none before the history is complete; [SendGate]), asked only when the scan allows. Called once at
     * process start, before anything can send.
     */
    fun installSendGate(
        context: Context,
        sendGateOpen: () -> Boolean = { SendGate.read() is SendGate.State.Open },
        loadedBits: () -> Int = { NativeBridge.walletAccounts() },
    ) {
        val app = context.applicationContext ?: context
        SpendPreflight.installSendGate { sendAllowed(app, loadedBits = loadedBits) && sendGateOpen() }
        // TX-QUEUE PR 8: a cancel asks the account scan only; the send gate waits on the send it replaces.
        SpendPreflight.installCancelGate { sendAllowed(app, loadedBits = loadedBits) }
    }

    /**
     * Called by a rebuild BEFORE it clears anything: the accounts (stored names) the scan it starts
     * covers, or null when the rebuild must not start. [lowerFloorTo] carries the rebuild's floor down
     * to the given height and answers whether the scan then reaches it.
     *
     * A missing floor is reached only from genesis. The clears would remove the evidence that a scan is
     * owed (the stored state), so [AccountScanPolicy.GENESIS_FLOOR] is stored first; when that does not
     * land the rebuild must not start. A floor that is stored but could not be carried down covers
     * nothing: it stays stored, and a later start scans from it. The same for a date that could not be
     * converted ([convertDate]); one that cannot be read is replaced by the genesis floor, as a missing one.
     */
    fun coveredByRebuild(
        context: Context,
        scope: WalletScope,
        convertDate: () -> Boolean = { HistoryRebuildOnUpgrade.convertAccountsScanDate(context, scope) },
        lowerFloorTo: (Long) -> Boolean,
    ): Set<String>? {
        if (state(context, scope).rescanCover == AccountScanPolicy.RescanCover.NEEDS_DATE && !convertDate()) {
            if (HistoryRebuildOnUpgrade.accountsScanDate(context, scope) != null) return emptySet()
            if (!HistoryRebuildOnUpgrade.setAccountsScanFloor(context, AccountScanPolicy.GENESIS_FLOOR, scope, settlesDate = true)) return null
        }
        val scan = state(context, scope)
        val names = WatchedAccount.storedNames(scan.watchedKnown)
        return when (scan.rescanCover) {
            AccountScanPolicy.RescanCover.NOTHING_WATCHED, AccountScanPolicy.RescanCover.NEEDS_DATE -> emptySet()
            AccountScanPolicy.RescanCover.ALREADY_COVERED -> names
            AccountScanPolicy.RescanCover.NEEDS_FLOOR -> if (lowerFloorTo(scan.scanFloor)) names else emptySet()
            AccountScanPolicy.RescanCover.FROM_BIRTH, AccountScanPolicy.RescanCover.NOT_COVERED -> when {
                !HistoryRebuildOnUpgrade.setAccountsScanFloor(context, AccountScanPolicy.GENESIS_FLOOR, scope) -> null
                lowerFloorTo(AccountScanPolicy.GENESIS_FLOOR) -> names
                else -> emptySet()
            }
        }
    }

    /**
     * A sync is starting. When it is this network's first with nothing stored, carry a stored account
     * floor into the pending floor, so the sync start's own floor step can apply it. Call it before that
     * step. Returns whether a floor was carried. Never throws.
     */
    fun carryFloorAtFirstSync(
        context: Context,
        wasSynced: Boolean,
        savedTip: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        lowerFloorTo: (Long) -> Boolean = { HistoryRebuildOnUpgrade.lowerFloorReaching(context, it, scope) },
    ): Boolean = try {
        val scan = if (wasSynced || savedTip > 0L) null else state(context, scope)
        scan != null && scan.rescanCover == AccountScanPolicy.RescanCover.NEEDS_FLOOR &&
            !scan.hasStoredSyncState && lowerFloorTo(scan.scanFloor)
    } catch (e: Throwable) {
        runCatching { android.util.Log.w(TAG, "first sync: the account floor was not carried", e) }
        false
    }

    /**
     * Record the account trees a network's first sync covers. Call it once the sync start has settled
     * where the scan begins ([scanStart], and [walletBirth] the loaded wallet's header anchor). An
     * account is covered only when all of this holds; otherwise nothing is written for it, sends stay
     * refused, and the next start scans from the stored floor:
     *  - nothing is stored for this network ([wasSynced] false, no saved tip, no store);
     *  - the wallet in memory was opened with its tree ([loadedBits]). The setting alone proves nothing:
     *    it can be added while a wallet with three trees is loaded;
     *  - the scan really begins at or below its floor ([AccountScanPolicy.firstSyncReaches]).
     * Returns what was covered. Never throws.
     */
    fun coverAtFirstSync(
        context: Context,
        wasSynced: Boolean,
        savedTip: Long,
        scanStart: Long,
        walletBirth: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        loadedBits: () -> Int = { NativeBridge.walletAccounts() },
    ): Set<String> = try {
        val scan = if (wasSynced || savedTip > 0L) null else state(context, scope)
        val firstSync = scan != null && !scan.hasStoredSyncState &&
            (scan.rescanCover == AccountScanPolicy.RescanCover.NEEDS_FLOOR || scan.rescanCover == AccountScanPolicy.RescanCover.FROM_BIRTH) &&
            AccountScanPolicy.firstSyncReaches(scanStart, walletBirth, scan.scanFloor)
        if (scan == null || !firstSync) {
            emptySet()
        } else {
            val bits = loadedBits()
            val names = WatchedAccount.storedNames(scan.watchedKnown.filterTo(LinkedHashSet()) { (bits and it.bit) != 0 })
            if (names.isNotEmpty() && HistoryRebuildOnUpgrade.coverAccounts(context, names, scope, scan.scanFloor)) names else emptySet()
        }
    } catch (e: Throwable) {
        runCatching { android.util.Log.w(TAG, "first sync: the account scan record was not written", e) }
        emptySet()
    }
}
