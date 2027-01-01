package app.aroundtheblock.wallet.core.asset

import android.util.Log
import app.aroundtheblock.wallet.core.Delivery
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.SendRefusal
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS
import app.aroundtheblock.wallet.core.send.SendOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** TX-QUEUE PR 9 (design 5.3): a DigiAsset send that is the review of a waiting request, from the signed bytes on. */
class AssetWaitingSendTest {

    private val steps = mutableListOf<String>()
    private val records = mockk<OutgoingTxStore>(relaxed = true)
    private val txid = "b".repeat(64)

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { records.record(any(), any(), any(), any(), any(), any(), any()) } answers { steps += "record"; Unit }
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    private inner class Slot(val lands: Boolean = true) : TransactionBuilder.RequestSlot {
        override fun signed(txid: String, payee: String, amount: Long, fee: Long): Boolean { steps += "signed $payee $amount $fee"; return lands }
        override fun sent(txid: String) { steps += "sent" }
        override fun notSent(txid: String) { steps += "plain" }
    }

    private suspend fun send(slot: Slot?, outcome: SendOrder.Outcome, id: String? = txid, delivery: Delivery = Delivery.RELAYED, wait: suspend () -> Unit = {}): TxResult = AssetManager(
        utxoDao = mockk(relaxed = true), transactionDao = mockk(relaxed = true), metadataDao = mockk(relaxed = true),
        metadataService = mockk(relaxed = true), provenanceStore = InMemoryProvenanceStore(), outgoingTxStore = records,
        awaitDelivery = { asked -> steps += "wait $asked"; wait(); delivery },
    ).sendSignedAsset(150L, "dgb1qpayee", 70_000L, slot, { id }, { steps += "order"; outcome })

    @Test fun `the units and the fee are written before the order, and the request goes after the record`() = runTest {
        assertTrue(send(Slot(), SendOrder.Outcome.Sent(txid, published = true)) is TxResult.Success)
        assertEquals(listOf("signed dgb1qpayee 150 70000", "order", "record", "sent", "wait $txid"), steps)
        verify { records.record(txid = txid, sentSats = DA_MARKER_SATS, feeSats = 70_000L, toAddress = "dgb1qpayee", isAsset = true) }
    }

    @Test fun `a request whose signed txid does not land sends nothing`() = runTest {
        assertTrue(send(Slot(lands = false), SendOrder.Outcome.Sent(txid, true)) is TxResult.Error)
        assertEquals(listOf("signed dgb1qpayee 150 70000"), steps)
        steps.clear()
        assertTrue("nor without a txid", send(Slot(), SendOrder.Outcome.Sent(txid, true), id = null) is TxResult.Error)
        assertEquals(emptyList<String>(), steps)
    }

    @Test fun `a request the order stops is plain again, one it is not sure of is left to the restart table`() = runTest {
        assertEquals(TxResult.Refused(SendRefusal.SEND_GATE), send(Slot(), SendOrder.Outcome.GateRefused))
        assertEquals("plain", steps.last())
        for (kept in listOf(SendOrder.Outcome.TakenBack(txid, durable = false), SendOrder.Outcome.KeptHeld(txid))) {
            steps.clear()
            send(Slot(), kept)
            assertEquals("$kept", "order", steps.last())
        }
    }

    @Test fun `an ordinary send writes no request`() = runTest {
        send(null, SendOrder.Outcome.Sent(txid, true))
        assertEquals(listOf("order", "record", "wait $txid"), steps)
    }

    /** ASSET-SAYS-BROADCAST: "Transaction broadcast" is shown on a peer's word only, as for DGB and DigiDollar. */
    @Test fun `a published send is reported by what a peer answered, after it is recorded`() = runTest {
        for (d in listOf(Delivery.RELAYED, Delivery.NOT_YET_RELAYED)) {
            steps.clear()
            assertEquals(TxResult.Success(txid, d), send(null, SendOrder.Outcome.Sent(txid, published = true), delivery = d))
            assertEquals(listOf("order", "record", "wait $txid"), steps)
        }
    }

    @Test fun `leaving during the wait loses nothing - the send is recorded and its request settled`() = runTest {
        val job = launch { send(Slot(), SendOrder.Outcome.Sent(txid, published = true), wait = { kotlinx.coroutines.awaitCancellation() }) }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        assertEquals(listOf("signed dgb1qpayee 150 70000", "order", "record", "sent", "wait $txid"), steps)
    }

    @Test fun `a send that was not published, or was stopped, waits for nobody`() = runTest {
        assertEquals(TxResult.Success(txid, Delivery.NOT_YET_RELAYED), send(null, SendOrder.Outcome.Sent(txid, published = false)))
        send(null, SendOrder.Outcome.GateRefused)
        assertTrue(steps.toString(), steps.none { it.startsWith("wait") })
    }
}
