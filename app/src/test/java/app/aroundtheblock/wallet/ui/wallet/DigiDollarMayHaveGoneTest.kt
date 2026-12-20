package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.core.SpendPreflight
import app.aroundtheblock.wallet.core.send.SendFailure
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE (design 5.6): a DigiDollar send that may be on the network is never told as "nothing was sent". */
class DigiDollarMayHaveGoneTest {

    @Test fun `an unsure take-back and a send held already may have gone out, a plain refusal has not`() {
        assertTrue(SendViewModel.mayHaveGone(SendFailure.UNSURE_REASON))
        assertTrue(SendViewModel.mayHaveGone(SendFailure.HELD_ALREADY_REASON))
        assertFalse(SendViewModel.mayHaveGone(SpendPreflight.NOT_SENT))
    }

    @Test fun `the DigiDollar outcome asks it before it says nothing was sent`() {
        val code = File("src/main/java/app/aroundtheblock/wallet/ui/wallet/SendViewModel.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(code.contains("if (mayHaveGone(outcome.message)) _sendState.value = SendState.Error(outcome.message) else onNotSent()"))
    }
}
