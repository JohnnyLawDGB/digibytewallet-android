package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.WalletTxPersister.Result
import app.aroundtheblock.wallet.core.asTxResult
import app.aroundtheblock.wallet.core.sync.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TX-QUEUE (design 5.6, review of PR 4): every send is in the wallet's saved set before it goes on the
 * network. Before this, the sends published first and saved after, so a process death in between left a
 * send on the network that the restarted wallet did not hold, and the send gate read open behind it.
 */
class SendOrderTest {

    private val events = mutableListOf<String>()
    private val prefs = FakeSharedPreferences()
    private val marks = RolledBackSends(prefs)

    private inner class FakeNative(
        var register: Int = SendOrder.HELD,
        val held: MutableSet<String> = mutableSetOf(),
    ) : SendOrder.Native {
        override fun txidOf(signedTx: ByteArray): String? = String(signedTx).takeIf { it.isNotEmpty() }
        override fun registerSend(signedTx: ByteArray): Int {
            events += "register lock=${saver.depth}"
            if (register == SendOrder.HELD) held += String(signedTx)
            return register
        }
        override fun removeTransaction(txid: String): Boolean {
            events += "remove marked=${txid in marks.all()} lock=${saver.depth}"
            return held.remove(txid)
        }
        override fun holds(txid: String): Boolean = txid in held
    }

    private inner class FakeSaver(var answers: MutableList<Result> = mutableListOf(Result.WRITTEN)) : SendOrder.Saver {
        var depth = 0
        override fun <T> withSaveLock(block: () -> T): T {
            depth++
            try { return block() } finally { depth-- }
        }
        override fun save(): Result {
            val r = if (answers.size > 1) answers.removeAt(0) else answers[0]
            events += "save $r lock=$depth"
            return r
        }

        /** D7: whether the in-flight record lands, and whether its deletion does. */
        var inFlightLands = true
        var inFlightClears = true
        var inFlight: String? = null
        override fun saveInFlight(txid: String, signedTx: ByteArray): Boolean {
            events += "in-flight $txid held=${txid in native.held} lock=$depth"
            if (inFlightLands) inFlight = txid
            return inFlightLands
        }
        override fun clearInFlight(): Boolean {
            events += "in-flight cleared lock=$depth"
            if (inFlightClears) inFlight = null
            return inFlightClears
        }
    }

    private val saver = FakeSaver()
    private val native = FakeNative()

    private fun send(tx: String = "tx1") = SendOrder.send(
        tx.toByteArray(), native, saver, marks,
        record = { events += "record $it lock=${saver.depth}" },
        publish = { events += "publish ${String(it)} lock=${saver.depth}"; String(it) },
    )

    @Test fun `registered and saved under the save lock, then recorded, then published`() {
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(
            listOf("register lock=1", "save WRITTEN lock=1", "record tx1 lock=0", "publish tx1 lock=0"),
            events,
        )
    }

    @Test fun `a send the gate refuses is never saved, recorded or published`() {
        native.register = SendOrder.GATE_REFUSED
        assertEquals(SendOrder.Outcome.GateRefused, send())
        assertEquals(listOf("register lock=1"), events)
    }

    @Test fun `no wallet or bytes that do not parse - nothing happens`() {
        native.register = -1
        assertEquals(SendOrder.Outcome.NotSent, send())
        assertEquals(listOf("register lock=1"), events)
        events.clear()
        assertEquals(SendOrder.Outcome.NotSent, send(tx = ""))
        assertTrue(events.isEmpty())
    }

    @Test fun `a save that does not land takes the send back, marked first, and publishes nothing`() {
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true), send())
        assertEquals(
            listOf("register lock=1", "save FAILED lock=1", "remove marked=true lock=1", "save WRITTEN lock=1"),
            events,
        )
        assertTrue("a save that landed without the send deletes its mark", marks.all().isEmpty())
        assertFalse(native.held.contains("tx1"))
    }

    @Test fun `a second save that writes nothing (an empty wallet) proves nothing - the mark stands`() {
        saver.answers = mutableListOf(Result.FAILED, Result.EMPTY)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), send())
        assertEquals(setOf("tx1"), marks.all())
    }

    @Test fun `when the second save does not land either the mark stands`() {
        saver.answers = mutableListOf(Result.FAILED, Result.FAILED)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), send())
        assertEquals(setOf("tx1"), marks.all())
        assertFalse(events.any { it.startsWith("publish") || it.startsWith("record") })
    }

    /** D7 (design 5.6, option A): above the limit the checkpoint writes nothing, and the send's own record is its save. */
    @Test fun `above the checkpoint limit the send is saved in its in-flight record before it is recorded or published`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(
            listOf("register lock=1", "save REFUSED_OVER_LIMIT lock=1", "in-flight tx1 held=true lock=1", "record tx1 lock=0", "publish tx1 lock=0"),
            events,
        )
        assertEquals("tx1", saver.inFlight)
    }

    @Test fun `above the limit an in-flight record that does not land takes the send back - deleted, the mark goes`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        saver.inFlightLands = false
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true), send())
        assertEquals(
            listOf("register lock=1", "save REFUSED_OVER_LIMIT lock=1", "in-flight tx1 held=true lock=1",
                "remove marked=true lock=1", "in-flight cleared lock=1"),
            events,
        )
        assertTrue("the refused checkpoint wrote nothing and the record is gone: the disk does not hold it", marks.all().isEmpty())
        assertFalse(native.held.contains("tx1"))
    }

    @Test fun `above the limit when the record cannot be deleted either the mark stands and nothing is published`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        saver.inFlightLands = false
        saver.inFlightClears = false
        marks.add("tx0")   // another send's mark is never touched by this one
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), send())
        assertEquals(setOf("tx0", "tx1"), marks.all())
        assertFalse(events.any { it.startsWith("publish") || it.startsWith("record") })
    }

    @Test fun `above the limit a durable take-back settles only its own mark`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        saver.inFlightLands = false
        marks.add("tx0")
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true), send())
        assertEquals("tx0's disk state is not proven by tx1's take-back", setOf("tx0"), marks.all())
    }

    @Test fun `a send that is not the wallet's own (a sweep to another wallet) is published with nothing to save`() {
        native.register = SendOrder.NOT_OWN
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(listOf("register lock=1", "record tx1 lock=0", "publish tx1 lock=0"), events)
    }

    @Test fun `a publisher that answers null leaves the send held, saved and recorded - not yet relayed`() {
        val o = SendOrder.send("tx1".toByteArray(), native, saver, marks, record = { events += "record" }, publish = { null })
        assertEquals(SendOrder.Outcome.Sent("tx1", published = false), o)
        assertTrue(native.held.contains("tx1"))
    }

    @Test fun `at a start a marked send is removed before any manager, and the mark goes once a save lands`() {
        marks.add("tx9")
        native.held += "tx9"
        var saves = 0
        assertTrue(marks.settleAtLoad(holds = native::holds, remove = { native.removeTransaction(it) }, save = { saves++; true }))
        assertFalse(native.held.contains("tx9"))
        assertEquals(1, saves)
        assertTrue(marks.all().isEmpty())
    }

    @Test fun `at a start a marked send that cannot be removed keeps sends waiting`() {
        marks.add("tx9")
        native.held += "tx9"
        assertFalse(marks.settleAtLoad(holds = native::holds, remove = { }, save = { true }))
        assertEquals(setOf("tx9"), marks.all())
    }

    /**
     * The order is one helper and every send goes through it: no production source hands signed bytes to
     * [app.aroundtheblock.wallet.core.dandelion.Broadcaster.broadcast] except the order itself (the stranded-
     * send sweep republishes a send the wallet already holds, through the bridge directly).
     */
    @Test fun `no send path publishes around the order`() {
        val roots = listOf(File("src/main/java/app/aroundtheblock/wallet"), File("../app/src/main/java/app/aroundtheblock/wallet"))
        roots.forEach { assertTrue("the scan is blind: ${it.absolutePath}", it.isDirectory) }
        val offenders = roots.asSequence().flatMap { it.walkTopDown() }.filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "SendOrder.kt" && it.name != "Broadcaster.kt" }
            .filter { f -> f.readLines().any { l -> !l.trimStart().startsWith("*") && !l.trimStart().startsWith("//") && "Broadcaster.broadcast(" in l } }
            .map { it.name }.toList()
        assertEquals("these publish around the send order (design 5.6): $offenders", emptyList<String>(), offenders)
    }

    @Test fun `what a send screen is told for each outcome`() {
        assertEquals(app.aroundtheblock.wallet.core.TxResult.Success("t"), SendOrder.Outcome.Sent("t", true).asTx())
        assertEquals(
            app.aroundtheblock.wallet.core.TxResult.Success("t", app.aroundtheblock.wallet.core.Delivery.NOT_YET_RELAYED),
            SendOrder.Outcome.Sent("t", false).asTx(),
        )
        assertEquals(app.aroundtheblock.wallet.core.TxResult.Refused(app.aroundtheblock.wallet.core.SendRefusal.SEND_GATE),
            SendOrder.Outcome.GateRefused.asTx())
        assertEquals(app.aroundtheblock.wallet.core.TxResult.Error(app.aroundtheblock.wallet.core.SpendPreflight.NOT_SENT),
            SendOrder.Outcome.TakenBack("t", durable = false).asTx())
    }

    private fun SendOrder.Outcome.asTx() = asTxResult()
}
