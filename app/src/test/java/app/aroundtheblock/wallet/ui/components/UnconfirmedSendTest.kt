package app.aroundtheblock.wallet.ui.components

import android.content.Context
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.ReportedConfirmations.Check
import app.aroundtheblock.wallet.core.send.Rescan
import app.aroundtheblock.wallet.core.send.SendActions.Result
import app.aroundtheblock.wallet.core.send.TryAgain
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import app.aroundtheblock.wallet.core.send.UnconfirmedSends.Shown
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 7 (design 6.2): the words of each state and result, and how the states reach the screens. */
class UnconfirmedSendTest {

    private val root = "src/main/java/app/aroundtheblock/wallet"
    private fun source(path: String) = KotlinSourceGate.of(File("$root/$path").readText())
    private fun flat(path: String) = source(path).code.replace(Regex("\\s+"), " ")
    private val context = mockk<Context> {
        every { getString(any()) } answers { "s${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers { "s${firstArg<Int>()}:" + secondArg<Array<Any>>().joinToString("/") }
    }

    @Test fun `each state has its own words`() {
        assertEquals(R.string.send_state_not_confirmed, unconfirmedSendText(UnconfirmedSendState.NOT_CONFIRMED))
        assertEquals(R.string.send_state_cannot_check, unconfirmedSendText(UnconfirmedSendState.CANNOT_CHECK))
        assertEquals(R.string.send_state_reported, unconfirmedSendText(UnconfirmedSendState.REPORTED_CONFIRMED))
        assertEquals(R.string.send_gate_wait_catching_up, unconfirmedSendText(UnconfirmedSendState.CATCHING_UP))
    }

    @Test fun `a server's answer and the headers to go are said beside the state, each once`() {
        fun texts(s: Shown) = unconfirmedSendTexts(context, s)
        val reported = "s${R.string.send_state_reported}"; val cannot = "s${R.string.send_state_cannot_check}"
        assertEquals(listOf(cannot), texts(Shown(UnconfirmedSendState.CANNOT_CHECK, emptyList())))
        assertEquals(listOf(cannot, reported, "s${R.string.send_headers_left}:7"), texts(Shown(UnconfirmedSendState.CANNOT_CHECK, emptyList(), reported = true, headersLeft = 7L)))
        assertEquals(listOf(reported), texts(Shown(UnconfirmedSendState.REPORTED_CONFIRMED, emptyList(), reported = true)))
    }

    @Test fun `each result has the words that are true of it`() {
        assertEquals(R.string.send_again_done, resultText(Result.Tried(TryAgain.Result.SENT)))
        assertEquals(R.string.send_again_earlier, resultText(Result.Tried(TryAgain.Result.EARLIER_ONLY)))
        assertEquals(R.string.send_again_parent, resultText(Result.Tried(TryAgain.Result.PARENT_HELD_BACK)))
        assertEquals(R.string.send_again_no_peer, resultText(Result.Tried(TryAgain.Result.NO_PEER)))
        assertEquals(R.string.send_again_not_now, resultText(Result.Tried(TryAgain.Result.NOT_NOW)))
        assertEquals(R.string.send_rescan_started, resultText(Result.Rescanned(Rescan.Start.STARTED)))
        assertEquals(R.string.send_rescan_not_started, resultText(Result.Rescanned(Rescan.Start.NOT_STARTED)))
        assertEquals(R.string.send_rescan_not_started, resultText(Result.Rescanned(Rescan.Start.NOT_CONNECTED)))
        assertEquals(null, resultText(Result.Rescanned(Rescan.Start.ALREADY_RUNNING)))
        assertEquals(R.string.send_check_asked, resultText(Result.Checked(Check.ASKED)))
        assertEquals(R.string.send_check_not_reached, resultText(Result.Checked(Check.NOT_REACHED)))
        assertEquals(R.string.send_check_no_peer, resultText(Result.Checked(Check.NO_PEER)))
        assertEquals(R.string.send_check_not_on_chain, resultText(Result.Checked(Check.NOT_ON_CHAIN)))
        assertEquals(R.string.send_check_unprovable, resultText(Result.Checked(Check.UNPROVABLE)))
        assertEquals(R.string.send_action_no_answer, resultText(Result.TimedOut))
        assertEquals(R.string.send_action_failed, resultText(Result.Failed))
        assertEquals(listOf(R.string.send_fail_try_again, R.string.send_rescan, R.string.send_check_again),
            listOf(Action.TRY_AGAIN, Action.RESCAN, Action.CHECK_AGAIN).map(::actionText))
    }

    @Test fun `a button is dead only while its action runs or its pause lasts`() {
        assertTrue(actionEnabled(null))
        assertFalse(actionEnabled(app.aroundtheblock.wallet.core.send.SendActions.Status(Action.TRY_AGAIN)))
        assertFalse(actionEnabled(app.aroundtheblock.wallet.core.send.SendActions.Status(Action.TRY_AGAIN, Result.Tried(TryAgain.Result.SENT))))
        assertTrue(actionEnabled(app.aroundtheblock.wallet.core.send.SendActions.Status(Action.TRY_AGAIN, Result.TimedOut)))
        assertTrue(flat("ui/components/UnconfirmedSend.kt").contains("enabled = actionEnabled(status),"))
        assertTrue("off the main thread", flat("ui/components/UnconfirmedSend.kt").contains("produceState(0L) { value = withContext(Dispatchers.IO) { UnconfirmedSendsWatch.rescanHeaders() } }"))
    }

    @Test fun `the row and the details show the same panel`() {
        for (screen in listOf("ui/wallet/WalletScreen.kt", "ui/wallet/TransactionDetailScreen.kt")) {
            val args = source(screen).calls("UnconfirmedSendPanel").single().arguments
            assertTrue(screen, args.contains("shown = unconfirmedSends[tx.txid]"))
            assertTrue(screen, args.contains("status = sendActions[tx.txid]"))
            assertTrue(screen, args.contains("onAction = { viewModel.onSendAction(tx.txid, it) }"))
        }
        val vm = flat("ui/wallet/WalletViewModel.kt")
        assertTrue("one runner for the process", vm.contains("UnconfirmedSendsWatch.actions(application).run(txid, action)"))
        assertTrue(vm.contains("UnconfirmedSendsWatch.actions(application).status"))
    }

    /** Design 6.6: a rescan the user starts says first what it costs, and only then starts. */
    @Test fun `a rescan is started from its dialog and nowhere else`() {
        val panel = flat("ui/components/UnconfirmedSend.kt")
        assertTrue(panel.contains("onClick = { if (action == Action.RESCAN) askRescan = true else onAction(action) }"))
        assertEquals("from the dialog's answer", 1, Regex("""onAction\(Action\.RESCAN\)""").findAll(panel).count())
        assertTrue(panel.contains("onRescan = { askRescan = false; onAction(Action.RESCAN) }"))
        assertTrue(panel.contains("confirmButton = { TextButton(onClick = onRescan)"))
        assertTrue(panel.contains("Text(stringResource(R.string.send_rescan_warning))"))
        val starts = File(root).walkTopDown().filter { it.extension == "kt" }
            .filter { KotlinSourceGate.of(it.readText()).calls("NativeBridge.rescan").isNotEmpty() }.map { it.name }.toList()
        assertEquals(listOf("UnconfirmedSendsWatch.kt"), starts)
    }

    @Test fun `the actions are wired to the live wallet`() {
        val watch = flat("service/UnconfirmedSendsWatch.kt")
        assertTrue(watch.contains("tryAgain = { txid -> TryAgain.run(app, wallet, txid) }"))
        assertEquals("the mark decides whether a rescan started, not the cached tip", 1, Regex("""peers = \{ NativeBridge\.getHandshakedPeerCount\(\) \}, verifiedMark = \{ NativeBridge\.getSendGateVerifiedMark\(\) \}, running = \{ sends\.fetchingHeaders\(""").findAll(watch).count())
        assertTrue(watch.contains("sends.rescanStarted(from, runCatching { NativeBridge.peerManagerGeneration() }.getOrNull(), SystemClock.elapsedRealtime())"))
        assertTrue(watch.contains("reconnect = { requestSyncResumeNearTip(app) }"))
        assertTrue(watch.contains("recheck = { id, height -> NativeBridge.recheckServerHeight(id, height) }"))
        assertTrue("one runner for the process", watch.contains("fun actions(context: Context): SendActions = runner ?: synchronized(this) { runner ?: buildActions(context.applicationContext).also { runner = it } }"))
        assertTrue(watch.contains("HeaderClimb.rescanHeaders(NativeBridge.getWalletBirthCheckpointHeight(), NativeBridge.getEstimatedBlockHeight())"))
        assertTrue("the screens and the watchdogs share one rescan", watch.contains("climb = HeaderClimb(UserRescan.PROCESS)"))
    }

    /** The clock of "Cannot check yet" is time with the app open: the activity drives it, the service only looks. */
    @Test fun `the app open clock runs while the activity is started`() {
        assertTrue(flat("MainActivity.kt").contains("repeatOnLifecycle(Lifecycle.State.STARTED) { app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.whileOpen(applicationContext) }"))
        val sync = flat("service/SyncService.kt")
        assertTrue(sync.contains("if (!stoodDownForWipe) UnconfirmedSendsWatch.look(this@SyncService)"))
        assertFalse(sync.contains("UnconfirmedSendsWatch.whileOpen"))
        val watch = flat("service/UnconfirmedSendsWatch.kt")
        assertTrue("a pause ends the open time", watch.contains("finally { sends.tick(SystemClock.elapsedRealtime(), appOpen = false) }"))
        assertTrue("the clock does not wait for the look", watch.contains("scope.launch { look(context) } sends.tick(SystemClock.elapsedRealtime(), appOpen = true)"))
        for (read in listOf("atTip = SyncService.atSendTip(app, wallet)", "headerHeight = NativeBridge.getLastBlockHeight()", "scanFrontier = NativeBridge.getLowestNeededHeight()",
            "mark = NativeBridge.getSendGateVerifiedMark()", "peers = NativeBridge.getHandshakedPeerCount()", "peerHeight = NativeBridge.getEstimatedBlockHeight()")) {
            assertTrue(read, watch.contains(read))
        }
    }
}
