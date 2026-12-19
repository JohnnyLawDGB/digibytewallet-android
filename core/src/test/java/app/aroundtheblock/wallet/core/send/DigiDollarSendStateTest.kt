package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.Delivery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DigiDollar send machine: after the credential prompt the transfer is signed, then handed to the order of
 * every send (TX-QUEUE, design 5.6: registered, saved, recorded, published, in [SendOrder]) — before anything
 * is reported about it — and only then is the publish verdict read. It is "Sent" only when a peer took it.
 * Until the split the native call published the transfer itself and the wallet saved it afterwards.
 */
class DigiDollarSendStateTest {

    private val log = mutableListOf<String>()

    private fun machine(
        signed: ByteArray? = "dd1".toByteArray(),
        outcome: SendOrder.Outcome = SendOrder.Outcome.Sent("dd1", published = true),
        delivery: Delivery = Delivery.RELAYED,
    ) = DigiDollarSend<String>(
        sign = { p -> log += "sign $p"; signed },
        send = { bytes, _ -> log += "order ${String(bytes)}"; outcome },
        awaitVerdict = { id -> log += "verdict $id"; delivery },
    )

    private suspend fun DigiDollarSend<String>.runLogged(): DigiDollarSendState =
        run("transfer") { state -> log += "report ${state::class.simpleName}" }

    @Test fun `signed, then the send order, then the verdict`() = runTest {
        val state = machine().runLogged()

        assertEquals(DigiDollarSendState.Sent("dd1"), state)
        assertEquals(
            listOf(
                "report Sending",       // "Broadcasting…" while it goes out
                "sign transfer",
                "order dd1",            // registered, saved, recorded and published, in that order ...
                "verdict dd1",          // ... before the verdict is read
                "report Sent",
            ),
            log,
        )
    }

    @Test fun `a verdict that is not a peer taking it is not sent`() = runTest {
        for (delivery in listOf(Delivery.NOT_YET_RELAYED, Delivery.NOT_AWAITED)) {
            log.clear()
            val state = machine(delivery = delivery).runLogged()
            assertEquals("$delivery was reported as sent", DigiDollarSendState.NotYetRelayed("dd1"), state)
            assertTrue("$delivery: not handed to the order before it was reported: $log",
                log.indexOf("order dd1") in 0 until log.indexOf("report NotYetRelayed"))
        }
    }

    @Test fun `a publisher that answered nothing leaves it held and saved - not yet relayed, no verdict read`() = runTest {
        val state = machine(outcome = SendOrder.Outcome.Sent("dd1", published = false)).runLogged()

        assertEquals(DigiDollarSendState.NotYetRelayed("dd1"), state)
        assertTrue(log.none { it.startsWith("verdict") })
    }

    @Test fun `nothing signed is nothing handed to the order`() = runTest {
        val state = machine(signed = null).runLogged()

        assertEquals(DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT), state)
        assertEquals(listOf("report Sending", "sign transfer", "report NotSent"), log)
    }

    @Test fun `the gate's refusal, a send not held and a send taken back are never sent`() = runTest {
        val cases = mapOf<SendOrder.Outcome, DigiDollarSendState>(
            SendOrder.Outcome.GateRefused to DigiDollarSendState.Refused,
            SendOrder.Outcome.NotSent to DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT),
            SendOrder.Outcome.TakenBack("dd1", durable = false) to DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT),
            // Design 5.6: no mark and no proof: the disk may hold it, so the screen is not told nothing was sent.
            SendOrder.Outcome.TakenBack("dd1", durable = false, marked = false) to DigiDollarSendState.NotSent(SendFailure.UNSURE_REASON),
            // Held before this try and left as it was: the earlier send may be on the network.
            SendOrder.Outcome.KeptHeld("dd1") to DigiDollarSendState.NotSent(SendFailure.HELD_ALREADY_REASON),
        )
        for ((outcome, expected) in cases) {
            log.clear()
            assertEquals("$outcome", expected, machine(outcome = outcome).runLogged())
            assertTrue("$outcome: a verdict was read: $log", log.none { it.startsWith("verdict") })
        }
    }
}
