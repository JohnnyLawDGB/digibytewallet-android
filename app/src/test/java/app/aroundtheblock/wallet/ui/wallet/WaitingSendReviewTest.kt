package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.components.blockedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 6 review: the Send screen opens a waiting send's review once (F2), and says what blocks sending (F6). */
class WaitingSendReviewTest {

    @Test fun `the opening runs once per view model, and only from Idle (F2)`() {
        val once = ReviewOpening()
        assertTrue(once.claim(idle = true))
        // A recreation (theme or language change, split screen, back from the scanner) runs the effect again: nothing happens.
        assertFalse(once.claim(idle = true))
        val busy = ReviewOpening()
        assertFalse("a screen already confirming, sending or sent is never opened over", busy.claim(idle = false))
        assertFalse(busy.claim(idle = true))
    }

    @Test fun `open is guarded, and after the claim nothing is filled in over a send under way`() {
        val vm = File("src/main/java/app/aroundtheblock/wallet/ui/wallet/SendViewModel.kt").readText()
        val open = vm.substring(vm.indexOf("fun open(review: Boolean)"), vm.indexOf("private val opening = ReviewOpening()"))
        assertTrue(open.indexOf("if (!opening.claim(idle = _sendState.value is SendState.Idle)) return") in 0 until open.indexOf("viewModelScope.launch"))
        assertTrue("checked again after the read", open.contains("if (!review || _sendState.value !is SendState.Idle) return@launch"))
        assertTrue("only a ready request is reviewed", open.contains("WaitingSends.reviewOpens(status.phase)"))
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
    }
}
