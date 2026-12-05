package app.aroundtheblock.wallet.core.sync

import app.aroundtheblock.wallet.core.wallets.WatchedAccount

/**
 * The rules for "has this network's history been scanned with these account trees"
 * (NATIVE-FOREIGN-FAMILIES, design 8.2). Pure: the stores are read by [AccountScan].
 *
 * `watched_accounts` is per wallet; the chain data is per wallet and network; and the rebuild that
 * scans a synced wallet's old blocks for a new tree can fail after the setting was written. So a
 * second value, `accounts_covered`, records the accounts this network's stored history was scanned
 * with from a floor, and "owed" is computed from the two: nothing is stored that a crash could leave
 * out of step.
 */
object AccountScanPolicy {

    /** The lowest floor that can be stored (0 means "none"): a scan from here reaches every block. */
    const val GENESIS_FLOOR = 1L

    /** The floor for a chosen height: genesis (0, "I don't remember") is [GENESIS_FLOOR]; null for a negative height. */
    fun floorForHeight(height: Long): Long? = when {
        height < 0L -> null
        height == 0L -> GENESIS_FLOOR
        else -> height
    }

    /**
     * Whether a first sync that starts at [scanStart] on a chain anchored at [walletBirth] reaches the
     * accounts' floor. A filter start below the anchor is clamped up to it, so the higher of the two is
     * where the scan really begins. With no floor stored, birth is the floor.
     */
    fun firstSyncReaches(scanStart: Long, walletBirth: Long, scanFloor: Long): Boolean {
        if (scanStart < 0L || walletBirth < 0L) return false
        return maxOf(scanStart, walletBirth) <= (if (scanFloor > 0L) scanFloor else walletBirth)
    }

    /**
     * A scan is owed when this network has stored sync state and an account the wallet watches is
     * not among the ones that state was scanned with. With nothing stored nothing is owed: the first
     * sync starts at the wallet's birth and matches every tree the wallet opens with.
     */
    fun owed(hasStoredSyncState: Boolean, watched: Set<WatchedAccount>, covered: Set<WatchedAccount>): Boolean =
        hasStoredSyncState && !covered.containsAll(watched)

    /**
     * No spend-class action starts while a scan is owed: the wallet has the trees on and reads as
     * synced, so its balance and its coin set may lack the older coins, and a send would be built on
     * an incomplete set.
     *
     * Nor while the setting cannot be read ([settingReadable] false): the wallet is then open with its
     * own three trees and does not know whether it has more. "Cannot be read" is never "none".
     *
     * Nor while an account the wallet watches is not recorded as scanned ([allCovered] false), stored
     * state or not: a first sync that did not record it may have started above the account's floor.
     *
     * Nor while the wallet in memory was not opened with every account the setting names ([treesLoaded]
     * false): it does not see those coins, whatever the records say.
     *
     * Nor while the scan has not reached the tip ([searched] false): the older coins may still be missing.
     */
    fun sendAllowed(
        owed: Boolean,
        settingReadable: Boolean = true,
        allCovered: Boolean = true,
        treesLoaded: Boolean = true,
        searched: Boolean = true,
    ): Boolean = settingReadable && !owed && allCovered && treesLoaded && searched

    /** An owed scan, or a setting that cannot be read, is "history not complete", whatever the sync says. */
    fun historyComplete(owed: Boolean, syncedToTip: Boolean, settingReadable: Boolean = true): Boolean =
        settingReadable && !owed && syncedToTip

    /** The three moments `accounts_covered` is written (design 8.2). */
    enum class CoverEvent {
        /** A restore, for the network restored on: the first scan starts at the chosen date with every tree. */
        RESTORE,

        /** A rebuild has cleared this network's cache, with the scan floor carried down first. */
        REBUILD_CLEARED,

        /** A network's first sync starts from the wallet's birth with nothing stored. */
        FIRST_SYNC_FROM_BIRTH,
    }

    /** `accounts_covered` after [event]: what it held plus what the wallet watches. Never fewer. */
    @Suppress("UNUSED_PARAMETER")
    fun coveredAfter(event: CoverEvent, watched: Set<WatchedAccount>, covered: Set<WatchedAccount> = emptySet()): Set<WatchedAccount> =
        covered + watched

    /** What a clear-and-rescan started now does for the accounts the wallet watches. */
    enum class RescanCover {
        /** Nothing is watched. */
        NOTHING_WATCHED,

        /** Every watched account is already covered; the rescan keeps that. */
        ALREADY_COVERED,

        /** A scan floor is stored for the accounts: the rescan covers them only once its floor is carried down to it. */
        NEEDS_FLOOR,

        /**
         * A date is stored and not yet converted to a height on this network (or cannot be read): nothing
         * is covered until it is ([HistoryRebuildOnUpgrade.convertAccountsScanDate]).
         */
        NEEDS_DATE,

        /**
         * No floor and no date, nothing stored for this network, and no account was turned on later: its
         * first sync. These accounts came with the restore, and that sync covers them when it
         * really starts at the wallet's birth ([AccountScan.coverAtFirstSync]). A rebuild does not.
         */
        FROM_BIRTH,

        /**
         * Stored state, an account not covered, and no floor to scan from. A missing floor is reached
         * only from genesis: a rebuild that clears this state first stores [GENESIS_FLOOR] and scans from
         * there. Nothing is run by itself at a start. Until then sends stay refused.
         */
        NOT_COVERED,
    }

    fun rescanCover(
        hasStoredSyncState: Boolean,
        watched: Set<WatchedAccount>,
        covered: Set<WatchedAccount>,
        scanFloor: Long,
        datePending: Boolean = false,
        addedLater: Boolean = false,
    ): RescanCover = when {
        watched.isEmpty() -> RescanCover.NOTHING_WATCHED
        covered.containsAll(watched) -> RescanCover.ALREADY_COVERED
        datePending -> RescanCover.NEEDS_DATE
        scanFloor > 0L -> RescanCover.NEEDS_FLOOR
        !hasStoredSyncState && !addedLater -> RescanCover.FROM_BIRTH
        else -> RescanCover.NOT_COVERED
    }

    /**
     * The floor for a date ([dateSecs], unix seconds) on the network whose checkpoint table
     * [checkpointTimeAtOrBelow] answers from: the highest checkpoint more than a week older than the
     * date, as the core picks a wallet's birth (BRRecoveryBirthCheckpointHeight), or genesis when every
     * checkpoint is later. Null when the table does not answer. Heights are searched by halving: the
     * tables' times rise with height.
     */
    fun floorForDate(dateSecs: Long, checkpointTimeAtOrBelow: (Long) -> Long): Long? {
        val genesisTime = checkpointTimeAtOrBelow(GENESIS_FLOOR)
        if (dateSecs <= 0L || genesisTime <= 0L) return null
        val before = dateSecs - WEEK_SECS
        if (genesisTime >= before) return GENESIS_FLOOR
        // The highest height whose checkpoint is old enough, then the first height of that checkpoint.
        var lo = GENESIS_FLOOR
        var hi = MAX_HEIGHT
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            val t = checkpointTimeAtOrBelow(mid)
            if (t <= 0L) return null   // no answer is not "old enough"
            if (t < before) lo = mid else hi = mid - 1
        }
        val time = checkpointTimeAtOrBelow(lo)
        if (time <= 0L) return null
        var first = GENESIS_FLOOR
        while (first < lo) {
            val mid = first + (lo - first) / 2
            val t = checkpointTimeAtOrBelow(mid)
            if (t <= 0L) return null
            if (t >= time) lo = mid else first = mid + 1
        }
        return first
    }

    private const val WEEK_SECS = 7L * 24 * 60 * 60
    private const val MAX_HEIGHT = 0x7ffffffeL
}
