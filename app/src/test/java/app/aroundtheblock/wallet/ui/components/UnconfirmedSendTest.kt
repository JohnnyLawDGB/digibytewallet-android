package app.aroundtheblock.wallet.ui.components

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.TryAgain
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.ui.KotlinSourceGate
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

    @Test fun `each state has its own words`() {
        assertEquals(R.string.send_state_not_confirmed, unconfirmedSendText(UnconfirmedSendState.NOT_CONFIRMED))
        assertEquals(R.string.send_state_cannot_check, unconfirmedSendText(UnconfirmedSendState.CANNOT_CHECK))
        assertEquals(R.string.send_state_reported, unconfirmedSendText(UnconfirmedSendState.REPORTED_CONFIRMED))
        assertEquals(R.string.send_gate_wait_catching_up, unconfirmedSendText(UnconfirmedSendState.CATCHING_UP))
    }

    @Test fun `only a publish is called one`() {
        assertEquals(R.string.send_again_done, tryAgainText(TryAgain.Result.SENT))
        assertEquals(R.string.send_again_earlier, tryAgainText(TryAgain.Result.EARLIER_ONLY))
        assertEquals(R.string.send_again_no_peer, tryAgainText(TryAgain.Result.NO_PEER))
        assertEquals(R.string.send_again_not_now, tryAgainText(TryAgain.Result.NOT_NOW))
        assertEquals(R.string.send_rescan_started, rescanText(true))
        assertEquals(R.string.send_rescan_not_started, rescanText(false))
    }

    @Test fun `the row and the details show the same panel`() {
        for (screen in listOf("ui/wallet/WalletScreen.kt", "ui/wallet/TransactionDetailScreen.kt")) {
            val args = source(screen).calls("UnconfirmedSendPanel").single().arguments
            assertTrue(screen, args.contains("shown = unconfirmedSends[tx.txid]"))
            assertTrue(screen, args.contains("onTryAgain = { viewModel.trySendAgain(tx.txid) }"))
            assertTrue(screen, args.contains("onRescan = { viewModel.rescanForSend(tx.txid) }"))
        }
    }

    /** Design 6.6: a rescan the user starts says first that sends will wait, and only then starts. */
    @Test fun `a rescan is started from its dialog and nowhere else`() {
        val panel = flat("ui/components/UnconfirmedSend.kt")
        assertEquals("declared, and called once", 2, Regex("""onRescan\b""").findAll(panel).count())
        assertEquals("the button opens the dialog", 1, Regex("""askRescan = true""").findAll(panel).count())
        assertTrue(panel.contains("confirmButton = { TextButton(onClick = { askRescan = false; onRescan() })"))
        assertTrue(panel.contains("text = { Text(stringResource(R.string.send_rescan_warning)) }"))
        val starts = File(root).walkTopDown().filter { it.extension == "kt" }
            .filter { KotlinSourceGate.of(it.readText()).calls("NativeBridge.rescan").isNotEmpty() }.map { it.name }.toList()
        assertEquals(listOf("WalletViewModel.kt"), starts)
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
        assertTrue("one definition of the tip", watch.contains("UnconfirmedSends.Tip.of(SyncService.atSendTip(app, wallet), NativeBridge.getLastBlockHeight(), NativeBridge.getLowestNeededHeight())"))
    }
}
