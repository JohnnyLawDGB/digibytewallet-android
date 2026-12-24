package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.SendMarks.What
import app.aroundtheblock.wallet.core.wallets.WalletScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal fun tx(c: Char) = c.toString().repeat(64)

/** A wallet's answers, as a map; `txid` -> [HeldTx] answer. */
internal class FakeWalletSends(
    var list: String? = "",
    val spends: MutableMap<String, List<String>> = mutableMapOf(),
    val held: MutableMap<String, Long> = mutableMapOf(),
) : WalletSends {
    val removed = mutableListOf<String>()
    var removes = true
    var onRemove: () -> Unit = {}
    val assets = mutableSetOf<String>()
    override fun details(): String? = list
    override fun inputs(txid: String): List<String>? = spends[txid]
    override fun heldHeight(txid: String): Long = held[txid] ?: HeldTx.NOT_HELD
    override fun digiDollar(txid: String) = false
    override fun asset(txid: String) = txid in assets
    val invalid = mutableSetOf<String>()
    val outs = mutableMapOf<String, List<String>>()
    override fun outputs(txid: String): List<String>? = outs[txid] ?: listOf("0|100000|00")
    override fun valid(txid: String) = txid !in invalid
    override fun remove(txid: String): Boolean { onRemove(); if (removes) removed += txid; return removes }
    fun row(txid: String, height: Long = InFlightSend.TX_UNCONFIRMED, sent: Long = 1_000L, received: Long = 300L, fee: String = "100") {
        list = listOf(list.orEmpty(), "$txid|-1|$fee|$height|1700000000|$sent|$received").filter { it.isNotEmpty() }.joinToString("\n")
    }
}

/** TX-QUEUE PR 5 (design 7.1): the marks store, the marked removal, the rebuild's notes and the notices. */
class SendMarksTest {

    /** The guard outlives a wipe in this JVM. */
    @org.junit.After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val root by lazy { tmp.newFolder() }
    private val pair by lazy { filePrefsContext(root) }
    private val ctx: Context get() = pair.first
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private fun identity(v: String?) = prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", v)
    private fun marks() = SendMarks(ctx, scope)
    private fun onDisk() = File(root, "shared_prefs/dgb_send_marks.xml")

    private val a = tx('a'); private val b = tx('b'); private val c = tx('c')
    private val mark = Mark(Kind.REMOVED, a, What.DGB, 5_000_000_000L, "dgb1q|odd", 7L)

    // ── the store ──

    @Test fun `marks round trip, and every write is on disk when it answers`() {
        identity("me")
        assertTrue(marks().add(listOf(mark, Mark(Kind.NOTE, b, What.ASSET, timeMs = 8L))))
        val text = onDisk().readText()
        assertTrue(a in text && b in text)
        assertEquals(listOf(mark, Mark(Kind.NOTE, b, What.ASSET, timeMs = 8L)), marks().read().marks)
        prefs("dgb_send_marks").refuseWrites = true
        assertFalse("a write that did not land was called landed", marks().add(listOf(Mark(Kind.NOTE, c))))
        assertFalse(marks().markRestored())
    }

    @Test fun `reading an absent store creates no file`() {
        identity("me")
        assertEquals(SendMarks.View(), marks().read())
        assertTrue(marks().forget(a) && marks().clear() && marks().prune { true } && marks().drop(Kind.NOTE, listOf(a)))
        assertFalse(onDisk().exists())
    }

    @Test fun `another wallet's marks are never shown and are deleted`() {
        identity("them"); marks().add(listOf(mark)); marks().markRestored()
        identity("me")
        assertEquals(SendMarks.View(), marks().read())
        assertTrue(prefs("dgb_send_marks").all.isEmpty())
        // And a write over them keeps none.
        identity("them"); marks().add(listOf(mark))
        identity("me"); marks().add(listOf(Mark(Kind.NOTE, b)))
        assertEquals(listOf(b), marks().read().marks.map { it.txid })
    }

    @Test fun `an identity that cannot be read shows nothing, writes nothing and deletes nothing`() {
        identity("me"); marks().add(listOf(mark))
        identity(null)
        val v = marks().read()
        assertFalse(v.readable)
        assertTrue(v.marks.isEmpty())
        assertFalse(marks().add(listOf(Mark(Kind.NOTE, b))))
        assertFalse(marks().forget(a))
        assertTrue("the sweep leaves what it cannot check", marks().blocksRepublish(b))
        identity("me")
        assertEquals(listOf(mark), marks().read().marks)
    }

    @Test fun `a mark that cannot be read stays, is counted, and the others are shown`() {
        identity("me"); marks().add(listOf(mark))
        val p = prefs("dgb_send_marks")
        p.seed("removed.$b", 5L); p.seed("note.$c", "9|DGB|1|2||x"); p.seed("cancel.$c", "1|of a later version")
        val v = marks().read()
        assertEquals(listOf(mark), v.marks)
        assertEquals(setOf("removed.$b", "note.$c", "cancel.$c"), v.unreadable)
        assertTrue(p.contains("removed.$b"))
        assertTrue(marks().blocksRepublish(a) && marks().blocksRepublish(b) && marks().blocksRepublish(c))
        assertFalse(marks().blocksRepublish(tx('d')))
    }

    @Test fun `a fresh send of the same bytes ends what was marked about the earlier one`() {
        identity("me")
        marks().add(listOf(mark, Mark(Kind.NOTE, b)))
        marks().acknowledge(listOf(a), listOf(a), restored = false)
        assertTrue(marks().forget(a))
        val v = marks().read()
        assertEquals(listOf(b), v.marks.map { it.txid })
        assertFalse(v.removedAcknowledged(a) || v.missingAcknowledged(a))
        marks().add(listOf(mark))
        prefs("dgb_send_marks").refuseWrites = true
        assertFalse(marks().forget(a))
    }

    @Test fun `a confirmed send's marks and acknowledgements go, the others stay`() {
        identity("me")
        marks().add(listOf(mark, Mark(Kind.NOTE, b)))
        marks().acknowledge(listOf(a), listOf(b), false)
        assertTrue(marks().prune { if (it == b) error("cannot tell") else it == a })
        val v = marks().read()
        assertEquals(listOf(b), v.marks.map { it.txid })
        assertTrue(v.missingAcknowledged(b))
        assertFalse(v.removedAcknowledged(a))
    }

    // ── the removal ──

    private inner class FakeSaver : SendOrder.Saver {
        var depth = 0; var saves = 0
        var answer = WalletTxPersister.Result.WRITTEN
        override fun <T> withSaveLock(block: () -> T): T { depth++; try { return block() } finally { depth-- } }
        override fun save(): WalletTxPersister.Result { saves++; return answer }
        override fun saveInFlight(txid: String, signedTx: ByteArray) = true
        override fun clearInFlight() = true
        override fun inFlightMayReplace(txid: String) = true
        override fun noteIntent(txid: String) = true
        override fun dropIntent(txid: String) = true
    }
    private val saver = FakeSaver()
    private val dropped = mutableListOf<String>()
    private var recordGone = true
    private var stop: () -> Boolean = { false }
    private fun remove(w: WalletSends) = SendRemoval.remove(
        a, w, marks(), { if (it == a) OutgoingTxStore.Record(600L, 100L, "dgb1qpayee") else null }, saver, { dropped += it; recordGone }, stop, nowMs = 9L,
    )
    private fun done(vararg t: String) = SendRemoval.Outcome.Done(t.toSet())

    @Test fun `a removal writes its mark first, names what went with it, and saves under the lock`() {
        identity("me")
        val w = FakeWalletSends()
        w.row(a); w.row(b, sent = 900L, received = 200L, fee = "50"); w.row(c, sent = 0L); w.row(tx('d'))
        w.spends[a] = listOf("${tx('9')}|0"); w.spends[b] = listOf("$a|1"); w.spends[c] = listOf("$b|0"); w.spends[tx('d')] = listOf("${tx('8')}|0")
        w.onRemove = {
            assertEquals("marked before it is removed", setOf(a, b), marks().read().of(Kind.REMOVED).map { it.txid }.toSet())
            assertEquals(1, saver.depth)
        }
        assertEquals(done(a, b, c), remove(w))
        assertEquals(listOf(a), w.removed)
        assertEquals(setOf(a, b, c), dropped.toSet())
        assertEquals(1, saver.saves)
        val byId = marks().read().of(Kind.REMOVED).associateBy { it.txid }
        assertEquals(Mark(Kind.REMOVED, a, What.DGB, 600L, "dgb1qpayee", 9L, inputs = setOf("${tx('9')}|0")), byId[a])
        assertEquals("from the wallet's own row", 650L, byId[b]!!.amountSats)
        assertNull("a receive is not a send of this wallet", byId[c])
    }

    @Test fun `a mark that does not land removes nothing`() {
        identity("me"); prefs("dgb_send_marks").refuseWrites = true
        val w = FakeWalletSends().apply { row(a) }
        assertEquals(SendRemoval.Outcome.Kept, remove(w))
        assertTrue(w.removed.isEmpty() && dropped.isEmpty())
    }

    @Test fun `a removal the wallet refuses takes its mark back`() {
        identity("me")
        val w = FakeWalletSends().apply { row(a); removes = false }
        assertEquals(SendRemoval.Outcome.Kept, remove(w))
        assertTrue(marks().read().marks.isEmpty())
    }

    @Test fun `a send beaten in a block is removed with no mark, one beaten by an unconfirmed one is marked`() {
        identity("me")
        val w = FakeWalletSends().apply { row(a); row(b, height = 24_000_000L); spends[a] = listOf("${tx('9')}|0"); spends[b] = listOf("${tx('9')}|0") }
        assertEquals(done(a), remove(w))
        assertTrue(marks().read().marks.isEmpty())
        val u = FakeWalletSends().apply { row(a); row(b); spends[a] = listOf("${tx('9')}|0"); spends[b] = listOf("${tx('9')}|0") }
        remove(u)
        assertEquals(listOf(a), marks().read().marks.map { it.txid })
        // Another output of the same transaction is not the same coin.
        assertFalse(SendRemoval.beatenInABlock(a, WalletSends.rows(w.list)!!) { if (it == a) listOf("x|0") else listOf("x|1") })
    }

    // ── the rebuild's notes ──

    private fun notes(w: WalletSends, unsettled: Set<String> = emptySet(), rolledBack: Set<String> = emptySet(), removed: Set<String> = emptySet()) =
        SendsInFlightNote.of(w, unsettled, { null }, rolledBack, removed, 1L)?.map { it.txid }

    @Test fun `every send in flight and every unsettled record is noted`() {
        val w = FakeWalletSends()
        w.row(a); w.row(b, height = 24_000_000L); w.row(c, sent = 0L)
        assertEquals(listOf(a, tx('d')), notes(w, setOf(tx('d'))))
        assertEquals("told it was never sent, or already marked", emptyList<String>(), notes(w, setOf(tx('d')), setOf(a), setOf(tx('d'))))
        w.spends[a] = listOf("z|0"); w.spends[b] = listOf("z|0")
        assertEquals("beaten in a block", emptyList<String>(), notes(w))
    }

    @Test fun `a list that cannot be read stops the rebuild`() {
        assertNull(notes(FakeWalletSends(list = null)))
        assertNull(notes(FakeWalletSends(list = "$a|1|2")))
        assertEquals(emptyList<String>(), notes(FakeWalletSends(list = "")))
    }

    // ── the notices ──

    private fun owed(v: SendMarks.View, records: List<Mark> = emptyList(), held: (String) -> HeldTx.State = { HeldTx.State.NOT_HELD }) =
        SendNotices.owed(v, records, held)

    @Test fun `a removed, a noted and a recorded send the wallet lacks are each owed once, until its card is cleared`() {
        identity("me")
        val note = Mark(Kind.NOTE, b, What.DGB, 5L, "dgb1qb")
        marks().add(listOf(mark, note, Mark(Kind.NOTE, a))); marks().markRestored()
        val bare = Mark(Kind.NOTE, b)
        val all = owed(marks().read(), listOf(bare))
        assertEquals(listOf(SendNotice.Removed(mark), SendNotice.Missing(note), SendNotice.Restored), all)
        // "I understand" lets one send go on: only the restore's notice, said once, does not come back.
        assertTrue(SendNotices.understood(ctx, scope, all))
        assertEquals(all.take(2), owed(marks().read(), listOf(bare)))
        // Clearing one card ends that one.
        assertTrue(SendNotices.clearCard(ctx, scope, all[0]))
        assertEquals(all.subList(1, 2), owed(marks().read(), listOf(bare)))
        assertTrue(SendNotices.clearCard(ctx, scope, all[1]))
        assertEquals(emptyList<SendNotice>(), owed(marks().read(), listOf(bare)))
        // A rebuild that notes it again does not ask again; a second removal does.
        marks().add(listOf(note)); assertEquals(emptyList<SendNotice>(), owed(marks().read()))
        marks().add(listOf(mark)); assertEquals(listOf(SendNotice.Removed(mark)), owed(marks().read()))
    }

    @Test fun `a send the wallet holds is in its history, and an unknown answer is not`() {
        identity("me"); marks().add(listOf(mark, Mark(Kind.NOTE, b)))
        val v = marks().read()
        for (s in listOf(HeldTx.State.VALID, HeldTx.State.INVALID)) assertEquals(emptyList<SendNotice>(), owed(v) { s })
        assertEquals(2, owed(v) { HeldTx.State.UNKNOWN }.size)
        assertEquals(2, owed(v) { error("no wallet") }.size)
    }

    @Test fun `marks that cannot be read are said, never taken for none`() {
        assertEquals(listOf(SendNotice.Unreadable), owed(SendMarks.View(readable = false)))
        assertEquals(listOf(SendNotice.Unreadable), owed(SendMarks.View(unreadable = setOf("x"))))
    }

    @Test fun `the live read takes unsettled and missing records, not this process's intents nor rolled-back sends`() {
        identity("me")
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 5L, 1L, "dgb1qa"); store.record(b, 6L, 1L, "dgb1qb"); store.markMissing(b)
        store.noteIntent(c)
        store.record(tx('d'), 7L, 1L, "dgb1qd"); app.aroundtheblock.wallet.core.RolledBackSends(ctx, scope).add(tx('d'))
        store.record(tx('e'), 8L, 1L, "dgb1qe"); store.markSettled(tx('e'))
        fun ids() = SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }.map { (it as SendNotice.Missing).send.payee }
        assertEquals(listOf("dgb1qa", "dgb1qb"), ids())
        assertEquals(emptyList<SendNotice>(), SendNotices.read(ctx, scope) { 5L })
        // Whose records they are cannot be told: no payee is shown.
        identity(null)
        assertEquals(listOf(SendNotice.Unreadable), SendNotices.read(ctx, scope) { HeldTx.NOT_HELD })
    }

    @Test fun `marks are pruned at three confirmations by the gate's mark, not before`() {
        identity("me"); marks().add(listOf(mark, Mark(Kind.NOTE, b)))
        val native = object : InFlightSend.Native {
            override fun heldHeight(txid: String) = if (txid == a) 98L else 99L
            override fun place(signedTx: ByteArray, timestampSec: Long) = -1
            override fun verifiedMark() = 100L
        }
        SendNotices.prune(ctx, scope, native)
        assertEquals(listOf(b), marks().read().marks.map { it.txid })
    }

    // ── the records ──

    @Test fun `a missing record is out of the sweep, durable, kept, and settled only by markSettled`() {
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 5L, 1L, "dgb1qa"); store.markSettled(a)
        assertTrue(store.markMissing(a))
        assertEquals(emptySet<String>(), store.pendingTxids())
        assertEquals(setOf(a), store.missingTxids())
        assertFalse(store.isSettled(a))
        assertEquals("dgb1qa", store.lookup(a)!!.toAddress)
        store.markSettled(a)
        assertEquals(emptySet<String>(), store.missingTxids())
        prefs("dgb_outgoing_tx").refuseWrites = true
        assertFalse(store.markMissing(a))
    }

    @Test fun `the same send made again is looked after again`() {
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 5L, 1L, "dgb1qa"); store.markSettled(a); store.noteIntent(a)
        assertEquals(setOf(a), store.pendingTxids())
        store.markMissing(a); store.record(a, 5L, 1L, "dgb1qa")
        assertEquals(setOf(a), store.pendingTxids())
        assertEquals(emptySet<String>(), store.missingTxids())
    }

    @Test fun `the other network's sends are neither pending, missing nor cleared here`() {
        val main = OutgoingTxStore(ctx, scope); val test = OutgoingTxStore(ctx, WalletScope.legacy(true))
        main.record(a, 5L, 1L, "dgb1qa"); test.record(b, 5L, 1L, "dgbt1qb"); test.markMissing(b)
        // Recorded before PR 5: no network named.
        prefs("dgb_outgoing_tx").apply { seed("$c.sent", 1L); seed("$c.to", "dgbt1qc") }
        assertEquals(setOf(a), main.pendingTxids()); assertEquals(emptySet<String>(), main.missingTxids())
        assertEquals(setOf(c), test.pendingTxids()); assertEquals(setOf(b), test.missingTxids())
        main.clearAll()
        assertNull(main.lookup(a)); assertEquals(setOf(b), test.missingTxids())
        assertTrue(test.clearEveryNetwork()); assertTrue(prefs("dgb_outgoing_tx").all.isEmpty())
    }

    // ── the order and the in-flight record ──

    @Test fun `the sweep leaves a removed send alone, and a fresh send of the same bytes is published again`() {
        identity("me"); marks().add(listOf(mark))
        val persister = WalletTxPersister(ctx, scope = scope)
        val native = object : SendOrder.Native {
            override fun txidOf(signedTx: ByteArray) = a
            override fun registerSend(signedTx: ByteArray) = SendOrder.HELD
            override fun removeTransaction(txid: String) = true
            override fun mayHold(txid: String) = true
            override fun holdsValid(txid: String) = true
            override fun strandedGroup(txid: String, planned: Collection<String>) = StrandedGroup(StrandedGroup.ADDED, listOf(StrandedGroup.Step(txid, true)))
        }
        val real = SendOrder.Saver.Of(persister)
        fun sweep() = SendOrder.republishStranded(a, real, persister.rolledBackSends(), native, fetch = { ByteArray(1) }, publish = { true })
        assertEquals(SendOrder.Republish.MARKED, sweep())
        val saved = object : SendOrder.Saver by real { override fun save() = WalletTxPersister.Result.WRITTEN }
        assertEquals(SendOrder.Outcome.Sent(a, true), SendOrder.send(ByteArray(1), native, saved, persister.rolledBackSends(), {}, { a }))
        assertEquals(SendOrder.Republish.PUBLISHED, sweep())
        // A mark that cannot be deleted: the send is taken back, not published.
        marks().add(listOf(mark)); prefs("dgb_send_marks").refuseWrites = true
        var published = false
        val out = SendOrder.send(ByteArray(1), native, saved, persister.rolledBackSends(), {}, { published = true; a })
        assertTrue(out is SendOrder.Outcome.TakenBack); assertFalse(published)
    }

    @Test fun `a record the wallet never takes is marked missing before its file goes`() {
        val record = InFlightSend.Record(a, ByteArray(3), 1L)
        val native = object : InFlightSend.Native {
            override fun heldHeight(txid: String) = HeldTx.NOT_HELD
            override fun place(signedTx: ByteArray, timestampSec: Long) = 1
            override fun verifiedMark() = 0L
        }
        val log = mutableListOf<String>()
        fun tend(lands: Boolean) = InFlightSend.tend(record, InFlightSend.Placement.PENDING, true, native,
            noteMissing = { log += "missing $it"; lands }) { log += "delete"; true }.second
        assertEquals(InFlightSend.Tended.STILL_PENDING, tend(false))
        assertEquals(listOf("missing $a"), log); log.clear()
        assertEquals(InFlightSend.Tended.DELETED_UNPLACED_AT_TIP, tend(true))
        assertEquals(listOf("missing $a", "delete"), log)
        // Wired: the settled record of that send comes back as missing.
        val store = OutgoingTxStore(ctx, scope); store.record(a, 1L, 1L, "dgb1qa"); store.markSettled(a)
        InFlightSend.write(ctx, record, scope)
        assertEquals(InFlightSend.Tended.DELETED_UNPLACED_AT_TIP, InFlightSend.tend(ctx, true, scope, native))
        assertEquals(setOf(a), store.missingTxids())
    }

    @Test fun `the sweep looks at the in-flight record's send, settled or not`() {
        val record = InFlightSend.Record(a, ByteArray(3), 1L)
        assertEquals(setOf(a, b), InFlightSend.sweepLooksAt(setOf(b), Result.success(record)))
        assertEquals(setOf(b), InFlightSend.sweepLooksAt(setOf(b), Result.success(null)))
        assertEquals(setOf(b), InFlightSend.sweepLooksAt(setOf(b), Result.failure(Exception())))
    }

    // ── a removal that did not finish ──

    private val record = OutgoingTxStore.Record(1L, 1L, "dgb1q")
    private fun sweepMark() = marks().blocksRepublish(a)

    @Test fun `a removal whose save did not land is not done, and the next load gives the send back to the sweep`() {
        identity("me")
        for (answer in listOf(WalletTxPersister.Result.FAILED, WalletTxPersister.Result.EMPTY, WalletTxPersister.Result.ABORTED)) {
            marks().clear(); saver.answer = answer
            assertEquals("$answer", SendRemoval.Outcome.NotSaved(setOf(a)), remove(FakeWalletSends().apply { row(a) }))
            assertFalse(marks().read().marks.single().overLimit)
            // The loaded wallet holds it again: kept, whatever the limit, published as before, and its evidence stays.
            for (over in listOf(false, true)) {
                marks().removedToNotes(listOf(a)); marks().clear(); marks().add(listOf(mark))
                val w = FakeWalletSends(held = mutableMapOf(a to 0L))
                SendRemoval.resolveAtLoad(w, marks(), over)
                assertTrue(w.removed.isEmpty())
                assertFalse("nothing would ever publish it", sweepMark())
                assertEquals(listOf(Kind.NOTE), marks().read().marks.map { it.kind })
                assertEquals("told again if it is lost", 1, owed(marks().read()).size)
            }
        }
    }

    @Test fun `an in-flight record that stays means the removal is not done`() {
        identity("me"); recordGone = false
        assertEquals(SendRemoval.Outcome.NotSaved(setOf(a)), remove(FakeWalletSends().apply { row(a) }))
    }

    @Test fun `above the limit a finished removal is finished again at each load, and said once`() {
        identity("me"); saver.answer = WalletTxPersister.Result.REFUSED_OVER_LIMIT
        assertEquals(done(a), remove(FakeWalletSends().apply { row(a) }))
        SendNotices.clearCard(ctx, scope, owed(marks().read()).single())
        repeat(3) {
            val w = FakeWalletSends(held = mutableMapOf(a to 0L))
            SendRemoval.resolveAtLoad(w, marks(), overLimit = true)
            assertEquals(listOf(a), w.removed)
            assertEquals(Kind.REMOVED, marks().read().marks.single().kind)
            assertTrue(owed(marks().read()).isEmpty())
        }
        // One the wallet will not let go of is looked after again instead.
        SendRemoval.resolveAtLoad(FakeWalletSends(held = mutableMapOf(a to 0L)).apply { removes = false }, marks(), true)
        assertFalse(sweepMark())
        // Above the limit the mark is what keeps it out: a mark not finished is a removal not done.
        marks().clear(); prefs("dgb_send_marks")
        val w = FakeWalletSends().apply { row(a); onRemove = { prefs("dgb_send_marks").refuseNextWrites = 1 } }
        assertEquals(SendRemoval.Outcome.NotSaved(setOf(a)), remove(w))
    }

    @Test fun `a send that came back and was saved, or confirmed, is never removed at a load`() {
        identity("me")
        for (height in listOf(0L, HeldTx.INVALID, 24_000_000L, HeldTx.NOT_HELD, HeldTx.UNKNOWN)) {
            marks().clear(); marks().add(listOf(mark.copy(overLimit = true)))
            val w = FakeWalletSends(held = mutableMapOf(a to height))
            SendRemoval.resolveAtLoad(w, marks(), overLimit = false)
            assertTrue(w.removed.isEmpty())
            val back = height == 0L || height == HeldTx.INVALID
            assertEquals("$height", if (back) Kind.NOTE else Kind.REMOVED, marks().read().marks.single().kind)
        }
        val w = FakeWalletSends(held = mutableMapOf(a to 24_000_000L))
        SendRemoval.resolveAtLoad(w, marks(), overLimit = true)
        assertTrue(w.removed.isEmpty())
    }

    @Test fun `a mark that did not land is undone in memory too`() {
        identity("me"); marks().add(listOf(Mark(Kind.NOTE, b))); marks().markRestored()
        val before = marks().read()
        prefs("dgb_send_marks").refuseNextWrites = 1
        assertEquals(SendRemoval.Outcome.Kept, remove(FakeWalletSends().apply { row(a) }))
        assertEquals(before, marks().read())
        assertFalse(sweepMark())
        marks().add(listOf(Mark(Kind.NOTE, c)))
        assertFalse("a later write put it on disk", "removed.$a" in onDisk().readText())
    }

    // ── a wipe ──

    @Test fun `a wipe stops a removal before its mark, before the removal and before the save`() {
        identity("me")
        val persister = WalletTxPersister(ctx, object : WalletTxPersister.Source {
            override fun transactionCount() = 1L
            override fun serialized() = byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7)
            override fun holds(txid: String) = false
        }, scope = scope)
        val file = app.aroundtheblock.wallet.core.sync.SavedTransactionsStore.file(ctx, scope)
        val guard = app.aroundtheblock.wallet.core.WipeGuard
        fun run(w: WalletSends, stop: () -> Boolean) =
            SendRemoval.remove(a, w, marks(), { record }, SendOrder.Saver.Of(persister), { dropped += it; true }, stop)
        for (asked in 0..2) {
            marks().clear(); var n = 0
            val w = FakeWalletSends().apply { row(a) }
            val out = run(w) { n++ >= asked }
            assertEquals(if (asked < 2) SendRemoval.Outcome.Kept else SendRemoval.Outcome.NotSaved(setOf(a)), out)
            assertEquals("stopped at $asked", asked == 0, marks().read().marks.isEmpty())
            assertEquals(asked == 2, w.removed.isNotEmpty())
            assertFalse(file.exists())
            assertTrue("a stopped removal went on", dropped.isEmpty())
        }
        // The erase lands inside the native removal: the wipe has ended, and still nothing is put back.
        marks().clear(); prefs("dgb_send_marks").let { pair.second.delete("dgb_send_marks") }
        val w = FakeWalletSends().apply { row(a); onRemove = { guard.begin(); pair.second.delete("dgb_send_marks"); guard.end(false) } }
        run(w, guard.stopSince())
        assertFalse("the removal wrote the wiped checkpoint back", file.exists())
        assertFalse(onDisk().exists())
        // While one runs, no writer writes, whoever asks.
        val store = OutgoingTxStore(ctx, scope)
        guard.begin()
        try {
            assertEquals(WalletTxPersister.Result.ABORTED, persister.persistCheckpoint())
            assertFalse(persister.saveInFlight(a, ByteArray(3)))
            assertFalse(marks().markRestored() || store.noteIntent(a) || store.markMissing(a) || store.dropIntent(a))
            store.record(a, 1L, 1L, "dgb1q"); store.markSettled(a); store.noteSweepAttempt(a, 1L); store.remove(a)
            assertFalse(app.aroundtheblock.wallet.core.RolledBackSends(ctx, scope).add(a))
        } finally { guard.end(false) }
        assertFalse(file.exists() || onDisk().exists() || InFlightSend.file(ctx, scope).exists())
        assertFalse(File(root, "shared_prefs/dgb_outgoing_tx.xml").exists())
        assertEquals(WalletTxPersister.Result.WRITTEN, persister.persistCheckpoint())
    }

    @Test fun `a wipe waits for the holder of a save lock, but not for ever`() {
        val held = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val t = Thread { WalletTxPersister.withSaveLock(scope) { held.countDown(); release.await() } }.apply { start() }
        held.await()
        assertFalse(WalletTxPersister.drainForWipe(50L))
        release.countDown(); t.join()
        assertTrue(WalletTxPersister.drainForWipe(1_000L))
    }

    // ── what is said ──

    @Test fun `an asset transfer is named as one, whoever recorded it, and a transfer to this wallet as that`() {
        identity("me")
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 6_000L, 1L, "dgb1qa", isAsset = true)
        prefs("dgb_outgoing_tx").apply { seed("$b.sent", 6_000L); seed("$b.to", "dgb1qb") }   // 4.1.5
        store.record(c, 70_000L, 1L, "dgb1qc", isSelfTransfer = true)
        val said = SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }.map { (it as SendNotice.Missing).send }
        assertEquals(listOf(What.ASSET, What.ASSET, What.DGB), said.map { it.what })
        assertEquals(listOf(0L, 0L, 70_000L), said.map { it.amountSats })
        assertEquals(listOf(false, false, true), said.map { it.toSelf })
        val m = SendRemoval.describe(Kind.REMOVED, c, store.lookup(c), null, FakeWalletSends(), 1L)
        assertTrue(m.toSelf)
        marks().add(listOf(m)); assertEquals(m, marks().read().marks.single())
        assertEquals(What.ASSET, SendRemoval.describe(Kind.NOTE, a, store.lookup(a), null, FakeWalletSends(), 1L).what)
    }

    @Test fun `a send being made now is not called missing`() {
        identity("me")
        OutgoingTxStore(ctx, scope).record(a, 5L, 1L, "dgb1qa")
        var during: List<SendNotice>? = null
        val native = object : SendOrder.Native {
            override fun txidOf(signedTx: ByteArray) = a
            override fun registerSend(signedTx: ByteArray): Int { during = SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }; return SendOrder.GATE_REFUSED }
            override fun removeTransaction(txid: String) = true
            override fun mayHold(txid: String) = false
            override fun holdsValid(txid: String) = false
            override fun strandedGroup(txid: String, planned: Collection<String>) = StrandedGroup(StrandedGroup.ADDED, listOf(StrandedGroup.Step(txid, true)))
        }
        SendOrder.send(ByteArray(1), native, saver, app.aroundtheblock.wallet.core.RolledBackSends(ctx, scope), {}, { a })
        assertEquals(emptyList<SendNotice>(), during)
        assertEquals(1, SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }.size)
    }

    @Test fun `a blank list from a wallet that has transactions is a failed read`() {
        assertNull(WalletSends.listOrNull(" ") { 3 })
        assertNull(WalletSends.listOrNull("") { -1 })
        assertEquals("", WalletSends.listOrNull("") { 0 })
        assertEquals("x", WalletSends.listOrNull("x") { error("not asked") })
    }

    @Test fun `the rebuild's notes, wired, take pending and missing records and leave out what was never sent`() {
        identity("me")
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 5L, 1L, "dgb1qa"); store.record(b, 5L, 1L, "dgb1qb"); store.markMissing(b)
        store.record(c, 5L, 1L, "dgb1qc"); app.aroundtheblock.wallet.core.RolledBackSends(ctx, scope).add(c)
        prefs("dgb_outgoing_tx").apply { seed("${tx('d')}.sent", 1L); seed("${tx('d')}.to", "tSomeTestnetAddress") }
        assertTrue(SendsInFlightNote.write(ctx, scope, FakeWalletSends(), 1L))
        assertEquals(listOf(a, b), marks().read().of(Kind.NOTE).map { it.txid })
        // Its network is not known: not this rebuild's to clear.
        store.clearAll()
        assertEquals(setOf(tx('d')), store.allTxids())
    }

    @Test fun `a send of no known network is looked for on both and named on neither`() {
        identity("me")
        prefs("dgb_outgoing_tx").apply { seed("$a.sent", 5L); seed("$a.to", "tBase58testnet"); seed("$b.sent", 5L); seed("$b.to", "DMainnet") }
        val main = OutgoingTxStore(ctx, scope); val test = OutgoingTxStore(ctx, WalletScope.legacy(true))
        assertEquals(setOf(a, b), main.pendingTxids()); assertEquals(setOf(a), test.pendingTxids())
        fun said() = SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }.map { (it as SendNotice.Missing).send }
        assertEquals(listOf("", "DMainnet"), said().map { it.payee })
        main.markMissing(a)
        assertEquals("not having it does not make it mainnet's", setOf(a), test.pendingTxids())
        assertEquals("", said().first().payee)
        // The wallet that holds it says whose it is.
        test.noteSweepAttempt(a, 1L)
        assertEquals(emptySet<String>(), main.missingTxids())
    }

    @Test fun `a missing send with no record is missing again when its retry is taken back`() {
        val store = OutgoingTxStore(ctx, scope)
        store.noteIntent(a); store.markMissing(a)
        store.noteIntent(a); assertEquals(setOf(a), store.pendingTxids())
        store.dropIntent(a)
        assertEquals(setOf(a), store.missingTxids())
        // One an earlier process left, not yet called missing.
        prefs("dgb_outgoing_tx").seed("$b.intent", 1L)
        store.noteIntent(b); store.dropIntent(b)
        assertEquals(setOf(a, b), store.missingTxids())
        // A first try taken back leaves nothing, and a retry that went through ends it.
        store.noteIntent(c); store.dropIntent(c)
        store.noteIntent(a); store.record(a, 1L, 1L, "dgb1qa"); store.noteIntent(a); store.dropIntent(a)
        assertEquals(setOf(b), store.missingTxids())
    }

    @Test fun `a removal, wired, deletes the in-flight record of what it removed and no other`() {
        identity("me")
        InFlightSend.write(ctx, InFlightSend.Record(a, ByteArray(3), 1L), scope)
        fun wired(t: String) = SendRemoval.remove(ctx, scope, t, FakeWalletSends().apply { row(t) }, { false }, saver)
        assertEquals(done(b), wired(b)); assertTrue(InFlightSend.file(ctx, scope).exists())
        assertEquals(done(a), wired(a)); assertFalse(InFlightSend.file(ctx, scope).exists())
    }

    // ── a mark that has become false ──

    private val coin = "${tx('9')}|0"
    private fun native(mark: Long, held: Map<String, Long> = emptyMap()) = object : InFlightSend.Native {
        override fun heldHeight(txid: String) = held[txid] ?: HeldTx.NOT_HELD
        override fun place(signedTx: ByteArray, timestampSec: Long) = -1
        override fun verifiedMark() = mark
    }

    @Test fun `a removed send whose coin is spent deep in the chain is not warned about any more`() {
        identity("me")
        val store = OutgoingTxStore(ctx, scope)
        val child = tx('d')
        fun w(height: Long = 100L, spender: String = b, spends: String = coin, held: Long = HeldTx.NOT_HELD) =
            FakeWalletSends(held = mutableMapOf(a to held, child to HeldTx.NOT_HELD)).apply { row(spender, height = height); this.spends[spender] = listOf(spends) }
        fun start() {
            marks().clear()
            marks().add(listOf(mark.copy(inputs = setOf(coin, "${tx('8')}|1")), Mark(Kind.NOTE, child, inputs = setOf("$a|1")), Mark(Kind.NOTE, c)))
            store.record(a, 1L, 1L, "dgb1qa"); store.markMissing(a)
        }
        fun left(w: WalletSends, at: Long) = run { start(); SendNotices.prune(ctx, scope, native(at), w); marks().read().marks.map { it.txid }.toSet() }
        val all = setOf(a, child, c)
        assertEquals("2 confirmations", all, left(w(), 101L))
        assertEquals("3: it, and what was built on it, never confirm", setOf(c), left(w(), 102L))
        assertEquals("its record is settled too", emptySet<String>(), store.missingTxids())
        for ((why, wallet) in mapOf(
            "unconfirmed spend" to w(height = InFlightSend.TX_UNCONFIRMED), "another output" to w(spends = "${tx('9')}|1"),
            "its own confirmation" to w(spender = a), "held, so not settled here" to w(held = 0L), "invalid but held" to w(held = HeldTx.INVALID),
            "cannot be asked" to w(held = HeldTx.UNKNOWN), "no list" to w().apply { list = null }, "spend's inputs unread" to w().apply { spends.clear() },
        )) assertEquals(why, all, left(wallet, 10_000L))
        assertEquals("no verified mark", all, left(w(), 0L))
    }

    @Test fun `a removal records the coins of the send, and a mark without them is kept`() {
        identity("me")
        remove(FakeWalletSends().apply { row(a); spends[a] = listOf(coin) })
        assertEquals(setOf(coin), marks().read().marks.single().inputs)
        assertEquals(emptySet<String>(), SendRemoval.neverToConfirm(listOf(Mark(Kind.NOTE, a)), FakeWalletSends().apply { row(b, height = 1L) }, 100L))
    }

    @Test fun `marking a send again keeps only what was known of it`() {
        identity("me")
        val old = Mark(Kind.REMOVED, a, What.ASSET, 0L, "dgb1qold", 5L, toSelf = true, inputs = setOf(coin), overLimit = true)
        marks().add(listOf(old))
        marks().add(listOf(Mark(Kind.REMOVED, a, What.DGB, 7L, timeMs = 9L)))
        assertEquals(old.copy(timeMs = 9L, overLimit = false), marks().read().marks.single())
        val known = Mark(Kind.REMOVED, a, What.DGB, 7L, "dgb1qnew", 11L)
        marks().add(listOf(known))
        assertEquals(known.copy(inputs = setOf(coin)), marks().read().marks.single())
    }

    /** Removed above the limit, back, removed again and the process dies before it is done: it was not done. */
    @Test fun `a second removal that does not finish is not taken for the first one`() {
        identity("me"); saver.answer = WalletTxPersister.Result.REFUSED_OVER_LIMIT
        val unnamed = { w: WalletSends, stopAt: () -> Boolean ->
            SendRemoval.remove(a, w, marks(), { null }, saver, { true }, stopAt, nowMs = 9L)
        }
        marks().add(listOf(mark.copy(overLimit = true)))
        var asked = 0
        unnamed(FakeWalletSends().apply { row(a) }) { asked++ >= 2 }
        val w = FakeWalletSends(held = mutableMapOf(a to 0L))
        SendRemoval.resolveAtLoad(w, marks(), overLimit = true)
        assertTrue("an unfinished removal was repeated", w.removed.isEmpty())
        assertFalse(sweepMark())
    }

    /** Removed under the limit, where the checkpoint was written without it; it came back; then the wallet grew. */
    @Test fun `a removal finished under the limit is not repeated once the wallet is above it`() {
        identity("me")
        assertEquals(done(a), remove(FakeWalletSends().apply { row(a) }))
        val w = FakeWalletSends(held = mutableMapOf(a to 0L))
        SendRemoval.resolveAtLoad(w, marks(), overLimit = true)
        assertTrue("a send that came back from the network was removed at a load", w.removed.isEmpty())
        assertEquals(Kind.NOTE, marks().read().marks.single().kind)
    }

    // ── whose the records are ──

    @Test fun `records known to be another wallet's are given to no reader, and the next write drops them`() {
        identity("them")
        val store = OutgoingTxStore(ctx, scope)
        store.record(a, 5L, 1L, "dgb1qthem"); store.noteIntent(b); store.record(c, 5L, 1L, "dgb1qthem"); store.markMissing(c)
        assertEquals("them", store.owner())
        identity("me")
        assertNull(store.lookup(a)); assertNull(store.lookup(c))
        assertTrue(store.pendingTxids().isEmpty() && store.missingTxids().isEmpty() && store.allTxids().isEmpty())
        assertFalse(store.intentWaits(b))
        assertEquals(emptyList<SendNotice>(), SendNotices.read(ctx, scope) { HeldTx.NOT_HELD })
        store.record(tx('d'), 1L, 1L, "dgb1qme")
        assertEquals("me", store.owner())
        assertFalse(prefs("dgb_outgoing_tx").all.values.contains("dgb1qthem"))
        // Not known to be another's: an identity that cannot be read now, or a file from before PR 5.
        identity(null); assertEquals("dgb1qme", store.lookup(tx('d'))!!.toAddress)
        prefs("dgb_outgoing_tx").edit().remove("owner").commit()
        identity("me"); assertEquals("dgb1qme", store.lookup(tx('d'))!!.toAddress)
    }

    @Test fun `m, n and 2 payees are testnet, and missing on one network does not stop the other`() {
        val main = OutgoingTxStore(ctx, scope); val test = OutgoingTxStore(ctx, WalletScope.legacy(true))
        for ((t, to) in listOf(a to "mPayee", b to "nPayee", c to "2Payee")) prefs("dgb_outgoing_tx").apply { seed("$t.sent", 5L); seed("$t.to", to) }
        assertEquals(emptySet<String>(), main.pendingTxids()); assertEquals(setOf(a, b, c), test.pendingTxids())
        val u = tx('d')
        prefs("dgb_outgoing_tx").apply { seed("$u.sent", 5L); seed("$u.to", "xUnknown") }
        main.markMissing(u)
        assertEquals(setOf(u), main.missingTxids()); assertEquals(emptySet<String>(), main.pendingTxids())
        assertEquals("its own network still publishes it", setOf(a, b, c, u), test.pendingTxids())
        assertEquals(emptySet<String>(), test.missingTxids())
        main.noteIntent(u); assertEquals(emptySet<String>(), main.missingTxids())
        main.dropIntent(u); assertEquals(setOf(u), main.missingTxids())
    }

    /** Above the limit the mark is also what keeps the send out of the wallet: it outlives its notice. */
    @Test fun `a dead send removed above the limit is not said, and stays removed at every load`() {
        identity("me")
        marks().add(listOf(mark.copy(inputs = setOf(coin), overLimit = true)))
        val store = OutgoingTxStore(ctx, scope); store.record(a, 1L, 1L, "dgb1qa"); store.markMissing(a)
        assertEquals(1, owed(marks().read()).size)
        repeat(2) { load ->
            val frozen = FakeWalletSends(held = mutableMapOf(a to 0L))
            SendRemoval.resolveAtLoad(frozen, marks(), overLimit = true)
            assertEquals("load $load", listOf(a), frozen.removed)
            val synced = FakeWalletSends().apply { row(b, height = 100L); spends[b] = listOf(coin) }
            repeat(2) { SendNotices.prune(ctx, scope, native(200L), synced) }
            assertEquals(emptyList<SendNotice>(), SendNotices.read(ctx, scope) { HeldTx.NOT_HELD })
            assertTrue(marks().read().marks.single().overLimit)
        }
        assertEquals(emptySet<String>(), store.missingTxids())
        // Removed anew, it is said anew; confirmed after all, its mark has nothing left to do.
        marks().add(listOf(mark)); assertEquals(1, owed(marks().read()).size)
        marks().add(listOf(mark.copy(overLimit = true)))
        SendNotices.prune(ctx, scope, native(200L, mapOf(a to 100L)), FakeWalletSends(held = mutableMapOf(a to 100L)))
        assertTrue(marks().read().marks.isEmpty())
    }

    // ── what goes with a removal ──

    @Test fun `a removal whose dependents cannot be told does nothing at all`() {
        identity("me")
        fun w(build: FakeWalletSends.() -> Unit) = FakeWalletSends().apply { row(a); spends[a] = listOf(coin); build() }
        val full = (1..99).map { "%064x".format(it) }
        for ((why, wallet) in mapOf(
            "no list" to w { list = null },
            "a list that does not read" to w { list += "\n$b|1|2" },
            "a dependent's inputs unread" to w { row(b) },
            "a receive's too: it may spend this send" to w { row(b, sent = 0L) },
            "a list that does not have the send" to FakeWalletSends(),
            "a full list with nothing confirmed: it may be cut off" to w { for (t in full) { row(t); spends[t] = listOf("${tx('7')}|0") } },
        )) {
            dropped.clear(); saver.saves = 0
            assertEquals(why, SendRemoval.Outcome.Kept, remove(wallet))
            assertTrue(why, wallet.removed.isEmpty() && dropped.isEmpty() && saver.saves == 0 && marks().read().marks.isEmpty())
        }
        assertNull("the question itself, with no list", SendRemoval.goesWith(a, null) { listOf(coin) })
        // A confirmed row in a full list: every unconfirmed one is there. Its own inputs are not needed.
        assertEquals(done(a), remove(w { for (t in full.drop(1)) { row(t); spends[t] = listOf("${tx('7')}|0") }; row(full[0], height = 5L) }))
        marks().clear()
        assertEquals("99 rows are all there is", done(a), remove(w { for (t in full.drop(1)) { row(t); spends[t] = listOf("${tx('7')}|0") } }))
    }

    // ── records whose owner has not been decided ──

    @Test fun `nothing is written over records no unlock has judged, and a send then is taken back unpublished`() {
        identity("me")
        val store = OutgoingTxStore(ctx, scope)
        for (name in listOf("v1:abc", "?abc")) {
            prefs("dgb_outgoing_tx").apply { edit().clear().commit(); seed("$b.sent", 5L); seed("$b.to", "dgb1qwhose"); seed("owner", name) }
            val before = prefs("dgb_outgoing_tx").all
            assertNull(store.lookup(b)); assertFalse(store.noteIntent(a)); assertFalse(store.markMissing(a))
            store.record(a, 1L, 1L, "dgb1qa"); store.remove(b)
            assertEquals(before, prefs("dgb_outgoing_tx").all)
            val held = mutableSetOf<String>(); var published = false
            val native = object : SendOrder.Native {
                override fun txidOf(signedTx: ByteArray) = a
                override fun registerSend(signedTx: ByteArray): Int { held += a; return SendOrder.HELD }
                override fun removeTransaction(txid: String) = held.remove(txid)
                override fun mayHold(txid: String) = txid in held
                override fun holdsValid(txid: String) = txid in held
                override fun strandedGroup(txid: String, planned: Collection<String>) = null
            }
            val persister = WalletTxPersister(ctx, object : WalletTxPersister.Source {
                override fun transactionCount() = 1L
                override fun serialized() = byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7)
                override fun holds(txid: String) = txid in held
            }, scope = scope)
            val out = SendOrder.send(ByteArray(1), native, SendOrder.Saver.Of(persister), persister.rolledBackSends(), {}, { published = true; a })
            assertEquals(SendOrder.Outcome.TakenBack(a, durable = true), out)
            assertFalse(published); assertTrue(held.isEmpty()); assertTrue(persister.rolledBackSends().all().isEmpty())
            // Judged, with the new name refused: read now, and named by the next write.
            prefs("dgb_outgoing_tx").refuseNextWrites = 1
            store.judgedMine("me")
            assertEquals(name, store.owner())
            assertEquals("dgb1qwhose", store.lookup(b)!!.toAddress); assertEquals(setOf(b), store.pendingTxids())
            assertTrue(store.noteIntent(a))
            assertEquals("me", store.owner()); assertEquals("dgb1qwhose", store.lookup(b)!!.toAddress)
            // The verdict was for that wallet and that name alone.
            identity("other"); assertNull(store.lookup(b)); identity("me")
        }
    }

    // ── what a notification said (PR 10) ──

    @Test fun `what a notification said is on disk, names nothing else, and is not a mark about the send`() {
        identity("me")
        assertTrue(marks().read().lateTold.isEmpty())
        assertFalse("reading made a file", onDisk().exists())
        assertTrue(marks().tellLate(listOf(a)) { true } && marks().tellLost(listOf(b)))
        assertEquals(mapOf("owner" to "me", "told.late.$a" to 1, "told.lost.$b" to 1), prefs("dgb_send_marks").all)
        val v = SendMarks(ctx, scope).read()
        assertEquals(setOf(a), v.lateTold); assertEquals(setOf(b), v.lostTold)
        assertTrue(v.unreadable.isEmpty() && !v.blocksRepublish(a) && !v.blocksRepublish(b))
        assertTrue(SendNotices.owed(v, emptyList(), { HeldTx.State.VALID }).isEmpty())
        prefs("dgb_send_marks").refuseWrites = true
        assertFalse("a mark that did not land was called landed", marks().tellLate(listOf(c)) { true })
    }

    @Test fun `what was said of a send goes with the send, and of a cancel with the cancel`() {
        identity("me")
        marks().tellLate(listOf(a, b, c)) { true }
        assertTrue(marks().prune { it == a })                              // 3 confirmations
        assertEquals(setOf(b, c), marks().read().lateTold)
        assertTrue(marks().forget(b))                                     // the same bytes, sent anew
        assertEquals(setOf(c), marks().read().lateTold)
        val lost = SendMarks.Cancel(Mark(Kind.NOTE, a), cancelTxid = b, saved = true)
        marks().putCancel(a, lost); marks().tellLost(listOf(a))
        assertTrue(marks().prune { true })
        assertEquals("a cancel's own is not pruned from beside it", setOf(a), marks().read().lostTold)
        marks().putCancel(a, lost.copy(cancelTxid = "", saved = false))   // cancelled again
        assertTrue(marks().read().lostTold.isEmpty())
        marks().tellLost(listOf(a)); marks().putCancel(a, null)
        assertTrue(marks().read().lostTold.isEmpty())
    }

    @Test fun `once a wipe has begun nothing is noted as said`() {
        identity("me")
        app.aroundtheblock.wallet.core.WipeGuard.begin()
        assertFalse(marks().tellLate(listOf(a)) { true } || marks().tellLost(listOf(a)))
        assertFalse(onDisk().exists())
    }

    @Test fun `what is known to be so no more may be said again, three times in all`() {
        identity("me")
        repeat(5) {
            assertEquals("time ${it + 1}", it < 3, marks().tellLate(listOf(a)) { true })
            assertEquals(it < 3, marks().tellLost(listOf(b)))
            assertTrue(marks().untellLate(listOf(a), emptyList()) && marks().untellLost(listOf(b)))
            val v = SendMarks(ctx, scope).read()
            assertEquals("time ${it + 1}", if (it < 2) emptySet<String>() else setOf(a), v.lateTold)
            assertEquals(if (it < 2) emptySet<String>() else setOf(b), v.lostTold)
            assertEquals(setOf(a), v.lateNoted)
            assertTrue(v.unreadable.isEmpty())
        }
        assertTrue(marks().untellLate(emptyList(), gone = listOf(a)))
        assertTrue("nothing is kept of a send that is gone", marks().read().lateNoted.isEmpty())
        prefs("dgb_send_marks").refuseWrites = true
        assertTrue("nothing to write", marks().untellLate(listOf(c), listOf(c)))
        assertFalse(marks().tellLost(listOf(c)))
    }

    @Test fun `a send that was cancelled or confirmed since the look is not called late`() {
        identity("me")
        val asked = mutableListOf<Boolean>()
        val store = SendMarks(prefs("dgb_send_marks"), { "me" }, locked = { write -> locks++; write().also { locks-- } })
        assertFalse(store.tellLate(listOf(a)) { asked += locks > 0; false })
        assertEquals("asked under the save lock", listOf(true), asked)
        marks().putCancel(b, SendMarks.Cancel(Mark(Kind.NOTE, b), cancelTxid = a, saved = true))
        assertFalse("it is a cancel now", store.tellLate(listOf(a)) { true })
        assertTrue(store.tellLate(listOf(a, c)) { true })
        assertEquals(setOf(c), marks().read().lateTold)
    }
    private var locks = 0

    @Test fun `two looks at once are one saying`() {
        identity("me")
        assertTrue(marks().tellLate(listOf(a)) { true } && marks().tellLost(listOf(b)))
        assertFalse(marks().tellLate(listOf(a)) { true } || marks().tellLost(listOf(b)))
        assertTrue("another send is", marks().tellLate(listOf(a, c)) { true })
        assertEquals(mapOf("owner" to "me", "told.late.$a" to 1, "told.late.$c" to 1, "told.lost.$b" to 1), prefs("dgb_send_marks").all)
    }

    @Test fun `what was said goes with a send whose cancel won, and stays with one whose cancel was not made`() {
        identity("me")
        val asked = SendMarks.Cancel(Mark(Kind.NOTE, a), cancelTxid = b, saved = true)
        marks().tellLate(listOf(a)) { true }
        marks().putCancel(a, asked); marks().putCancel(a, null)
        assertEquals(setOf(a), marks().read().lateTold)
        marks().putCancel(a, asked); marks().putCancel(a, null, add = listOf(Mark(Kind.CANCELLED, a)))
        assertTrue(marks().read().lateNoted.isEmpty())
        marks().tellLate(listOf(a)) { true }
        marks().acknowledgeCancelled(a); marks().dropCancelled(listOf(a))
        assertTrue(marks().read().lateNoted.isEmpty())
    }
}
