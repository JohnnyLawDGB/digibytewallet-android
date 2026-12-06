package app.aroundtheblock.wallet.core.dandelion

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [Broadcaster.broadcast] arms the Dandelion++ embargo only when the send really stemmed
 * (core `BRDandelionEmbargo.h`: "the embargo is armed when the stem returns 1"). The bridge's
 * stem call floods the transaction itself when the capable peer drops between its check and the
 * stem; that send is already announced to every peer, so arming an embargo on it would only make
 * the deadline fluff announce it a second time, and publishing it again would do the same now.
 */
class BroadcasterStemArmTest {

    private class FakeBridge(
        var hasPeer: Boolean = true,
        var stemResult: StemResult? = null,
    ) : BroadcastBridge {
        val stemCalls = mutableListOf<ByteArray>()
        val publishCalls = mutableListOf<ByteArray>()
        val fluffCalls = mutableListOf<String>()

        override fun hasDandelionPeer(): Boolean = hasPeer
        override fun publishTransactionStem(signedTx: ByteArray): StemResult? {
            stemCalls += signedTx
            return stemResult
        }
        override fun publishTransaction(signedTx: ByteArray): String? {
            publishCalls += signedTx
            return FLOOD_TXID
        }
        override fun getRelayCount(txid: String): Int = 1
        override fun fluffTransaction(txid: String) { fluffCalls += txid }
    }

    /** The native DigiDollar send, as the spend path hands it to [Broadcaster.sendDigiDollar]. */
    private class FakeDigiDollarSend {
        /** Whether the core's stem would take a DigiDollar send the bridge is asked to stem. */
        var stemTakes: Boolean = true
        var signs: Boolean = true
        val calls = mutableListOf<Boolean>()   // the stem flag of each call
        /** Fresh per test: an embargo armed by one test outlives it in the [Broadcaster] singleton. */
        val txid: String = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
        fun send(stem: Boolean): StemResult? {
            calls += stem
            if (!signs) return null
            return StemResult(txid, stemmed = stem && stemTakes)
        }
    }

    private val dd = FakeDigiDollarSend()
    private val tx = byteArrayOf(1, 2, 3)
    private lateinit var fake: FakeBridge
    private lateinit var original: BroadcastBridge

    @Before fun install() {
        original = Broadcaster.bridge
        fake = FakeBridge()
        Broadcaster.bridge = fake
        Broadcaster.dandelionEnabled = true
    }

    @After fun restore() {
        Broadcaster.bridge = original
        Broadcaster.dandelionEnabled = false
    }

    @Test fun `a real stem arms the embargo and does not flood`() {
        fake.stemResult = StemResult(STEM_TXID, stemmed = true)
        assertEquals(STEM_TXID, Broadcaster.broadcast(tx))
        assertTrue(Broadcaster.isEmbargoPending(STEM_TXID))
        assertEquals(1, fake.stemCalls.size)
        assertEquals(0, fake.publishCalls.size)
    }

    @Test fun `a stem the bridge flooded instead returns the txid without an embargo or a second publish`() {
        fake.stemResult = StemResult(RACE_TXID, stemmed = false)
        assertEquals(RACE_TXID, Broadcaster.broadcast(tx))
        assertFalse("a flooded send must not arm an embargo", Broadcaster.isEmbargoPending(RACE_TXID))
        assertEquals(1, fake.stemCalls.size)
        assertEquals("the bridge already flooded it", 0, fake.publishCalls.size)
    }

    /** Review of PR 4 (design 5.2): the stem entry reports a gate refusal as a refusal, so it is not flooded. */
    @Test fun `a stem the send gate refused is not flooded`() {
        fake.stemResult = StemResult.of(null, StemResult.GATE_REFUSED_FLAG)
        assertEquals(null, Broadcaster.broadcast(tx))
        assertEquals(1, fake.stemCalls.size)
        assertEquals("a refused send was flooded", 0, fake.publishCalls.size)
    }

    @Test fun `the bridge's stem answer reads null with no flag as nothing handled, -1 as refused`() {
        assertEquals(null, StemResult.of(null, 0))
        assertEquals(true, StemResult.of(null, -1)?.gateRefused)
        assertEquals(StemResult(STEM_TXID, stemmed = true), StemResult.of(STEM_TXID, 1))
        assertEquals(StemResult(STEM_TXID, stemmed = false), StemResult.of(STEM_TXID, 0))
    }

    @Test fun `a DigiDollar send the gate refused returns null`() {
        assertEquals(null, Broadcaster.sendDigiDollar { StemResult.of(null, StemResult.GATE_REFUSED_FLAG) })
    }

    @Test fun `no capable peer publishes plainly`() {
        fake.hasPeer = false
        assertEquals(FLOOD_TXID, Broadcaster.broadcast(tx))
        assertEquals(0, fake.stemCalls.size)
        assertEquals(1, fake.publishCalls.size)
        assertFalse(Broadcaster.isEmbargoPending(FLOOD_TXID))
    }

    @Test fun `a stem call that handled nothing falls back to a plain publish`() {
        fake.stemResult = null
        assertEquals(FLOOD_TXID, Broadcaster.broadcast(tx))
        assertEquals(1, fake.stemCalls.size)
        assertEquals(1, fake.publishCalls.size)
        assertFalse(Broadcaster.isEmbargoPending(FLOOD_TXID))
    }

    @Test fun `with the setting off nothing is stemmed`() {
        Broadcaster.dandelionEnabled = false
        assertEquals(FLOOD_TXID, Broadcaster.broadcast(tx))
        assertEquals(0, fake.stemCalls.size)
        assertEquals(1, fake.publishCalls.size)
    }

    // --- DigiDollar sends use the Dandelion++ broadcast path too ---

    private fun sendDd() = Broadcaster.sendDigiDollar(dd::send)

    @Test fun `a DigiDollar send with Dandelion++ on and a capable peer stems and arms the embargo`() {
        assertEquals(dd.txid, sendDd())
        assertEquals(listOf(true), dd.calls)
        assertTrue(Broadcaster.isEmbargoPending(dd.txid))
        assertEquals(0, fake.publishCalls.size)
    }

    @Test fun `a DigiDollar send with Dandelion++ off floods with no embargo`() {
        Broadcaster.dandelionEnabled = false
        assertEquals(dd.txid, sendDd())
        assertEquals(listOf(false), dd.calls)
        assertFalse(Broadcaster.isEmbargoPending(dd.txid))
    }

    @Test fun `a DigiDollar send with no capable peer floods with no embargo`() {
        fake.hasPeer = false
        assertEquals(dd.txid, sendDd())
        assertEquals(listOf(false), dd.calls)
        assertFalse(Broadcaster.isEmbargoPending(dd.txid))
    }

    @Test fun `a DigiDollar stem the bridge flooded instead returns the txid with no embargo and no second publish`() {
        dd.stemTakes = false
        assertEquals(dd.txid, sendDd())
        assertEquals("one send call, the stem requested", listOf(true), dd.calls)
        assertFalse(Broadcaster.isEmbargoPending(dd.txid))
        assertEquals(0, fake.publishCalls.size)
        assertEquals(0, fake.stemCalls.size)
    }

    @Test fun `a DigiDollar send that signed nothing returns null and publishes nothing`() {
        dd.signs = false
        assertEquals(null, sendDd())
        assertEquals(1, dd.calls.size)
        assertEquals(0, fake.publishCalls.size)
        assertFalse(Broadcaster.isEmbargoPending(dd.txid))
    }

    private companion object {
        val STEM_TXID = "aa".repeat(32)
        val RACE_TXID = "bb".repeat(32)
        val FLOOD_TXID = "cc".repeat(32)
    }
}
