package app.aroundtheblock.wallet.service

import android.content.Context
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.OutgoingTxStore.SweepAttempts
import app.aroundtheblock.wallet.core.send.CancelSend
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.components.cancelOutcomeTexts
import app.aroundtheblock.wallet.ui.components.cancelWhyText
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 8: the sweep's rules for a cancel, the words the user reads, and how Cancel reaches the screens. */
class CancelSendWiringTest {

    private val root = "src/main/java/app/aroundtheblock/wallet"
    private fun flat(path: String) = KotlinSourceGate.of(File("$root/$path").readText()).code.replace(Regex("\\s+"), " ")
    private val x = "a".repeat(64); private val c = "c".repeat(64)

    private fun decide(txid: String, held: Long, cancelDecides: Boolean = false, isCancel: Boolean = false) =
        StrandedSendSelector.select(listOf(txid), { held }, { SweepAttempts.NONE }, 0L, canTellMissing = true,
            cancelDecides = { cancelDecides }, isCancel = { isCancel }).single().action

    @Test fun `the sweep never publishes, marks missing or removes a send a cancel speaks for, and settles it at a height`() {
        for (h in listOf(0L, HeldTx.INVALID, HeldTx.NOT_HELD)) assertEquals(StrandedSendSelector.Action.WAIT, decide(x, h, cancelDecides = true))
        assertEquals(StrandedSendSelector.Action.SETTLE_CONFIRMED, decide(x, 900L, cancelDecides = true))
        assertEquals("a marks file that cannot be read decides nothing", StrandedSendSelector.Action.WAIT,
            StrandedSendSelector.select(listOf(x), { 0L }, { SweepAttempts.NONE }, 0L, true, cancelDecides = { error("unreadable") }).single().action)
    }

    @Test fun `a cancel is republished like any send while held, and waits when it is not`() {
        assertEquals(StrandedSendSelector.Action.REPUBLISH, decide(c, 0L, isCancel = true))
        assertEquals("an invalid cancel is only examined (the payment it cancels won)", StrandedSendSelector.Action.EXAMINE, decide(c, HeldTx.INVALID, isCancel = true))
        assertEquals("never marked missing: its mark says what is owed", StrandedSendSelector.Action.WAIT, decide(c, HeldTx.NOT_HELD, isCancel = true))
        assertEquals(StrandedSendSelector.Action.MARK_MISSING, decide(c, HeldTx.NOT_HELD))
    }

    @Test fun `the sweep never removes a cancel as refused, stops sending a refused one, and the loop tends the marks`() {
        val sync = flat("service/SyncService.kt")
        val plain = sync.substringAfter("private fun isPlainDgbSend(txid: String): Boolean {").substringBefore("val raw")
        assertTrue(plain.contains("if (view == null || !view.readable || view.cancelMadeBy(txid) != null) return false"))
        assertTrue(sync.contains("CancelSend.sweepGivesUp(isCancel, outcome?.isTerminal == true, refusalHold.lastVerdict(txid))"))
        val skip = sync.indexOf("if (txid in refusedCancels) continue")
        val publish = sync.indexOf("SendOrder.republishStranded(")
        val invalid = sync.indexOf("InvalidSendRemoval.mayRemove(")
        assertTrue("the refused cancel is skipped only before its publish, after the invalid removal", skip in (invalid + 1) until publish)
        assertTrue(sync.contains("tendInFlightSend() tendCancels()"))
        assertTrue(KotlinSourceGate.of(File("../core/src/main/java/app/aroundtheblock/wallet/core/WalletManager.kt").readText()).code.replace(Regex("\\s+"), " ")
            .contains("CancelSend.tend(context, scope, atLoad = true, wallet = walletSends, saver = sendSaver())"))
    }

    @Test fun `Cancel opens its dialog, which asks for the PIN, on every screen that offers it`() {
        val vm = flat("ui/wallet/WalletViewModel.kt")
        assertTrue(vm.contains("UnconfirmedSendsWatch.cancels(application).ask(txid, cannotCheck)"))
        for (screen in listOf("ui/wallet/WalletScreen.kt", "ui/wallet/TransactionDetailScreen.kt", "ui/settings/ReconcileScreen.kt")) {
            assertTrue(screen, flat(screen).contains("CancelSendDialogs()"))
        }
        val dialog = flat("ui/components/CancelSend.kt")
        assertTrue(dialog.contains("if (spendAuth.authorizeCancel(context as? FragmentActivity, title, subtitle)) flow.approve(s.plan)"))
        val watch = flat("service/UnconfirmedSendsWatch.kt")
        // Review H1: the send gate's preflight never runs the pass while the gate waits on the send being cancelled.
        // The cancel's own preflight runs it (CancelReviewTest drives that from the gate's state to the core's answer).
        assertTrue(watch.contains("prepare = { txid -> CancelSend.prepare(ctx, wallet, txid, CancelPreflight.run()) }"))
        assertTrue(watch.contains("CancelSend.run(ctx, wallet, plan, CancelPreflight.run())"))
        assertFalse("a cancel path asks the send gate's preflight", watch.contains("SpendPreflight.completed()"))
        assertTrue(flat("ui/settings/ReconcileScreen.kt").contains("val assetsHeld = app.aroundtheblock.wallet.core.send.CancelPreflight.run()"))
        assertTrue("the offer asks with the marks and the preflight's answer", watch.contains("cancelOffer = { CancelSend.offer(it, SendMarks(app, wallet).read()) }"))
    }

    @Test fun `a cancel's prompt opens only with the history complete and no scan owed, and asks for the PIN`() = kotlinx.coroutines.runBlocking {
        // A5: the rule itself.
        assertTrue(app.aroundtheblock.wallet.ui.components.cancelAllowedBeforePrompt(true, app.aroundtheblock.wallet.core.send.SendGate.State.Waiting(x, 1)))
        assertTrue(app.aroundtheblock.wallet.ui.components.cancelAllowedBeforePrompt(true, app.aroundtheblock.wallet.core.send.SendGate.State.Open))
        assertFalse(app.aroundtheblock.wallet.ui.components.cancelAllowedBeforePrompt(false, app.aroundtheblock.wallet.core.send.SendGate.State.Waiting(x, 1)))
        assertFalse(app.aroundtheblock.wallet.ui.components.cancelAllowedBeforePrompt(true, app.aroundtheblock.wallet.core.send.SendGate.State.HistoryIncomplete))
        assertFalse(app.aroundtheblock.wallet.ui.components.cancelAllowedBeforePrompt(true, app.aroundtheblock.wallet.core.send.SendGate.State.Unknown))
        // A7: the prompt is asked, and its answer is the answer.
        io.mockk.mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        try {
            var prompts = 0
            val vm = mockk<app.aroundtheblock.wallet.ui.components.AuthGateViewModel>()
            every { vm.cancelMayStart() } returns true
            every { vm.hasPin() } answers { prompts++; false }
            every { vm.showCancelWaits() } returns Unit   // strict: naming the waiting send (showSpendWaits) fails here
            assertFalse(app.aroundtheblock.wallet.ui.components.SpendAuth(vm).authorizeCancel(null, "t", "s"))
            assertEquals("the prompt was asked", 1, prompts)
            every { vm.cancelMayStart() } returns false
            assertFalse(app.aroundtheblock.wallet.ui.components.SpendAuth(vm).authorizeCancel(null, "t", "s"))
            assertEquals("no prompt when it may not start", 1, prompts)
        } finally { io.mockk.unmockkStatic(android.util.Log::class) }
    }

    private val context = mockk<Context> { every { getString(any()) } answers { "s${firstArg<Int>()}" } }

    @Test fun `no word says a payment was stopped before a cancel is decided`() {
        val sent = cancelOutcomeTexts(context, CancelSend.Outcome.Sent(c, published = true))
        assertEquals(listOf("s${R.string.send_cancel_sent}"), sent)
        assertEquals(listOf("s${R.string.send_cancel_sent_later}"), cancelOutcomeTexts(context, CancelSend.Outcome.Sent(c, published = false)))
        assertEquals(listOf("s${R.string.send_cancel_saving}"), cancelOutcomeTexts(context, CancelSend.Outcome.Saving(c)))
        assertEquals(listOf("s${R.string.send_cancel_unclear}"), cancelOutcomeTexts(context, CancelSend.Outcome.Unclear))
        val refused = cancelOutcomeTexts(context, CancelSend.Outcome.Refused(CancelSend.Why.DUST))
        assertEquals(listOf("s${R.string.send_cancel_why_dust}", "s${R.string.send_cancel_nothing_changed}"), refused)
    }

    @Test fun `every answer has words, and the ones that cannot change say so plainly`() {
        for (why in CancelSend.Why.entries) cancelWhyText(why)
        assertEquals(R.string.send_cancel_why_not_oldest, cancelWhyText(CancelSend.Why.NOT_OLDEST))
        assertEquals(R.string.send_cancel_why_confirmed, cancelWhyText(CancelSend.Why.CONFIRMED))
        assertFalse(CancelSend.Why.NO_MANAGER.cannot)
        assertTrue(CancelSend.Why.NO_QUALIFYING_INPUT.cannot && CancelSend.Why.DUST.cannot && CancelSend.Why.NOT_OWN_SEND.cannot)
    }
}
