package app.aroundtheblock.wallet.ui.wallet

import androidx.annotation.StringRes
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.OutcomeKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the wallet screen says about the one-time history rebuild ([HistoryRebuildOnUpgrade]):
 * a title, or none, and a body.
 */
data class HistoryRebuildNotice(
    val kind: OutcomeKind,
    @StringRes val title: Int?,
    @StringRes val body: Int,
) {
    companion object {
        /**
         * The notice for the rebuild's [outcome] in this process, or null: nothing before the first
         * evaluation, nothing when no rebuild was needed, and nothing for a kind the user has
         * already dismissed in this process ([dismissed]).
         */
        fun of(
            outcome: HistoryRebuildOnUpgrade.Outcome?,
            dismissed: Set<OutcomeKind>,
            accounts: AccountsSearch = AccountsSearch.NONE,
        ): HistoryRebuildNotice? {
            // A wallet with account trees: the rebuild is their search, and its own text says so, for
            // as long as it runs and no longer. The app-update text is not shown for it.
            when (accounts) {
                AccountsSearch.RUNNING -> return HistoryRebuildNotice(
                    OutcomeKind.RAN, R.string.watch_accounts_running, R.string.accounts_search_notice_body,
                ).takeUnless { OutcomeKind.RAN in dismissed }
                // Its search has finished: no rebuild text. A rebuild still waiting for a send keeps its line.
                AccountsSearch.NOT_RUNNING -> if (outcome?.kind == OutcomeKind.RAN) return null
                AccountsSearch.NONE -> Unit
            }
            val kind = outcome?.kind ?: return null
            if (kind in dismissed) return null
            return when (kind) {
                OutcomeKind.RAN -> HistoryRebuildNotice(kind, R.string.history_rebuild_notice_title, R.string.history_rebuild_notice_body)
                OutcomeKind.DEFERRED -> HistoryRebuildNotice(kind, null, R.string.history_rebuild_deferred)
                OutcomeKind.NOT_NEEDED -> null
            }
        }
    }
}

/** The account trees' search, as the wallet screen reads it ([app.aroundtheblock.wallet.core.sync.AccountScan.sendWait]). */
enum class AccountsSearch {
    /** No account tree is watched (or that cannot be read): the rebuild notice is as before. */
    NONE,

    /** The search is running: sending waits for it. */
    RUNNING,

    /** Account trees are watched and no search is running. */
    NOT_RUNNING;

    companion object {
        fun of(watching: Boolean, wait: app.aroundtheblock.wallet.core.sync.AccountScan.SendWait?): AccountsSearch = when {
            !watching -> NONE
            wait == app.aroundtheblock.wallet.core.sync.AccountScan.SendWait.SEARCHING -> RUNNING
            else -> NOT_RUNNING
        }
    }
}

/**
 * The rebuild notices dismissed in this process, by outcome kind. Kept outside the screen so a
 * dismissed notice does not return when the wallet screen is entered again; a new process starts
 * with none, which matches the rebuild's own outcome, evaluated once per process.
 */
object HistoryRebuildNoticeDismissals {
    private val _dismissed = MutableStateFlow<Set<OutcomeKind>>(emptySet())
    val dismissed: StateFlow<Set<OutcomeKind>> = _dismissed.asStateFlow()

    fun dismiss(kind: OutcomeKind) {
        _dismissed.update { it + kind }
    }

    /** Test seam: forget this process's dismissals. */
    internal fun resetForTest() {
        _dismissed.value = emptySet()
    }
}
