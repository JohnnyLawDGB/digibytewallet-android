package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendAdmission
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.ui.components.Polled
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
        assertTrue(send.contains("navController.navigate(waitingReviewRoute(it))"))
    }

    /** #365 review: a request that becomes ready while the entry gate is up shows its Review without leaving Send. */
    @Test fun `the entry gate reads the request again while it is up`() {
        val ui = File("src/main/java/app/aroundtheblock/wallet/ui/components/WaitingSend.kt").readText()
        val gate = ui.substring(ui.indexOf("fun WaitingSendEntryGate("))
        val producer = gate.substring(gate.indexOf("produceState<WaitingRow?>"), gate.indexOf("val shown = row ?: return"))
        assertTrue("it polls", producer.contains("while (true)") && producer.contains("delay(5_000L)"))
        assertTrue("it reads the row each time", producer.indexOf("readRow(context)") in producer.indexOf("while (true)") until producer.indexOf("delay(5_000L)"))
    }

    /** Note 8, 2026-12-26: "Saved. Nothing has been sent." was covered within 5 s by "One send is already waiting". */
    @Test fun `the entry gate is over once nothing waits, so it never covers what its own form saved`() {
        val ui = File("src/main/java/app/aroundtheblock/wallet/ui/components/WaitingSend.kt").readText()
        val gate = ui.substring(ui.indexOf("fun WaitingSendEntryGate(")).let { it.substring(0, it.indexOf("\n}\n")) }
        assertTrue("kept across a recreation", gate.contains("var over by rememberSaveable { mutableStateOf(false) }"))
        val ends = gate.indexOf("if (look?.none == true) { over = true; break }")
        assertTrue("a look that finds none ends it", ends in 0 until gate.indexOf("value = look?.row"))
        assertTrue("then nothing is read or drawn", gate.indexOf("if (over) return") in 0 until gate.indexOf("produceState<WaitingRow?>"))
        assertEquals("nothing starts it again", 1, Regex("""\bover = """).findAll(gate).count())
        // A read that failed, or a request whose row could not be made, is not "nothing waits".
        val read = ui.substring(ui.indexOf("fun readRow("), ui.indexOf("private fun rememberWaitingRow"))
        assertEquals("said in one place", 1, Regex("none = ").findAll(read).count())
        assertTrue(read.contains("none = view.readable && view.request == null"))
        assertFalse(Polled(null, unreadableRemoved = false, blocked = R.string.waiting_blocked_owner).none)
    }

    /** What still refuses a second send from a form that is open: the review asks the store itself. */
    @Test fun `a second send is refused at its review whatever the entry gate shows`() {
        val desk = code("ui/components/WaitingSendDesk.kt")
        val now = desk.substring(desk.indexOf("private fun heldBackNow("), desk.indexOf("suspend fun store("))
        assertTrue(now.contains("val waiting = store().read().request") && now.contains("waiting = waiting"))
        assertTrue(now.contains("leave = answer is SendAdmission.Answer.OneWaiting"))
    }

    @Test fun `open is guarded, and after the claim nothing is filled in over a send under way`() {
        val vm = File("src/main/java/app/aroundtheblock/wallet/ui/wallet/SendViewModel.kt").readText()
        val open = vm.substring(vm.indexOf("fun open(review: Boolean)"), vm.indexOf("private val opening = ReviewOpening()"))
        assertTrue(open.indexOf("if (!opening.claim(review = review, idle = _sendState.value is SendState.Idle)) return") in 0 until open.indexOf("viewModelScope.launch"))
        val read = open.indexOf("val found = desk.toReview {")
        val again = open.indexOf("if (_sendState.value !is SendState.Idle) return@launch")
        assertTrue("checked again after the read", read >= 0 && again > read && again < open.indexOf("desk.review(r)"))
        // PR 9: the desk, one copy for the three kinds.
        val desk = code("ui/components/WaitingSendDesk.kt")
        assertTrue("only a ready request is reviewed", desk.contains("if (WaitingSends.reviewOpens(status.phase)) return@withContext Opening.Review(r)"))
        // Third review: a plain open may run again on a recreation; the wallet the screen was opened for is fixed once,
        // so a form kept across a wallet switch never stores into the new wallet.
        assertTrue("the wallet is fixed at the first open", desk.contains("if (openedFor == null) openedFor ="))
        assertEquals("openedFor is written only there", 1, Regex("""\bopenedFor\s*=(?!=)""").findAll(desk).count())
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
        val desk = code("ui/components/WaitingSendDesk.kt")
        assertTrue(desk.contains("requestNotices(r, ask.payee, cancelMarks(appContext))"))
        assertTrue(desk.contains("cancelMarks(appContext)?.cancelMadeBy(answer.txid)?.txid ?: answer.txid"))
        assertTrue(desk.contains("WaitingSend.of(ask, behind, "))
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

    /** PR 9. No app test can build the Send view model (the bridge), so the order of its DigiDollar review is read here. */
    @Test fun `a DigiDollar review asks the gate first, then the balance now, then builds`() {
        val vm = code("ui/wallet/SendViewModel.kt")
        val review = vm.substring(vm.indexOf("suspend fun approveDigiDollar("), vm.indexOf("fun cancelDigiDollar("))
        val steps = listOf("desk.heldBack(typed.ask())", "NativeBridge.getDigiDollarBalance()", "if (!ddAmountValid(typed.cents, _ddBalance.value))", "transactionBuilder.prepareDigiDollar(").map(review::indexOf)
        assertTrue("$steps", steps.all { it >= 0 } && steps == steps.sorted())
        val open = vm.substring(vm.indexOf("fun open(review: Boolean)"), vm.indexOf("private val opening = ReviewOpening()"))
        assertTrue("cents fill the dollar field, satoshis the DGB field", Regex(
            """if \(r\.kind == WaitingSend\.Kind\.DIGIDOLLAR\) \{\s+onAmountFiatChanged\(UsdCents\.format\(r\.amount\)\)\s+_ddReviewAsked\.value = true\s+\} else \{\s+onAmountDgbChanged\(DgbAmount\.format\(r\.amount\)\)""",
        ).containsMatchIn(open))
        assertTrue("an asset request is not this screen's", open.contains("desk.toReview { it.kind != WaitingSend.Kind.ASSET }"))
    }

    /** A toast shows two lines: the text that names both causes is a dialog, for an ordinary send too. */
    @Test fun `a DigiDollar transfer that cannot be built is said in a dialog that names both causes`() {
        val vm = code("ui/wallet/SendViewModel.kt")
        val notBuilt = vm.substring(vm.indexOf("is DigiDollarPrepareResult.Error ->"), vm.indexOf("val approved = typed.withFee("))
        assertTrue(notBuilt.contains("R.string.send_dd_not_built") && notBuilt.contains("SendHold.Notice(text, leave = false)"))
        assertFalse(code("ui/wallet/SendScreen.kt").contains("send_dd_not_built"))
        val dirs = File("src/main/res").listFiles()!!.filter { File(it, "strings_wallet.xml").isFile }
        assertEquals(13, dirs.size)
        for (d in dirs) {
            val text = Regex("""<string name="send_dd_not_built">(.*?)</string>""").find(File(d, "strings_wallet.xml").readText())!!.groupValues[1]
            assertTrue("${d.name}: $text", text.contains("DGB") && text.contains("$1.00"))
        }
    }

    /** PR 9: the three confirmations take the same steps before the prompt, and name the request to it. */
    @Test fun `every send asks the gate and reads the request's notices before its prompt`() {
        val screens = code("ui/wallet/SendScreen.kt") + code("ui/asset/AssetSendScreen.kt")
        val prompts = Regex("""spendAuth\.authorizeSpend\(([^\n]*)""").findAll(screens).toList()
        assertEquals(3, prompts.size)
        for (p in prompts) {
            assertTrue(p.value, Regex("""fromRequest = viewModel\.requestIdOf\(approved(Dd)?\)""").containsMatchIn(p.value))
            val before = screens.substring(screens.lastIndexOf("onConfirm = {", p.range.first), p.range.first)
            assertTrue(p.value, before.contains(", requestNoticeStep)") && before.contains("BeforePrompt.GO_ON) return@launch"))
        }
    }
}
