package app.aroundtheblock.wallet.ui.components

import android.content.Context
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendGate
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR 343 review 10: the text a gate refusal shows is read when the screen draws. A gate that reads open by
 * then (it opened, or the registration refused while it read open) must not fall through to the sync / balance
 * recovery text, which is false for a synced wallet.
 */
class SendGateRefusedMessageTest {

    private val context = mockk<Context> {
        every { getString(any()) } answers { "s${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers { "s${firstArg<Int>()}" }
    }

    @Test fun `an open gate does not show the sync text`() {
        val text = sendGateRefusedMessage(context, SendGate.State.Open)
        assertNotEquals("s${R.string.send_wait_for_sync}", text)
        assertEquals("s${R.string.send_gate_refused_open}", text)
    }

    /** The recovery steps (sweep, asset move, DigiDollar move, split) show the gate's and the take-back's own words. */
    @Test fun `a recovery step's gate refusal and unsure take-back are told in the user's words`() {
        assertEquals("s${R.string.send_fail_unsure}",
            recoverySendReason(context, app.aroundtheblock.wallet.core.send.SendFailure.UNSURE_REASON))
        assertEquals("s${R.string.send_fail_held_already}",
            recoverySendReason(context, app.aroundtheblock.wallet.core.send.SendFailure.HELD_ALREADY_REASON))
        val gate = recoverySendReason(context, app.aroundtheblock.wallet.core.send.SendFailure.SEND_GATE_REASON)
        assertTrue("the gate's wording, got $gate", gate != null && gate != "s${R.string.send_wait_for_sync}")
        assertNull(recoverySendReason(context, "broadcast failed — check peer connection"))
        assertNull(recoverySendReason(context, null))
        val screen = java.io.File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsScreen.kt").readText()
        assertEquals("the sweep, the asset move, the DigiDollar move and the split each map their reason",
            4, screen.split("recoverySendReason(").size - 1)
    }

    @Test fun `a closed or unreadable gate keeps the gate's own wording`() {
        assertEquals("s${R.string.send_gate_wait_history}", sendGateRefusedMessage(context, SendGate.State.HistoryIncomplete))
        assertEquals("s${R.string.send_gate_wait_history}", sendGateRefusedMessage(context, SendGate.State.Unknown))
    }
}
