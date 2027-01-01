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
            if (register == SendOrder.HELD) {
                // As the bridge answers: a send the wallet held before this call is HELD_ALREADY, never "taken now".
                if (String(signedTx) in held) return SendOrder.HELD_ALREADY
                held += String(signedTx)
            }
            return register
        }
        override fun removeTransaction(txid: String): Boolean {
            events += "remove marked=${txid in marks.all()} lock=${saver.depth}"
            return held.remove(txid)
        }
        /** Held as the wallet's own but invalid now (a conflict stands before it): still held, never published. */
        val invalid = mutableSetOf<String>()
        override fun mayHold(txid: String): Boolean = txid in held
        override fun holdsValid(txid: String): Boolean = txid in held && txid !in invalid
        fun holds(txid: String): Boolean = txid in held

        /** The core's answer: `txid` -> its unconfirmed ancestors, parents first. */
        val ancestors = mutableMapOf<String, List<String>>()
        var tooLong = false
        var unlisted = false
        override fun strandedGroup(txid: String, planned: Collection<String>): StrandedGroup {
            if (unlisted) return StrandedGroup(StrandedGroup.UNLISTED, emptyList())
            val chain = ancestors[txid].orEmpty() + if (tooLong) emptyList() else listOf(txid)
            val fresh = chain - planned.toSet()
            if (fresh.isEmpty()) return StrandedGroup(StrandedGroup.ALREADY_THERE, emptyList())
            return StrandedGroup(StrandedGroup.ADDED, fresh.map { StrandedGroup.Step(it, it == fresh.last()) })
        }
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

        /** PR 6, D4: whether a waiting request lets this send start, and the lock depth it was asked at. */
        var requestAllows = true
        var askedD4AtDepth = -1
        override fun requestAllows(txid: String): Boolean { askedD4AtDepth = depth; return requestAllows }

        /** D7: whether the stored record may be replaced (it holds no other send still in flight). */
        var mayReplace = true
        override fun inFlightMayReplace(txid: String): Boolean = mayReplace

        /** Step 3: the intents the sweep would see, and when each was noted. */
        var intentLands = true
        val intents = mutableSetOf<String>()
        val intentLog = mutableListOf<String>()
        override fun noteIntent(txid: String): Boolean {
            intentLog += "intent $txid lock=$depth held=${txid in native.held} saves=${events.count { it.startsWith("save") }}"
            if (intentLands) intents += txid
            return intentLands
        }
        override fun dropIntent(txid: String): Boolean {
            intentLog += "drop $txid lock=$depth"
            intents -= txid
            return true
        }
    }

    /** Preferences whose every commit fails and writes nothing: a mark that does not land. */
    private class FailingCommitPrefs(private val inner: FakeSharedPreferences = FakeSharedPreferences()) :
        android.content.SharedPreferences by inner {
        override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = this
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun remove(key: String?) = this
            override fun clear() = this
            override fun commit() = false
            override fun apply() {}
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

    /** PR 6, D4 (design 5.6, step 0): the order asks itself, whatever the screen asked. */
    @Test fun `a send started while a request is held is refused by the order itself - nothing is registered`() {
        saver.requestAllows = false
        assertEquals(SendOrder.Outcome.GateRefused, send())
        assertTrue("nothing registered, saved, recorded or published: $events", events.isEmpty())
        assertEquals("asked under the save lock the request is stored under", 1, saver.askedD4AtDepth)
        assertFalse(native.holds("tx1"))
    }

    @Test fun `the request's own review passes the order's D4 question`() {
        saver.requestAllows = true
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
    }

    @Test fun `a D4 question that throws refuses`() {
        val throwing = object : SendOrder.Saver by saver {
            override fun requestAllows(txid: String): Boolean = throw IllegalStateException()
        }
        val out = SendOrder.send("tx1".toByteArray(), native, throwing, marks, record = {}, publish = { String(it) })
        assertEquals(SendOrder.Outcome.GateRefused, out)
        assertFalse(native.holds("tx1"))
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

    /** PR 343 final review: a send of the wallet's coin the wallet did not take is refused (-1), never NOT_OWN. */
    @Test fun `a send of the wallet's coin the wallet did not take is not sent, saved, recorded or published`() {
        native.register = SendOrder.NOT_DONE
        assertEquals(SendOrder.Outcome.NotSent, send())
        assertEquals(listOf("register lock=1"), events)
        assertEquals("the user is told", "failed", SendOrder.recoveryFailure(send(), "failed"))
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

    // ── review 2 of PR 4 ──────────────────────────────────────────────

    /**
     * High: one in-flight record, and a send the gate admits although the wallet's own send is still confirming (a
     * sweep or recovery move spends no coin of the wallet). Overwriting the record would leave that earlier send on
     * the network with no saved copy. Refused: removed, nothing written, recorded or published.
     */
    @Test fun `above the limit a record that holds another send still in flight is never overwritten`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        saver.inFlight = "tx0"
        saver.mayReplace = false
        assertEquals(SendOrder.Outcome.GateRefused, send())
        assertEquals("tx0", saver.inFlight)
        assertFalse(events.any { it.startsWith("in-flight") || it.startsWith("record") || it.startsWith("publish") })
        assertFalse(native.held.contains("tx1"))
        assertTrue("its intent goes with it", saver.intents.isEmpty())
        assertTrue("the disk never held it: no mark", marks.all().isEmpty())
    }

    @Test fun `above the limit a refused send that cannot be removed is a take-back, marked`() {
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        saver.inFlight = "tx0"
        saver.mayReplace = false
        val stuck = object : SendOrder.Native by native {
            override fun removeTransaction(txid: String): Boolean = false
        }
        val o = SendOrder.send("tx1".toByteArray(), stuck, saver, marks, record = { events += "record" }, publish = { events += "publish"; "x" })
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), o)
        assertEquals(setOf("tx1"), marks.all())
        assertEquals("tx0", saver.inFlight)
        assertFalse(events.any { it == "record" || it == "publish" })
    }

    /** Low: right after a HELD answer an EMPTY save means the set was read from another wallet object; nothing was written. */
    @Test fun `an EMPTY first save is not a save - the send is taken back and nothing is published`() {
        saver.answers = mutableListOf(Result.EMPTY, Result.WRITTEN)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true), send())
        assertFalse(events.any { it.startsWith("record") || it.startsWith("publish") })
    }

    /** Medium: the intent is durable before the save, so a death between the save and the publish leaves a send the sweep publishes. */
    @Test fun `the intent is noted under the lock after the register and before the save, and kept once sent`() {
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(listOf("intent tx1 lock=1 held=true saves=0"), saver.intentLog)
        assertEquals(setOf("tx1"), saver.intents)
    }

    @Test fun `an intent that does not land takes the send back before any save of it`() {
        saver.intentLands = false
        saver.answers = mutableListOf(Result.WRITTEN)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true), send())
        assertEquals(listOf("register lock=1", "remove marked=true lock=1", "save WRITTEN lock=1"), events)
        assertFalse(native.held.contains("tx1"))
    }

    @Test fun `a taken-back send's intent is dropped, so no sweep publishes it`() {
        saver.answers = mutableListOf(Result.FAILED, Result.FAILED)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), send())
        assertTrue(saver.intents.isEmpty())
        assertEquals(setOf("tx1"), marks.all())
    }

    /** Low: a mark that did not land, with no save proving the disk free of the send: never "nothing was sent". */
    @Test fun `a mark that does not land and no proof - unsure, the intent stays, the screen is not told nothing was sent`() {
        saver.answers = mutableListOf(Result.FAILED, Result.FAILED)
        val failing = RolledBackSends(FailingCommitPrefs())
        val o = SendOrder.send("tx1".toByteArray(), native, saver, failing, record = { events += "record" }, publish = { events += "publish"; "x" })
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false, marked = false), o)
        assertTrue((o as SendOrder.Outcome.TakenBack).unsure)
        assertEquals(setOf("tx1"), saver.intents)
        assertEquals(
            app.aroundtheblock.wallet.core.TxResult.Error(SendFailure.UNSURE_REASON),
            o.asTx(),
        )
        assertEquals(SendFailure.Kind.UNSURE, SendFailure.of(SendFailure.UNSURE_REASON).kind)
        assertFalse(SendFailure.of(SendFailure.UNSURE_REASON).nothingSent)
        assertFalse(SendFailure.of(SendFailure.UNSURE_REASON).retryable)
        assertFalse(events.any { it == "record" || it == "publish" })
    }

    @Test fun `a mark that does not land but a save that proves the disk free - durable, not unsure`() {
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        val o = SendOrder.send("tx1".toByteArray(), native, saver, RolledBackSends(FailingCommitPrefs()), record = {}, publish = { "x" })
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = true, marked = true), o)
        assertTrue(saver.intents.isEmpty())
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
     * send sweep republishes a send the wallet already holds through [SendOrder.republishStranded]).
     */
    @Test fun `no send path publishes around the order`() {
        val roots = listOf(File("src/main/java/app/aroundtheblock/wallet"), File("../app/src/main/java/app/aroundtheblock/wallet"))
        roots.forEach { assertTrue("the scan is blind: ${it.absolutePath}", it.isDirectory) }
        // Exempt by path, not by bare name: another file called Broadcaster.kt elsewhere is scanned.
        val exempt = setOf("core/send/SendOrder.kt", "core/dandelion/Broadcaster.kt", "core/bridge/NativeBridge.kt")
        val files = roots.asSequence().flatMap { it.walkTopDown() }.filter { it.isFile && it.extension == "kt" }.toList()
        exempt.forEach { e -> assertTrue("the exempt file $e is gone: update this gate", files.any { it.invariantSeparatorsPath.endsWith("/wallet/$e") }) }
        val found = files.filter { f -> exempt.none { f.invariantSeparatorsPath.endsWith("/wallet/$it") } }
            .associate { f -> f.name to f.readLines().count(::publishesSignedBytes) }
            .filterValues { it > 0 }
        // SendOrder.PUBLISH is handed to the order as its publish step; it is called only by SendOrder.send.
        val invoked = files.filter { !it.invariantSeparatorsPath.endsWith("/wallet/core/send/SendOrder.kt") }
            .filter { f -> f.readLines().any(::invokesOrderPublish) }.map { it.name }
        assertEquals("these call SendOrder.PUBLISH themselves (design 5.6)", emptyList<String>(), invoked)
        // The stranded-send sweep republishes a send the wallet already holds through the order's own
        // SendOrder.republishStranded (under the save lock, review 4), so no other file publishes at all.
        assertEquals("these publish around the send order (design 5.6): $found", emptyMap<String, Int>(), found)
    }

    /** Every way a Kotlin line can hand signed bytes to the network. */
    private fun publishesSignedBytes(line: String): Boolean {
        val l = line.trimStart()
        if (l.startsWith("*") || l.startsWith("//") || l.startsWith("/*")) return false
        return listOf("Broadcaster.broadcast", "Broadcaster::broadcast", "publishTransaction(", "publishTransactionStem(",
            "::publishTransaction").any { it in l }
    }

    /** A line that calls the order's publish step itself, rather than handing it to [SendOrder.send]. */
    private fun invokesOrderPublish(line: String): Boolean {
        val l = line.trimStart()
        if (l.startsWith("*") || l.startsWith("//") || l.startsWith("/*")) return false
        return Regex("""\bPUBLISH\s*(\(|\.invoke\b|!!\s*\()""").containsMatchIn(l)
    }

    @Test fun `the order's publish step is seen when it is called rather than handed over`() {
        assertTrue(invokesOrderPublish("val t = SendOrder.PUBLISH(bytes)"))
        assertTrue(invokesOrderPublish("SendOrder.PUBLISH.invoke(bytes)"))
        assertTrue(invokesOrderPublish("PUBLISH (bytes)"))
        assertFalse(invokesOrderPublish("                SendOrder.PUBLISH,"))
        assertFalse(invokesOrderPublish("publish: (ByteArray) -> String? = PUBLISH,"))
        assertFalse(invokesOrderPublish(" * SendOrder.PUBLISH(bytes)"))
    }

    @Test fun `the publish scan sees each spelling of a publish`() {
        for (line in listOf("NativeBridge.publishTransaction(raw)", "val t = NativeBridge.publishTransactionStem(tx, out)",
            "broadcast = Broadcaster::broadcast", "Broadcaster.broadcast(signed)", "send(NativeBridge::publishTransaction)")) {
            assertTrue(line, publishesSignedBytes(line))
        }
        assertFalse(publishesSignedBytes(" * NativeBridge.publishTransaction(raw)"))
        assertFalse(publishesSignedBytes("// Broadcaster.broadcast(x)"))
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

    // ── The stranded-send sweep against the order (review 4 of PR 4) ──────────────────────────────────────

    private val sweepEvents = mutableListOf<String>()

    /** The sweep's publish step for [txid], as SyncService.rebroadcastStrandedSends makes it. */
    private fun sweep(txid: String, s: SendOrder.Saver = saver) = SendOrder.republishStranded(
        txid, s, marks, native,
        fetch = { if (native.holds(it)) it.toByteArray() else null },
        publish = { sweepEvents += "sweep publish ${String(it)}"; events += "sweep publish ${String(it)}"; true },
    )

    @Test fun `a sweep during a save that fails publishes nothing, then or after the take-back`() {
        var during: SendOrder.Republish? = null
        val failing = object : SendOrder.Saver by saver {
            var saves = 0
            override fun save(): Result {
                saves++
                if (saves == 1) { during = sweep("tx1", this); return Result.FAILED }
                return Result.WRITTEN
            }
        }
        val out = SendOrder.send("tx1".toByteArray(), native, failing, marks, { events += "record" }, { events += "order publish"; "x" })
        assertTrue(out is SendOrder.Outcome.TakenBack)
        assertEquals(SendOrder.Republish.IN_PROGRESS, during)
        // After the take-back: marked or not held, never published.
        assertTrue(sweep("tx1") != SendOrder.Republish.PUBLISHED)
        assertEquals(emptyList<String>(), sweepEvents)
    }

    @Test fun `a sweep between the order's save and its publish does not flood the send first`() {
        var during: SendOrder.Republish? = null
        val out = SendOrder.send("tx1".toByteArray(), native, saver, marks,
            record = { during = sweep(it) },
            publish = { events += "order publish"; String(it) })
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), out)
        assertEquals(SendOrder.Republish.IN_PROGRESS, during)
        assertEquals(listOf("order publish"), events.filter { "publish" in it })
    }

    @Test fun `a sweep on another thread waits for the order's save lock, then sees the mark`() {
        val lock = java.util.concurrent.locks.ReentrantLock()
        val sweepStarted = java.util.concurrent.CountDownLatch(1)
        var result: SendOrder.Republish? = null
        var sweeper: Thread? = null
        val locked = object : SendOrder.Saver by saver {
            var saves = 0
            override fun <T> withSaveLock(block: () -> T): T { lock.lock(); try { return block() } finally { lock.unlock() } }
            override fun save(): Result {
                saves++
                if (saves == 1) {
                    val me = this
                    sweeper = Thread { sweepStarted.countDown(); result = sweep("tx1", me) }.also { it.start() }
                    sweepStarted.await()
                    Thread.sleep(200)
                    // The sweep cannot have published while this save holds the lock.
                    assertEquals(emptyList<String>(), sweepEvents)
                    return Result.FAILED
                }
                return Result.WRITTEN
            }
        }
        val out = SendOrder.send("tx1".toByteArray(), native, locked, marks, { }, { events += "order publish"; "x" })
        sweeper!!.join(5_000)
        assertTrue(out is SendOrder.Outcome.TakenBack)
        assertTrue("$result", result != SendOrder.Republish.PUBLISHED)
        assertEquals(emptyList<String>(), sweepEvents)
    }

    @Test fun `a sweep does not publish a marked send, nor any while the marks cannot be read`() {
        native.held += "tx7"
        marks.add("tx7")
        assertEquals(SendOrder.Republish.MARKED, sweep("tx7"))
        val unreadable = RolledBackSends(object : android.content.SharedPreferences by FakeSharedPreferences() {
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String> = error("unreadable")
        })
        native.held += "tx8"
        assertEquals(SendOrder.Republish.MARKED, SendOrder.republishStranded("tx8", saver, unreadable, native,
            fetch = { it.toByteArray() }, publish = { sweepEvents += "sweep publish"; true }))
        assertEquals(emptyList<String>(), sweepEvents)
    }

    @Test fun `a held, unmarked send no order is working on is republished under the save lock`() {
        native.held += "tx5"
        var depth = -1
        assertEquals(SendOrder.Republish.PUBLISHED, SendOrder.republishStranded("tx5", saver, marks, native,
            fetch = { it.toByteArray() }, publish = { depth = saver.depth; sweepEvents += "sweep publish"; true }))
        assertEquals(1, depth)
        assertEquals(SendOrder.Republish.NOT_HELD, sweep("tx6"))
    }

    // ── PR 7 (design 6.1): parents first ──

    /** What went out, in order, and what the caller was told of it. */
    private fun group(
        txid: String,
        planned: List<String> = emptyList(),
        mayCarry: (String) -> Boolean = { true },
        refuse: String? = null,
        fetch: (String) -> ByteArray? = { it.toByteArray() },
    ): Triple<SendOrder.Republish, List<String>, List<String>> {
        val out = mutableListOf<String>(); val told = mutableListOf<String>()
        val r = SendOrder.republishStranded(
            txid, saver, marks, native, planned, mayCarry,
            onTaken = { told += "taken lock=${saver.depth}" }, onPublished = { told += it },
            fetch = fetch, publish = { (String(it) != refuse).also { ok -> if (ok) out += String(it) } },
        )
        return Triple(r, out, told)
    }

    private fun train() { native.held += listOf("a", "b", "c"); native.ancestors["c"] = listOf("a", "b"); native.ancestors["b"] = listOf("a") }

    @Test fun `a republished send goes out behind its unconfirmed ancestors, and its turn is counted first`() {
        train()
        assertEquals(Triple(SendOrder.Republish.PUBLISHED, listOf("a", "b", "c"), listOf("taken lock=1", "a", "b", "c")), group("c"))
    }

    @Test fun `what went out in this pass is not published again, and its turn is counted`() {
        train()
        assertEquals(Triple(SendOrder.Republish.PUBLISHED, listOf("c"), listOf("taken lock=1", "c")), group("c", planned = listOf("a", "b")))
        assertEquals(Triple(SendOrder.Republish.ALREADY_PUBLISHED, emptyList<String>(), listOf("taken lock=1")), group("a", planned = listOf("a", "b", "c")))
    }

    @Test fun `one ancestor that may not go out keeps the whole group in, and costs no attempt`() {
        train()
        fun nothing(why: SendOrder.Republish) = Triple(why, emptyList<String>(), emptyList<String>())
        val parent = nothing(SendOrder.Republish.PARENT_HELD_BACK)
        assertEquals(parent, group("c", mayCarry = { it != "a" }))
        marks.add("b"); assertEquals(parent, group("c")); assertEquals("its own mark", nothing(SendOrder.Republish.MARKED), group("b")); marks.clear("b")
        native.invalid += "b"; assertEquals(parent, group("c")); native.invalid.clear()
        assertEquals(parent, group("c", fetch = { if (it == "b") null else it.toByteArray() }))
        assertEquals(nothing(SendOrder.Republish.NOT_HELD), group("c", fetch = { if (it == "c") null else it.toByteArray() }))
        var during: SendOrder.Republish? = null
        SendOrder.send("b".toByteArray(), native, saver, marks, record = { during = group("c").first }, publish = { String(it) })
        assertEquals(SendOrder.Republish.PARENT_HELD_BACK, during)
    }

    /** Stemmed seconds ago by this process: a flood of it, or of a send built on it, undoes the stem. */
    @Test fun `a send under its embargo is not flooded, nor is one built on it`() {
        native.held += listOf("p", "q"); native.ancestors["q"] = listOf("p")
        val bridge = app.aroundtheblock.wallet.core.dandelion.Broadcaster.bridge
        app.aroundtheblock.wallet.core.dandelion.Broadcaster.bridge = object : app.aroundtheblock.wallet.core.dandelion.BroadcastBridge {
            override fun hasDandelionPeer() = true
            override fun publishTransactionStem(signedTx: ByteArray) = app.aroundtheblock.wallet.core.dandelion.StemResult(String(signedTx), stemmed = true)
            override fun publishTransaction(signedTx: ByteArray): String? = null
            override fun getRelayCount(txid: String) = 1
            override fun fluffTransaction(txid: String) {}
        }
        app.aroundtheblock.wallet.core.dandelion.Broadcaster.dandelionEnabled = true
        try {
            assertEquals("p", app.aroundtheblock.wallet.core.dandelion.Broadcaster.broadcast("p".toByteArray()))
            assertEquals(Triple(SendOrder.Republish.IN_PROGRESS, emptyList<String>(), emptyList<String>()), group("p"))
            assertEquals(Triple(SendOrder.Republish.PARENT_HELD_BACK, emptyList<String>(), emptyList<String>()), group("q"))
        } finally {
            app.aroundtheblock.wallet.core.dandelion.Broadcaster.dandelionEnabled = false
            app.aroundtheblock.wallet.core.dandelion.Broadcaster.bridge = bridge
        }
    }

    @Test fun `a send whose parents cannot be listed is not published alone`() {
        native.held += "c"; native.unlisted = true
        assertEquals(Triple(SendOrder.Republish.PARENT_HELD_BACK, emptyList<String>(), emptyList<String>()), group("c"))
        assertEquals(TryAgain.Result.PARENT_HELD_BACK to emptyList<String>(), tryAgain("c"))
    }

    @Test fun `a member the bridge refuses ends the group there`() {
        train()
        assertEquals(Triple(SendOrder.Republish.PARENT_HELD_BACK, listOf("a"), listOf("taken lock=1", "a")), group("c", refuse = "b"))
        assertEquals(SendOrder.Republish.REFUSED, group("c", refuse = "c").first)
    }

    @Test fun `a chain longer than a node takes sends its oldest part only, and says so`() {
        train(); native.tooLong = true
        assertEquals(Triple(SendOrder.Republish.ANCESTORS_ONLY, listOf("a", "b"), listOf("taken lock=1", "a", "b")), group("c"))
    }

    @Test fun `nothing of a wallet being wiped is published`() {
        train()
        app.aroundtheblock.wallet.core.WipeGuard.begin()
        try { assertEquals(SendOrder.Republish.NOT_HELD, group("c").first) } finally { app.aroundtheblock.wallet.core.WipeGuard.resetForTest() }
    }

    @Test fun `the bridge's answer is read whole or not at all`() {
        val a = "a".repeat(64); val b = "b".repeat(64)
        assertEquals(StrandedGroup(0, listOf(StrandedGroup.Step(a, false), StrandedGroup.Step(b, true))), StrandedGroup.parse(arrayOf("0", "$a|0", "$b|1")))
        assertEquals(StrandedGroup(1, emptyList()), StrandedGroup.parse(arrayOf("1")))
        for (bad in listOf(null, arrayOf(), arrayOf("9"), arrayOf("x", "$a|1"), arrayOf("0"), arrayOf("3", "$a|1"), arrayOf("0", "$a|2"),
            arrayOf("0", a), arrayOf("0", "$a|0", "zz|1"), arrayOf("0", "${a.uppercase()}|1"))) {
            assertEquals(bad?.toList().toString(), null, StrandedGroup.parse(bad))
        }
    }

    // ── PR 7 (design 6.2): "Try again" ──

    private fun tryAgain(txid: String, peers: Int = 3, reported: Set<String> = emptySet()): Pair<TryAgain.Result, List<String>> {
        val out = mutableListOf<String>()
        return TryAgain.run(txid, saver, marks, { it in reported }, { peers }, native, { it.toByteArray() }, { out += String(it); true }) to out
    }

    @Test fun `try again sends the wallet's own bytes, parents first, and registers, saves and removes nothing`() {
        train()
        assertEquals(TryAgain.Result.SENT to listOf("a", "b", "c"), tryAgain("c"))
        assertEquals("the order was touched", emptyList<String>(), events)
        assertEquals(setOf("a", "b", "c"), native.held)
        native.tooLong = true
        assertEquals(TryAgain.Result.EARLIER_ONLY to listOf("a", "b"), tryAgain("c"))
    }

    @Test fun `try again publishes nothing it may not`() {
        train(); val none = emptyList<String>()
        assertEquals("no peer", TryAgain.Result.NO_PEER to none, tryAgain("c", peers = 0))
        assertEquals("reported confirmed", TryAgain.Result.NOT_NOW to none, tryAgain("c", reported = setOf("c")))
        assertEquals("not held", TryAgain.Result.NOT_NOW to none, tryAgain("x"))
        marks.add("c"); assertEquals("rolled back", TryAgain.Result.NOT_NOW to none, tryAgain("c")); marks.clear("c")
        native.invalid += "c"; assertEquals("invalid", TryAgain.Result.NOT_NOW to none, tryAgain("c"))
    }

    private fun SendOrder.Outcome.asTx() = asTxResult()

    // ── review 6 of PR 4 ──────────────────────────────────────────────

    /**
     * Important: a rolled-back mark left standing (the save and the save-again both failed) must not outlive a
     * later send of the same txid that is saved and published (a sweep, DigiDollar transfer or asset move signs
     * the same bytes again). Otherwise the next start removes a send that is on the network from the wallet.
     */
    @Test fun `a later send of a marked txid that is saved deletes the mark before it is published`() {
        saver.answers = mutableListOf(Result.FAILED, Result.FAILED, Result.WRITTEN)
        assertEquals(SendOrder.Outcome.TakenBack("tx1", durable = false), send())
        assertEquals(setOf("tx1"), marks.all())
        events.clear()
        var markedAtPublish: Boolean? = null
        val o = SendOrder.send(
            "tx1".toByteArray(), native, saver, marks,
            record = { events += "record $it lock=${saver.depth}" },
            publish = { markedAtPublish = "tx1" in marks.all(); events += "publish ${String(it)}"; String(it) },
        )
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), o)
        assertEquals("the mark goes before the publish", false, markedAtPublish)
        assertTrue(marks.all().isEmpty())
        // the next start keeps the published send
        assertTrue(marks.settleAtLoad(holds = { native.holds(it) }, remove = { native.removeTransaction(it) }, save = { true }))
        assertTrue("the wallet still holds the send it published", native.holds("tx1"))
    }

    @Test fun `a later send of a marked txid only clears its own mark`() {
        marks.add("tx0")
        marks.add("tx1")
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(setOf("tx0"), marks.all())
    }

    @Test fun `above the limit a later send of a marked txid whose record lands deletes the mark`() {
        marks.add("tx1")
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals("tx1", saver.inFlight)
        assertTrue("tend would otherwise delete the record of a published send", marks.all().isEmpty())
    }

    @Test fun `a mark that cannot be deleted after the save takes the send back - never published while marked`() {
        val inner = FakeSharedPreferences()
        RolledBackSends(inner).add("tx1")
        val stuckMarks = RolledBackSends(FailingCommitPrefs(inner))
        saver.answers = mutableListOf(Result.WRITTEN)
        val o = SendOrder.send("tx1".toByteArray(), native, saver, stuckMarks, record = { events += "record" }, publish = { events += "publish"; "x" })
        assertTrue(o is SendOrder.Outcome.TakenBack)
        assertFalse(events.any { it == "record" || it == "publish" })
        assertFalse(native.held.contains("tx1"))
    }

    @Test fun `above the limit a mark that cannot be deleted takes the send back and clears its record`() {
        val inner = FakeSharedPreferences()
        RolledBackSends(inner).add("tx1")
        val stuckMarks = RolledBackSends(FailingCommitPrefs(inner))
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT)
        val o = SendOrder.send("tx1".toByteArray(), native, saver, stuckMarks, record = { events += "record" }, publish = { events += "publish"; "x" })
        assertTrue(o is SendOrder.Outcome.TakenBack)
        assertEquals(null, saver.inFlight)
        assertFalse(events.any { it == "record" || it == "publish" })
    }

    // ── Review 8: refusing-side guards no earlier test reached ──

    @Test fun `a take-back keeps another send's mark while the wallet still holds that send`() {
        marks.add("other"); native.held += "other"
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        val o = send() as SendOrder.Outcome.TakenBack
        assertTrue(o.durable)
        assertTrue("the mark of a send the wallet still holds must stand", "other" in marks.all())
        assertFalse("its own mark goes once the save proves it off disk", "tx1" in marks.all())
    }

    @Test fun `a take-back whose removal does not take is not durable and keeps its mark`() {
        val stuck = object : SendOrder.Native by native { override fun removeTransaction(txid: String) = false }
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        val o = SendOrder.send("tx1".toByteArray(), stuck, saver, marks, {}, { String(it) }) as SendOrder.Outcome.TakenBack
        assertFalse("the wallet still holds it, so the save-again does not prove the disk free of it", o.durable)
        assertTrue("tx1" in marks.all())
    }

    @Test fun `above the limit a take-back whose removal does not take keeps its mark`() {
        val stuck = object : SendOrder.Native by native { override fun removeTransaction(txid: String) = false }
        saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT); saver.inFlightLands = false
        val o = SendOrder.send("tx1".toByteArray(), stuck, saver, marks, {}, { String(it) }) as SendOrder.Outcome.TakenBack
        assertFalse(o.durable)
        assertTrue("the wallet still holds a send the user is told was not sent: its mark must stand", "tx1" in marks.all())
    }

    @Test fun `a holds read that throws keeps the mark`() {
        marks.add("tx9")
        marks.settle { error("no answer") }
        assertTrue("tx9" in marks.all())
    }

    /** PR 343 review 10: the recovery steps (sweep, asset move, DigiDollar move) keep the gate's and the take-back's
     *  reasons; only a send that was not held is the step's own "broadcast failed". */
    @Test fun `a recovery step tells a gate refusal and a take-back from a broadcast failure`() {
        val failed = "broadcast failed — check peer connection"
        assertEquals(null, SendOrder.recoveryFailure(SendOrder.Outcome.Sent("t", false), failed))
        assertEquals(failed, SendOrder.recoveryFailure(SendOrder.Outcome.NotSent, failed))
        assertEquals(SendFailure.SEND_GATE_REASON, SendOrder.recoveryFailure(SendOrder.Outcome.GateRefused, failed))
        assertEquals(SendFailure.UNSURE_REASON,
            SendOrder.recoveryFailure(SendOrder.Outcome.TakenBack("t", durable = false, marked = false), failed))
        val back = SendOrder.recoveryFailure(SendOrder.Outcome.TakenBack("t", durable = false, marked = true), failed)
        assertEquals(app.aroundtheblock.wallet.core.SpendPreflight.NOT_SENT, back)
        assertEquals(SendFailure.Kind.UNSURE,
            SendFailure.of(SendOrder.recoveryFailure(SendOrder.Outcome.TakenBack("t", false, false), failed)).kind)
        // The sweep reports through it too.
        val sweep = File("src/main/java/app/aroundtheblock/wallet/core/recovery/LegacySweepService.kt").readText()
            .replace(Regex("""\s+"""), " ")
        assertTrue(sweep.contains("failureReason = if (sent == null) SendFailure.UNSURE_REASON else SendOrder.recoveryFailure( sent, "))
    }

    @Test fun `the asset send reports a taken-back send as not sent and records nothing`() {
        assertEquals(null, app.aroundtheblock.wallet.core.asset.assetSendStop(SendOrder.Outcome.Sent("t", true)))
        assertEquals(app.aroundtheblock.wallet.core.TxResult.Refused(app.aroundtheblock.wallet.core.SendRefusal.SEND_GATE),
            app.aroundtheblock.wallet.core.asset.assetSendStop(SendOrder.Outcome.GateRefused))
        val back = SendOrder.Outcome.TakenBack("t", durable = false, marked = true)
        assertEquals(back.asTxResult(), app.aroundtheblock.wallet.core.asset.assetSendStop(back))
        val unsure = SendOrder.Outcome.TakenBack("t", durable = false, marked = false)
        assertEquals(unsure.asTxResult(), app.aroundtheblock.wallet.core.asset.assetSendStop(unsure))
        assertTrue(app.aroundtheblock.wallet.core.asset.assetSendStop(SendOrder.Outcome.NotSent) is app.aroundtheblock.wallet.core.TxResult.Error)
        // The asset send goes through it, and records only after it answered null.
        val src = File("src/main/java/app/aroundtheblock/wallet/core/asset/AssetManager.kt").readText().replace(Regex("""\s+"""), " ")
        val at = src.indexOf(
            "val sent = order() assetSendStop(sent)?.let { stopped -> " +
                "if (requestTxid != null) fromRequest.settle(requestTxid, sent) return stopped } " +
                "val txid = (sent as app.aroundtheblock.wallet.core.send.SendOrder.Outcome.Sent).txid",
        )
        assertTrue("the asset send answers every outcome through assetSendStop, and nothing else reads it first", at >= 0)
        assertTrue(src.contains("order = { app.aroundtheblock.wallet.core.send.SendOrder.sendSaved(signedBytes, walletTxPersister) }"))
        assertEquals("one asset send", src.lastIndexOf("SendOrder.sendSaved("), src.indexOf("SendOrder.sendSaved("))
        assertTrue(at < src.indexOf("outgoingTxStore?.record(", at))
        // Saved but not published is "not yet relayed", as for a plain send, never a bare success (PR 343 bot review).
        assertTrue("the asset send drops whether the send was published",
            src.indexOf("return sent.asTxResult()", at) > src.indexOf("walletTxPersister?.persist()", at) && !src.contains("TxResult.Success("))
    }

    // ── PR 343 final review ───────────────────────────────────────────

    /**
     * Finding 1. The same signed bytes reach the order again (a sweep, a recovery move or a retry signs them
     * again) while the wallet already holds the send and has published it. The registration used to answer
     * "held" for that as for a send it had just taken, so a save that failed took the EARLIER send back: removed
     * from the wallet with its dependents, and the screen said nothing was sent. The registration now says which
     * it was, and only a send this order took is undone.
     */
    @Test fun `a send the wallet held already is not taken back when its save fails`() {
        native.held += "tx1"   // sent earlier: in the wallet, and on the network
        saver.intents += "tx1"
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), send())
        assertTrue("the wallet still holds the earlier send", native.holds("tx1"))
        assertEquals("registered and saved once; nothing removed, nothing saved again", listOf("register lock=1", "save FAILED lock=1"), events)
        assertTrue("no mark: a mark would make the next start remove a send that is on the network", marks.all().isEmpty())
        assertTrue("its intent stays, so the sweep keeps looking after it", "tx1" in saver.intents)
        assertFalse(events.any { it.startsWith("publish") || it.startsWith("record") })
    }

    @Test fun `a send the wallet held already is saved and published again like any other`() {
        native.held += "tx1"
        assertEquals(SendOrder.Outcome.Sent("tx1", published = true), send())
        assertEquals(listOf("register lock=1", "save WRITTEN lock=1", "record tx1 lock=0", "publish tx1 lock=0"), events)
    }

    @Test fun `a send held already is never removed - whichever step fails`() {
        fun fresh() { events.clear(); marks.all().forEach { marks.clear(it) }; native.held.clear(); native.held += "tx1"; saver.inFlight = "tx1" }
        // its intent does not land
        fresh(); saver.intentLands = false
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), send())
        saver.intentLands = true
        // above the limit: the record holds another send still in flight
        fresh(); saver.answers = mutableListOf(Result.REFUSED_OVER_LIMIT); saver.mayReplace = false
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), send())
        saver.mayReplace = true
        // above the limit: its record does not land (and the record on disk is not deleted: it may be this send's own)
        fresh(); saver.inFlightLands = false
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), send())
        assertEquals("the record is not cleared", "tx1", saver.inFlight)
        saver.inFlightLands = true
        // an EMPTY save, and a save that throws
        fresh(); saver.answers = mutableListOf(Result.EMPTY)
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), send())
        // none of them removed, marked or published anything
        assertTrue(native.holds("tx1"))
        assertTrue(marks.all().isEmpty())
        assertFalse(events.any { it.startsWith("remove") || it.startsWith("publish") || it.startsWith("record") || it.startsWith("in-flight cleared") })
    }

    @Test fun `a send held already whose old mark cannot be deleted is not published, and not removed`() {
        native.held += "tx1"
        val stuckMarks = RolledBackSends(object : android.content.SharedPreferences by prefs {
            override fun edit(): android.content.SharedPreferences.Editor = FailingCommitPrefs().edit()
        })
        prefs.edit().putStringSet(RolledBackSends.KEY, mutableSetOf("tx1")).commit()
        val o = SendOrder.send("tx1".toByteArray(), native, saver, stuckMarks, { events += "record" }, { events += "publish"; String(it) })
        assertEquals(SendOrder.Outcome.KeptHeld("tx1"), o)
        assertTrue(native.holds("tx1"))
        assertFalse(events.any { it.startsWith("remove") || it == "publish" || it == "record" })
    }

    @Test fun `the user is not told nothing was sent for a send that was held already`() {
        val kept = SendOrder.Outcome.KeptHeld("t")
        assertEquals(app.aroundtheblock.wallet.core.TxResult.Error(SendFailure.HELD_ALREADY_REASON), kept.asTx())
        val told = SendFailure.of(SendFailure.HELD_ALREADY_REASON)
        assertFalse("the screen must not say nothing left the wallet", told.nothingSent)
        assertFalse("nor offer a retry", told.retryable)
        assertEquals("nor say it was taken back: it has its own words", SendFailure.Kind.HELD_ALREADY, told.kind)
        assertEquals(SendFailure.HELD_ALREADY_REASON, SendOrder.recoveryFailure(kept, "failed"))
        assertEquals(kept.asTxResult(), app.aroundtheblock.wallet.core.asset.assetSendStop(kept))
    }

    /** An answer this build does not know is never published: it reads as "nothing was done". */
    @Test fun `an unknown registration answer is not sent, saved, recorded or published`() {
        for (answer in listOf(4, 7, -2, Int.MAX_VALUE)) {
            events.clear()
            native.register = answer
            assertEquals("answer $answer", SendOrder.Outcome.NotSent, send())
            assertEquals(listOf("register lock=1"), events)
        }
    }

    /**
     * Finding 3. "Not held as valid" used to read as "not held": when a take-back's removal did not take and the
     * send read invalid (or the wallet could not be asked), the save-again was taken as proof that the disk was
     * free of it, the mark was settled, and the user was told nothing was sent while the checkpoint just written
     * held the bytes. Only "certainly not held" is proof now.
     */
    @Test fun `a take-back does not read a send that may still be held as gone`() {
        // The removal does not take, and the wallet holds the send as invalid: mayHold is true, holdsValid false.
        val stuck = object : SendOrder.Native by native {
            override fun removeTransaction(txid: String) = false
            override fun holdsValid(txid: String) = false
        }
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        val o = SendOrder.send("tx1".toByteArray(), stuck, saver, marks, {}, { String(it) }) as SendOrder.Outcome.TakenBack
        assertFalse("the checkpoint just written holds the send: not proven off disk", o.durable)
        assertTrue("its mark stands, so the next start removes it before anything can publish it", "tx1" in marks.all())
        // And a wallet that cannot be asked proves nothing either.
        val silent = object : SendOrder.Native by native {
            override fun removeTransaction(txid: String) = false
            override fun mayHold(txid: String): Boolean = error("no wallet")
        }
        marks.clear("tx1"); native.held.clear()
        saver.answers = mutableListOf(Result.FAILED, Result.WRITTEN)
        val o2 = SendOrder.send("tx1".toByteArray(), silent, saver, marks, {}, { String(it) }) as SendOrder.Outcome.TakenBack
        assertFalse(o2.durable)
        assertTrue("tx1" in marks.all())
    }

    @Test fun `the sweep publishes only a send held as valid`() {
        native.held += "tx7"; native.invalid += "tx7"
        assertEquals("held as invalid: the core would refuse it, and nothing publishes it", SendOrder.Republish.NOT_HELD, sweep("tx7"))
        assertTrue(sweepEvents.isEmpty())
        native.invalid -= "tx7"
        assertEquals(SendOrder.Republish.PUBLISHED, sweep("tx7"))
    }
}
