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
     */
    fun sendAllowed(owed: Boolean, settingReadable: Boolean = true): Boolean = settingReadable && !owed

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

        /** No floor is stored and nothing is stored for this network: a scan from the wallet's birth covers them. */
        FROM_BIRTH,

        /**
         * Stored state, an account not covered, and no floor to scan from (should not happen: the floor
         * is written before the setting). Never covered from a guessed height; sends stay refused.
         */
        NOT_COVERED,
    }

    fun rescanCover(
        hasStoredSyncState: Boolean,
        watched: Set<WatchedAccount>,
        covered: Set<WatchedAccount>,
        scanFloor: Long,
    ): RescanCover = when {
        watched.isEmpty() -> RescanCover.NOTHING_WATCHED
        covered.containsAll(watched) -> RescanCover.ALREADY_COVERED
        scanFloor > 0L -> RescanCover.NEEDS_FLOOR
        !hasStoredSyncState -> RescanCover.FROM_BIRTH
        else -> RescanCover.NOT_COVERED
    }
}
