package app.aroundtheblock.wallet.ui.settings

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager.AccountsRebuild
import app.aroundtheblock.wallet.core.sync.AccountScan.SendWait
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts.Read
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.components.sendWaitText
import app.aroundtheblock.wallet.ui.onboarding.RecoveryDateChoice
import app.aroundtheblock.wallet.ui.onboarding.fullRescanOption
import app.aroundtheblock.wallet.ui.onboarding.recoveryDateOptions
import app.aroundtheblock.wallet.ui.onboarding.recoveryQuarterOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Settings' search for coins from another wallet app: the order of the steps, every ending, and every row. */
class WatchAccountsFlowTest {

    private val both = WatchedAccount.entries.toSet()

    private class Fake(
        val height: Long? = 500L,
        val addAnswers: () -> Boolean = { true },
        val rebuildAnswers: () -> AccountsRebuild = { AccountsRebuild.STARTED },
        var recorded: Any? = "before",
        /** What the record reads after the add. */
        val afterAdd: Any? = "on",
    ) {
        val calls = mutableListOf<String>()
        fun run(date: Long?) = WatchAccountsFlow(
            heightFor = { calls += "height:$it"; height },
            add = { a, h, d -> calls += "add:${a.size}:$h:$d"; addAnswers().also { recorded = afterAdd } },
            rebuild = { calls += "rebuild:$it"; rebuildAnswers() },
            recorded = { recorded },
        ).run(date)
    }

    @Test fun `the height and date go in with the setting, then the rebuild starts from that height`() {
        val f = Fake()
        assertEquals(WatchAccountsResult.STARTED, f.run(77L))
        assertEquals(listOf("height:77", "add:2:500:77", "rebuild:500"), f.calls)
    }

    @Test fun `I don't remember is the first block, with no date and no lookup`() {
        val f = Fake(height = null)
        assertEquals(WatchAccountsResult.STARTED, f.run(scanDateOf(fullRescanOption)))
        assertEquals(listOf("add:2:0:null", "rebuild:0"), f.calls)
    }

    @Test fun `a quarter hands over its own date`() {
        val q = recoveryQuarterOptions(recoveryDateOptions.single { it.year == 2021 }, Long.MAX_VALUE)[2]
        assertEquals(1_625_097_600L, scanDateOf(q))
    }

    @Test fun `no height - nothing is written`() {
        val f = Fake(height = null)
        assertEquals(WatchAccountsResult.NOT_STARTED, f.run(77L))
        assertEquals(listOf("height:77"), f.calls)
    }

    @Test fun `a setting that does not land stops before the rebuild, and says nothing changed only when nothing did`() {
        for (answer in listOf<() -> Boolean>({ false }, { throw IllegalStateException("disk") })) {
            val f = Fake(addAnswers = answer, afterAdd = "before")
            assertEquals(WatchAccountsResult.NOT_STARTED, f.run(77L))
            assertTrue(f.calls.none { it.startsWith("rebuild") })
        }
        assertEquals(WatchAccountsResult.SCAN_PENDING, Fake(addAnswers = { false }, afterAdd = "on").run(77L))
        assertEquals(WatchAccountsResult.SCAN_PENDING, Fake(addAnswers = { false }, recorded = null, afterAdd = null).run(77L))
    }

    @Test fun `each rebuild answer has its own ending`() {
        assertEquals(WatchAccountsResult.SCAN_PENDING, Fake(rebuildAnswers = { AccountsRebuild.NOT_STARTED }).run(7L))
        assertEquals(WatchAccountsResult.SENDS_PENDING, Fake(rebuildAnswers = { AccountsRebuild.SENDS_PENDING }).run(7L))
        assertEquals(WatchAccountsResult.SCAN_PENDING, Fake(rebuildAnswers = { throw IllegalStateException() }).run(7L))
    }

    // ── the row ───────────────────────────────────────────────────────────

    @Test fun `a created wallet is offered nothing and cannot start`() {
        assertEquals(WatchAccountsRow.HIDDEN, watchAccountsRow(false, Read.Known(emptySet()), null))
        assertFalse(WatchAccountsRow.HIDDEN.canStart)
    }

    @Test fun `every row`() {
        val none = Read.Known(emptySet())
        val on = Read.Known(both)
        assertEquals(WatchAccountsRow.OFFER, watchAccountsRow(true, none, null))
        assertEquals(WatchAccountsRow.OWED, watchAccountsRow(true, on, SendWait.SCAN_OWED))
        assertEquals(WatchAccountsRow.RESTART, watchAccountsRow(true, on, SendWait.RESTART))
        assertEquals(WatchAccountsRow.LOOKING, watchAccountsRow(true, on, SendWait.SEARCHING))
        assertEquals(WatchAccountsRow.ON, watchAccountsRow(true, on, null))
        assertEquals(listOf(WatchAccountsRow.OFFER, WatchAccountsRow.OWED, WatchAccountsRow.ON), WatchAccountsRow.entries.filter { it.canStart })
    }

    @Test fun `a refused wallet always shows a reason, also one not recorded as restored`() {
        for (restored in listOf(true, false)) {
            assertEquals(WatchAccountsRow.UNREADABLE, watchAccountsRow(restored, Read.Unreadable, null))
            for (read in listOf(Read.Unreadable, Read.Known(emptySet()), Read.Known(both))) for (wait in SendWait.entries) {
                val row = watchAccountsRow(restored, read, wait)
                assertTrue("$restored $read $wait -> $row", row in setOf(WatchAccountsRow.UNREADABLE, WatchAccountsRow.OWED, WatchAccountsRow.RESTART, WatchAccountsRow.LOOKING))
            }
        }
    }

    @Test fun `each reason has its own text on the send screens`() {
        assertEquals(R.string.set_watch_accounts_unreadable, sendWaitText(SendWait.UNREADABLE))
        assertEquals(R.string.send_wait_accounts_scan, sendWaitText(SendWait.SCAN_OWED))
        assertEquals(R.string.set_watch_accounts_restart, sendWaitText(SendWait.RESTART))
        assertEquals(R.string.set_watch_accounts_running_sub, sendWaitText(SendWait.SEARCHING))
        assertNull(sendWaitText(null))
    }

    @Test fun `the year of the wallet's creation is chosen first, and nothing when it is not known`() {
        assertEquals(2021, preselectedDate(1_625_097_600L).selected?.year)
        assertEquals(2014, preselectedDate(1_389_388_394L).selected?.year)
        assertEquals(RecoveryDateChoice(), preselectedDate(null))
    }

    // ── wiring: the screens are Compose and do not run on the JVM ─────────

    private fun gate(rel: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet", rel).readText())

    @Test fun `the flow starts only from the confirmation, under the PIN, with the date that was confirmed`() {
        val s = gate("ui/settings/WatchAccountsScreen.kt")
        val start = s.calls("viewModel.start").single()
        assertEquals(listOf("scanDateOf(option)"), start.arguments)
        val auth = s.calls("spendAuth.authorize").single()
        assertTrue(s.guardedBy(auth)!!.let { start.range.first in it })
        val dialog = s.calls("AlertDialog").single()
        assertTrue(start.range.first in dialog.range)
        val text = s.written.substring(dialog.range.first, dialog.range.last + 1)
        assertTrue(text.contains("R.string.watch_accounts_cost") && text.contains("R.string.watch_accounts_cannot_undo"))
        assertTrue("the confirmed date is the one shown when Start was pressed", s.code.contains("onClick = { confirming = choice.selected }"))
        assertTrue("a wallet created here is sent back", s.code.contains("if (row == WatchAccountsRow.HIDDEN) navController.popBackStack()"))
    }

    @Test fun `every ending has its text, and only a started rebuild restarts the app`() {
        val s = gate("ui/settings/WatchAccountsScreen.kt").code
        for ((r, t) in listOf("NOT_STARTED" to "not_started", "SCAN_PENDING" to "on_scan_pending", "SENDS_PENDING" to "sends_pending")) {
            assertTrue(r, s.contains("WatchAccountsResult.$r -> R.string.watch_accounts_$t"))
        }
        val vm = gate("ui/settings/WatchAccountsViewModel.kt")
        val started = vm.branchesOn("result == WatchAccountsResult.STARTED").single()
        val inFlow = vm.calls("restart").filter { it.range.first in vm.enclosingBlock(started.first)!! }
        assertEquals(1, inFlow.size)
        assertTrue(inFlow.single().range.first in started)
        assertTrue("leaving the screen cancels the restart", vm.code.contains("processScope.launch"))
        assertFalse(vm.code.contains("withTimeout"))
    }

    @Test fun `the reason is drawn on both send screens, and the refused prompt says the same`() {
        for (rel in listOf("ui/wallet/SendScreen.kt", "ui/asset/AssetSendScreen.kt")) {
            assertTrue(rel, gate(rel).code.contains("AccountScanWaitNotice()"))
        }
        // TX-QUEUE (PR 4): the refused prompt's text is the account scan's reason, else the send gate's.
        assertTrue(gate("ui/components/SpendAuth.kt").code.contains("sendWaitMessage(localized, admission(spendsWalletCoins, fromRequest), AccountScan.sendWait(appContext))"))
        assertTrue(gate("ui/components/AccountScanWait.kt").code.contains("else -> context.getString(sendWaitText(scanWait) ?: R.string.send_wait_for_sync)"))
        assertTrue(gate("ui/settings/SettingsScreen.kt").code.contains("WatchAccountsSettingsRow(navController)"))
        assertTrue(gate("ui/navigation/AppNavigation.kt").written.contains("composable(\"watch_accounts\")"))
    }

    @Test fun `the English text says what must be said`() {
        val xml = File("src/main/res/values/strings_wallet.xml").readText()
        fun text(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(xml)!!.groupValues[1]
        assertTrue(text("watch_accounts_cannot_undo").contains("cannot be turned off"))
        assertTrue(text("restore_source_watch_note").contains("cannot be turned off"))
        assertTrue(text("watch_accounts_cost").contains("cannot send until it finishes"))
        assertTrue(text("watch_accounts_sends_pending").contains("Wait until it has, then restart the app"))
        assertFalse(text("watch_accounts_on_scan_pending").contains("Nothing was changed"))
        // The search runs on the phone, but a DigiAsset it finds is looked up (OLD-ACCOUNT-SCAN-WORDS; ScreensSayWhatIsTrueTest).
        for (key in listOf("restore_source_watch_note", "watch_accounts_cost")) {
            assertTrue(text(key), text(key).contains("on this phone") && text(key).contains("looked up at DigiStamp and DigiScope"))
        }
    }
}
