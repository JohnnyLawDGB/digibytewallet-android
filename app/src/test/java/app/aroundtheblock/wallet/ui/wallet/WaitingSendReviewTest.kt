package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendAdmission
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.ui.components.blockedReason
import app.aroundtheblock.wallet.ui.components.cancelRefusal
import app.aroundtheblock.wallet.ui.components.readsFirst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 6 review: the Send screen opens a waiting send's review once (F2), and says what blocks sending (F6). */
class WaitingSendReviewTest {

    private fun code(rel: String): String = File("src/main/java/app/aroundtheblock/wallet/$rel").readText()

    @Test fun `the review opens once per view model, and only from Idle (F2)`() {
        val once = ReviewOpening()
        assertTrue(once.claim(review = true, idle = true))
        // A recreation (theme or language change, split screen, back from the scanner) runs the effect again: nothing happens.
        assertFalse(once.claim(review = true, idle = true))
        val busy = ReviewOpening()
        assertFalse("a screen already confirming, sending or sent is never opened over", busy.claim(review = true, idle = false))
        assertFalse(busy.claim(review = true, idle = true))
    }

    @Test fun `a plain open followed by a review still opens the review (G1)`() {
        val opening = ReviewOpening()
        assertTrue(opening.claim(review = false, idle = true))
        assertTrue(opening.claim(review = false, idle = true))
        assertTrue("the entry dialog's Review after the screen's plain open", opening.claim(review = true, idle = true))
    }

    @Test fun `the entry dialog's Review opens the one review path, a Send screen of its own (G1)`() {
        val screen = File("src/main/java/app/aroundtheblock/wallet/ui/wallet/SendScreen.kt").readText()
        assertTrue(screen.contains("WaitingSendEntryGate(onOk = onNavigateBack, onReview = onReviewWaitingSend)"))
        assertFalse(screen.contains("onReview = { viewModel.open(true) }"))
        val nav = File("src/main/java/app/aroundtheblock/wallet/ui/navigation/AppNavigation.kt").readText()
        val send = nav.substring(nav.indexOf("SendScreen("), nav.indexOf("// ── Receive flow"))
        assertTrue(send.contains("navController.navigate(WAITING_REVIEW_ROUTE)"))
    }

    /** #365 review: a request that becomes ready while the entry gate is up shows its Review without leaving Send. */
    @Test fun `the entry gate reads the request again while it is up`() {
        val ui = File("src/main/java/app/aroundtheblock/wallet/ui/components/WaitingSend.kt").readText()
        val gate = ui.substring(ui.indexOf("fun WaitingSendEntryGate("))
        val producer = gate.substring(gate.indexOf("produceState<WaitingRow?>"), gate.indexOf("val shown = row ?: return"))
        assertTrue("it polls", producer.contains("while (true)") && producer.contains("delay(5_000L)"))
        assertTrue("it reads the row each time", producer.indexOf("readRow(context)") in producer.indexOf("while (true)") until producer.indexOf("delay(5_000L)"))
    }

    @Test fun `open is guarded, and after the claim nothing is filled in over a send under way`() {
        val vm = File("src/main/java/app/aroundtheblock/wallet/ui/wallet/SendViewModel.kt").readText()
        val open = vm.substring(vm.indexOf("fun open(review: Boolean)"), vm.indexOf("private val opening = ReviewOpening()"))
        assertTrue(open.indexOf("if (!opening.claim(review = review, idle = _sendState.value is SendState.Idle)) return") in 0 until open.indexOf("viewModelScope.launch"))
        assertTrue("checked again after the read", open.contains("if (!review || _sendState.value !is SendState.Idle) return@launch"))
        assertTrue("only a ready request is reviewed", open.contains("WaitingSends.reviewOpens(status.phase)"))
        // Third review: a plain open may run again on a recreation; the wallet the screen was opened for is fixed once,
        // so a form kept across a wallet switch never stores into the new wallet.
        assertTrue("the wallet is fixed at the first open", open.contains("if (openedFor == null) openedFor ="))
        assertEquals("openedFor is written only there", 1, Regex("""\bopenedFor\s*=(?!=)""").findAll(vm).count())
    }

    @Test fun `what blocks every send is said - the owner, then the rolled-back marks (F6)`() {
        assertEquals(R.string.waiting_blocked_owner, blockedReason(ownerReadable = false, marksReadable = false))
        assertEquals(R.string.waiting_blocked_marks, blockedReason(ownerReadable = true, marksReadable = false))
        assertNull(blockedReason(ownerReadable = true, marksReadable = true))
    }

    @Test fun `a send's decisions are taken in the sensitive dialog`() {
        for (rel in listOf("ui/components/WaitingSend.kt", "ui/components/SendNotices.kt")) {
            val code = File("src/main/java/app/aroundtheblock/wallet/$rel").readText()
            for (name in listOf("fun RequestNoticesDialog", "fun RemoveWaitingSendDialog", "fun SendNoticesDialog")) {
                val at = code.indexOf(name)
                if (at < 0) continue
                val body = code.substring(at, code.indexOf("\n}\n", at))
                assertTrue("$name", body.contains("SensitiveChoiceDialog("))
                assertFalse("$name", body.contains("AlertDialog("))
            }
        }
        // #365 merge review: Cancel is a send's decision too.
        val cancel = code("ui/components/CancelSend.kt")
        val ask = cancel.substring(cancel.indexOf("is CancelSendFlow.Step.Ask ->"), cancel.indexOf("is CancelSendFlow.Step.Refused ->"))
        assertTrue(ask.contains("SensitiveChoiceDialog("))
        assertFalse(ask.contains("AlertDialog("))
    }

    @Test fun `a cancelled send's card does not hold back the ready banner (#365 merge review)`() {
        val mark = SendMarks.Mark(SendMarks.Kind.CANCELLED, "a".repeat(64))
        assertFalse(readsFirst(emptyList(), listOf(SendNotice.Cancelled(mark), SendNotice.Later(mark), SendNotice.Interrupted(mark))))
        assertFalse(readsFirst(emptyList(), emptyList()))
        assertTrue(readsFirst(emptyList(), listOf(SendNotice.Cancelled(mark), SendNotice.Lost(mark))))
        assertTrue("could not be read", readsFirst(emptyList(), null))
        assertTrue(readsFirst(listOf(WaitingSends.Notice.CouldNotCheck), emptyList()))
    }

    /** Without the marks, both rules of [WaitingSends.notices] about cancels are off, and no other test would say so. */
    @Test fun `the marks reach the request's notices, and a request behind a cancel is stored behind its send`() {
        val vm = code("ui/wallet/SendViewModel.kt")
        assertTrue(vm.contains("requestNotices(r, approved.address, app.aroundtheblock.wallet.ui.components.cancelMarks(appContext))"))
        assertTrue(vm.contains("cancelMarks(appContext)?.cancelMadeBy(answer.txid)?.txid ?: answer.txid"))
        assertTrue(vm.contains("WaitingSend.dgb(address, sats, behind, "))
        assertTrue(code("ui/components/WaitingSend.kt").contains("requestNotices(status.request, marks = cancelMarks(app))"))
    }

    @Test fun `a refused cancel never names the waiting send (#365 merge review)`() {
        assertEquals(SendAdmission.Answer.HistoryIncomplete, cancelRefusal(accountScanAllows = true))
        assertEquals(SendAdmission.Answer.AccountScan, cancelRefusal(accountScanAllows = false))
        val auth = code("ui/components/SpendAuth.kt")
        val body = auth.substring(auth.indexOf("suspend fun authorizeCancel("), auth.indexOf("fun pinCanBeAsked("))
        assertTrue(body.contains("vm.showCancelWaits()"))
        assertFalse(body.contains("showSpendWaits("))
    }
}
