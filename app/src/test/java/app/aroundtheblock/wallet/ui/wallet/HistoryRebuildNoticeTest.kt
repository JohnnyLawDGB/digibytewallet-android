package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.Outcome
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.OutcomeKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [HistoryRebuildNotice.of]: what the wallet screen says about the one-time history rebuild. */
class HistoryRebuildNoticeTest {

    @After fun reset() = HistoryRebuildNoticeDismissals.resetForTest()

    @Test fun `nothing before the rebuild has been evaluated`() {
        assertNull(HistoryRebuildNotice.of(null, emptySet()))
    }

    @Test fun `nothing when no rebuild was needed`() {
        assertNull(HistoryRebuildNotice.of(Outcome(OutcomeKind.NOT_NEEDED), emptySet()))
    }

    @Test fun `a rebuild that ran shows the title and the body`() {
        val notice = HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN, discarded = 12), emptySet())
        assertEquals(HistoryRebuildNotice(OutcomeKind.RAN, R.string.history_rebuild_notice_title, R.string.history_rebuild_notice_body), notice)
    }

    @Test fun `a deferred rebuild shows the deferred line only`() {
        val notice = HistoryRebuildNotice.of(Outcome(OutcomeKind.DEFERRED), emptySet())
        assertEquals(HistoryRebuildNotice(OutcomeKind.DEFERRED, null, R.string.history_rebuild_deferred), notice)
    }

    @Test fun `a dismissed outcome is not shown again, another outcome still is`() {
        assertNull(HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), setOf(OutcomeKind.RAN)))
        assertNull(HistoryRebuildNotice.of(Outcome(OutcomeKind.DEFERRED), setOf(OutcomeKind.DEFERRED)))
        assertEquals(OutcomeKind.RAN, HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), setOf(OutcomeKind.DEFERRED))?.kind)
    }

    @Test fun `dismissals are kept for the process, one kind at a time`() {
        assertEquals(emptySet<OutcomeKind>(), HistoryRebuildNoticeDismissals.dismissed.value)
        HistoryRebuildNoticeDismissals.dismiss(OutcomeKind.DEFERRED)
        HistoryRebuildNoticeDismissals.dismiss(OutcomeKind.DEFERRED)
        assertEquals(setOf(OutcomeKind.DEFERRED), HistoryRebuildNoticeDismissals.dismissed.value)
        assertNull(HistoryRebuildNotice.of(Outcome(OutcomeKind.DEFERRED), HistoryRebuildNoticeDismissals.dismissed.value))
        assertEquals(OutcomeKind.RAN,
            HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), HistoryRebuildNoticeDismissals.dismissed.value)?.kind)
    }

    // ── a wallet with account trees: the rebuild is their search ──────────

    @Test fun `while the accounts search runs it has its own text, also after an app update's rebuild or none`() {
        val search = HistoryRebuildNotice(OutcomeKind.RAN, R.string.watch_accounts_running, R.string.accounts_search_notice_body)
        for (outcome in listOf(null, Outcome(OutcomeKind.RAN), Outcome(OutcomeKind.NOT_NEEDED))) {
            assertEquals("$outcome", search, HistoryRebuildNotice.of(outcome, emptySet(), AccountsSearch.RUNNING))
        }
        assertNull("dismissed", HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), setOf(OutcomeKind.RAN), AccountsSearch.RUNNING))
    }

    @Test fun `once the search has finished the rebuild text is gone`() {
        assertNull(HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), emptySet(), AccountsSearch.NOT_RUNNING))
        assertEquals(OutcomeKind.DEFERRED, HistoryRebuildNotice.of(Outcome(OutcomeKind.DEFERRED), emptySet(), AccountsSearch.NOT_RUNNING)?.kind)
        assertEquals(R.string.history_rebuild_notice_body, HistoryRebuildNotice.of(Outcome(OutcomeKind.RAN), emptySet(), AccountsSearch.NONE)?.body)
    }

    @Test fun `the search is read from the wallet's own refusal`() {
        val wait = app.aroundtheblock.wallet.core.sync.AccountScan.SendWait.SEARCHING
        assertEquals(AccountsSearch.NONE, AccountsSearch.of(false, wait))
        assertEquals(AccountsSearch.RUNNING, AccountsSearch.of(true, wait))
        for (w in listOf(null) + app.aroundtheblock.wallet.core.sync.AccountScan.SendWait.entries.filter { it != wait }) {
            assertEquals(AccountsSearch.NOT_RUNNING, AccountsSearch.of(true, w))
        }
        val screen = java.io.File("src/main/java/app/aroundtheblock/wallet/ui/wallet/WalletScreen.kt").readText()
        assertEquals(true, screen.contains("accountsSearch?.let { HistoryRebuildNotice.of(rebuildOutcome, rebuildDismissed, it) }?.let"))
        // Nothing is drawn before the first read: the starting value is no answer, not "no account tree".
        assertEquals(true, screen.contains("produceState<AccountsSearch?>(null, accountsContext)"))
        val en = java.io.File("src/main/res/values/strings_wallet.xml").readText()
        val body = Regex("<string name=\"accounts_search_notice_body\">(.*?)</string>").find(en)!!.groupValues[1]
        assertEquals(false, body.contains("update"))
    }
}
