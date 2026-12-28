package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.send.DigiDollarSend
import app.aroundtheblock.wallet.core.send.DigiDollarSendState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A DigiDollar send is reviewed before the credential prompt — the transfer is built, what it pays is
 * read, and it is freed — and sent after it: built again and signed by native code only at exactly the
 * fee the confirmation showed. Like a DGB send, it then takes the send order (TX-QUEUE, design 5.6): saved
 * and recorded before it is published, and it is "Sent" only when a peer took it.
 */
class DigiDollarSendTest {

    private val native = RecordingSpendNative()
    private val outgoing = mockk<OutgoingTxStore>(relaxed = true)
    private val persister = mockk<WalletTxPersister>(relaxed = true)

    private fun builder(): TransactionBuilder = TransactionBuilder(
        CoinSelector(), mockk(relaxed = true), outgoing, persister,
        beforeSpend = { native.events += "detect" },
        native = native,
    )

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        // The order of the durable steps, among the native ones.
        every { outgoing.record(any(), any(), any(), any(), any(), any()) } answers { native.events.add("record ${firstArg<String>()}"); Unit }
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    private suspend fun reviewed(): PreparedDigiDollar {
        val r = builder().prepareDigiDollar(TD, 4_050L)
        assertTrue("review did not prepare a DigiDollar send: $r", r is DigiDollarPrepareResult.Ready)
        return (r as DigiDollarPrepareResult.Ready).send
    }

    // ── the review: the transfer's own fee, read before the prompt ───────────────────────────────

    @Test fun `review shows the fee of the transfer it built, not the floor`() = runTest {
        // A 0.1003 DGB fee coin: the 30,000 sat left over is below the dust line and goes to the fee.
        native.ddPreview = longArrayOf(10_030_000L, 0L, 0L, 2L)

        val send = reviewed()

        assertEquals("the confirmation's fee is not the transfer's own", 10_030_000L, send.feeSats)
        assertTrue(
            "review did not build the transfer to read its fee: ${native.events}",
            native.events.contains("previewDigiDollar to=$TD cents=4050"),
        )
    }

    @Test fun `review carries what comes back to the wallet`() = runTest {
        native.ddPreview = longArrayOf(10_000_000L, 6_000L, 40_000_000L, 2L)

        val send = reviewed()

        assertEquals(6_000L, send.ddChangeCents)
        assertEquals(40_000_000L, send.dgbChangeSats)
        assertEquals(2L, send.inputCount)
    }

    @Test fun `review that cannot build the transfer prepares nothing`() = runTest {
        native.ddPreview = null   // not enough DGB for the fee, say

        val r = builder().prepareDigiDollar(TD, 4_050L)

        assertTrue("a transfer that cannot be built was prepared: $r", r is DigiDollarPrepareResult.Error)
    }

    @Test fun `review runs detection before it builds`() = runTest {
        builder().prepareDigiDollar(TD, 4_050L)

        val review = native.events.toList()
        assertTrue("review built before detection ran: $review",
            review.indexOf("detect") in 0 until review.indexOfFirst { it.startsWith("previewDigiDollar") })
    }

    // ── the send: the approved fee, then durable, then the verdict ───────────────────────────────

    @Test fun `the send hands native code the fee the confirmation showed`() = runTest {
        val send = reviewed()
        native.events.clear()   // everything below happens after the prompt

        builder().sendDigiDollar(send)

        assertTrue(
            "the transfer was not signed at the approved fee: ${native.events}",
            native.events.contains("signApprovedDigiDollar to=$TD cents=4050 fee=10030000"),
        )
        assertFalse("the transfer was previewed again after the prompt: ${native.events}",
            native.events.any { it.startsWith("previewDigiDollar") })
    }

    @Test fun `the signed transfer goes through the send order, which records it, before its verdict is read`() = runTest {
        val send = reviewed()
        native.events.clear()
        native.verdicts = listOf(-1, 0)

        val state = builder().sendDigiDollar(send)

        // TX-QUEUE (design 5.6): the signer only signs; registering, saving, recording and publishing are the
        // order's (SendOrder has its own tests of those steps), so the record lands before any verdict is read.
        val e = native.events.toList()
        val signed = e.indexOfFirst { it.startsWith("signApprovedDigiDollar") }
        val order = e.indexOf("broadcast ${RecordingSpendNative.DD_SIGNED_PREFIX}$TD")
        val record = e.indexOf("record ddtxid")
        val verdict = e.indexOfFirst { it.startsWith("verdict") }
        assertTrue("the signed transfer was not handed to the send order: $e", order > signed && signed >= 0)
        assertTrue("the send was not recorded for the stranded-send sweep: $e", record >= 0)
        assertTrue("recorded outside the order, or after its verdict was read: $e", record in (order + 1) until verdict)
        assertEquals(DigiDollarSendState.Sent("ddtxid"), state)
    }

    @Test fun `a transfer the send gate refuses is reported refused, never recorded or awaited`() = runTest {
        val send = reviewed()
        native.orderStops = app.aroundtheblock.wallet.core.send.SendOrder.Outcome.GateRefused

        assertEquals(DigiDollarSendState.Refused, builder().sendDigiDollar(send))
        verify(exactly = 0) { outgoing.record(any(), any(), any(), any(), any(), any()) }
        assertFalse(native.events.any { it.startsWith("verdict") })
    }

    @Test fun `a transfer whose save did not land was taken back - not sent, nothing awaited`() = runTest {
        val send = reviewed()
        native.orderStops = app.aroundtheblock.wallet.core.send.SendOrder.Outcome.TakenBack("ddtxid", durable = true)

        assertEquals(DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT), builder().sendDigiDollar(send))
        verify(exactly = 0) { outgoing.record(any(), any(), any(), any(), any(), any()) }
        assertFalse(native.events.any { it.startsWith("verdict") })
    }

    @Test fun `the record keeps the fee signed and leaves the wallet's own reading of the row`() = runTest {
        builder().sendDigiDollar(reviewed())

        verify {
            outgoing.record(txid = "ddtxid", sentSats = 0L, feeSats = 10_030_000L, toAddress = TD,
                isSelfTransfer = false, isDigiDollar = true)
        }
    }

    @Test fun `a send no peer has taken is not reported sent`() = runTest {
        val send = reviewed()
        for (verdict in listOf(-1, 22, 107, 110, 125)) {   // none, EINVAL, ENOTCONN, ETIMEDOUT, ECANCELED
            native.verdicts = listOf(-1, verdict)
            val state = builder().sendDigiDollar(send)
            assertEquals("verdict $verdict was reported as sent", DigiDollarSendState.NotYetRelayed("ddtxid"), state)
        }
    }

    @Test fun `a transfer native code refused to sign is not recorded and not sent`() = runTest {
        val send = reviewed()
        native.ddSigns = false   // the wallet changed while the prompt was up: the rebuilt transfer pays another fee

        val state = builder().sendDigiDollar(send)

        assertEquals(DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT), state)
        verify(exactly = 0) { outgoing.record(any(), any(), any(), any(), any(), any()) }
        assertFalse("a refused send's verdict was waited for: ${native.events}", native.events.any { it.startsWith("verdict") })
        assertFalse("an unsigned transfer reached the send order: ${native.events}", native.events.any { it.startsWith("broadcast") })
    }

    /** PR 343 review 10: a signer refusal while the send gate holds sends back is the gate's refusal (G1). */
    @Test fun `a transfer the signer refused while the gate holds sends back is reported refused`() = runTest {
        val send = reviewed()
        native.ddSigns = false
        native.gate = app.aroundtheblock.wallet.core.send.SendGate.State.Waiting("b".repeat(64), 2)
        assertEquals(DigiDollarSendState.Refused, builder().sendDigiDollar(send))
        native.gate = app.aroundtheblock.wallet.core.send.SendGate.State.Unknown
        assertEquals(DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT), builder().sendDigiDollar(send))
        assertFalse(native.events.any { it.startsWith("broadcast") })
    }

    // ── TX-QUEUE PR 9: a waiting request's own review ──

    private inner class Slot(val lands: Boolean = true) : TransactionBuilder.RequestSlot {
        override fun signed(txid: String, payee: String, amount: Long, fee: Long): Boolean { native.events += "request signed $payee $amount $fee"; return lands }
        override fun sent(txid: String) { native.events += "request sent" }
        override fun notSent(txid: String) { native.events += "request plain" }
    }

    private fun steps() = native.events.filter { it.startsWith("request") || it.startsWith("broadcast") || it.startsWith("record") }

    @Test fun `a request's review writes the cents and fee signed before the order, and deletes it after the record`() = runTest {
        val send = reviewed(); native.events.clear()
        builder().sendDigiDollar(send, Slot())
        assertEquals(listOf("request signed $TD 4050 10030000", "broadcast ${RecordingSpendNative.DD_SIGNED_PREFIX}$TD", "record ddtxid", "request sent"), steps())
    }

    @Test fun `a request whose signed txid does not land sends nothing, and one the order stops is plain again`() = runTest {
        val send = reviewed(); native.events.clear()
        assertEquals(DigiDollarSendState.NotSent(DigiDollarSend.NOT_SENT), builder().sendDigiDollar(send, Slot(lands = false)))
        assertEquals(1, steps().size)
        native.events.clear()
        native.orderStops = app.aroundtheblock.wallet.core.send.SendOrder.Outcome.GateRefused
        assertEquals(DigiDollarSendState.Refused, builder().sendDigiDollar(send, Slot()))
        assertEquals("request plain", steps().last())
        native.events.clear()
        native.orderStops = app.aroundtheblock.wallet.core.send.SendOrder.Outcome.TakenBack("ddtxid", durable = false)
        builder().sendDigiDollar(send, Slot())
        assertEquals("left to the restart table", 1, steps().size)
    }

    @Test fun `the send runs detection before it signs`() = runTest {
        val send = reviewed()
        native.events.clear()

        builder().sendDigiDollar(send)

        val e = native.events.toList()
        assertTrue("signed before detection ran: $e",
            e.indexOf("detect") in 0 until e.indexOfFirst { it.startsWith("signApprovedDigiDollar") })
    }

    companion object {
        const val TD = "TDrecipientDigiDollarAddress"
    }
}
