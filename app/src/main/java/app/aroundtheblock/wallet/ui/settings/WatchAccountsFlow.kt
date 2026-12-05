package app.aroundtheblock.wallet.ui.settings

import app.aroundtheblock.wallet.core.WalletManager.AccountsRebuild
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts

/** What Settings shows about the account trees of the active wallet on this network. */
enum class WatchAccountsRow {
    /** A created wallet, or one whose record does not say how it was made: nothing is offered. */
    HIDDEN,

    /** Restored, not on: the action. */
    OFFER,

    /** On, the scan has not run here: no send starts. */
    OWED,

    /** On, the scan is recorded, the app still runs without the trees: no send starts. */
    RESTART,

    /** On, the scan is running: no send starts. */
    LOOKING,

    /** On, scanned to the tip. */
    ON,

    /** The setting or the scan record cannot be read: no send starts. */
    UNREADABLE,
    ;

    /** The date flow may start from here. */
    val canStart: Boolean get() = this == OFFER || this == OWED || this == ON
}

/** [wait] is why sends are refused ([AccountScan.sendWait]); it decides first, so a refused wallet always shows a reason. */
fun watchAccountsRow(
    restored: Boolean,
    watched: WatchedAccounts.Read,
    wait: AccountScan.SendWait?,
): WatchAccountsRow = when {
    watched is WatchedAccounts.Read.Unreadable || wait == AccountScan.SendWait.UNREADABLE -> WatchAccountsRow.UNREADABLE
    wait == AccountScan.SendWait.SCAN_OWED -> WatchAccountsRow.OWED
    wait == AccountScan.SendWait.RESTART -> WatchAccountsRow.RESTART
    wait == AccountScan.SendWait.SEARCHING -> WatchAccountsRow.LOOKING
    watched is WatchedAccounts.Read.Known && watched.accounts.isEmpty() ->
        if (restored) WatchAccountsRow.OFFER else WatchAccountsRow.HIDDEN
    else -> WatchAccountsRow.ON
}

/** How one run of the enable flow ended. */
enum class WatchAccountsResult {
    /** The rebuild cleared the old data: the app restarts. */
    STARTED,

    /** The setting's own write failed, or no height could be worked out. */
    NOT_STARTED,

    /** The setting is on and the scan did not start. */
    SCAN_PENDING,

    /** The setting is on and the scan waits for a send that is not settled. */
    SENDS_PENDING,
}

/**
 * The order of design 7.2 after the PIN: the height, the setting (which stores the height and date
 * first), the rebuild. It answers NOT_STARTED only when what decides sending reads as it did before.
 */
class WatchAccountsFlow(
    private val heightFor: (dateSecs: Long) -> Long?,
    private val add: (accounts: Set<WatchedAccount>, height: Long, dateSecs: Long?) -> Boolean,
    private val rebuild: (height: Long) -> AccountsRebuild,
    /** The setting and what is recorded as scanned. */
    private val recorded: () -> Any?,
) {
    /** [dateSecs] null is "I don't remember": the scan starts at the first block. */
    fun run(dateSecs: Long?): WatchAccountsResult {
        val before = read()
        val height = if (dateSecs == null) 0L else heightFor(dateSecs) ?: return WatchAccountsResult.NOT_STARTED
        val added = try { add(WatchedAccount.entries.toSet(), height, dateSecs) } catch (e: Exception) { false }
        if (!added) {
            return if (before != null && read() == before) WatchAccountsResult.NOT_STARTED else WatchAccountsResult.SCAN_PENDING
        }
        return when (try { rebuild(height) } catch (e: Exception) { AccountsRebuild.NOT_STARTED }) {
            AccountsRebuild.STARTED -> WatchAccountsResult.STARTED
            AccountsRebuild.NOT_STARTED -> WatchAccountsResult.SCAN_PENDING
            AccountsRebuild.SENDS_PENDING -> WatchAccountsResult.SENDS_PENDING
        }
    }

    private fun read(): Any? = try { recorded() } catch (e: Exception) { null }
}
