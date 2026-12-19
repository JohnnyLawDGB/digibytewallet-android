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
    override fun remove(txid: String): Boolean { onRemove(); if (removes) removed += txid; return removes }
    fun row(txid: String, height: Long = InFlightSend.TX_UNCONFIRMED, sent: Long = 1_000L, received: Long = 300L, fee: String = "100") {
        list = listOf(list.orEmpty(), "$txid|-1|$fee|$height|1700000000|$sent|$received").filter { it.isNotEmpty() }.joinToString("\n")
    }
}

/** TX-QUEUE PR 5 (design 7.1): the marks store, the marked removal, the rebuild's notes and the notices. */
class SendMarksTest {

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
        p.seed("removed.$b", 5L); p.seed("note.$c", "9|DGB|x"); p.seed("cancel.$c", "1|of a later version")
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
        override fun <T> withSaveLock(block: () -> T): T { depth++; try { return block() } finally { depth-- } }
        override fun save(): WalletTxPersister.Result { saves++; return WalletTxPersister.Result.WRITTEN }
        override fun saveInFlight(txid: String, signedTx: ByteArray) = true
        override fun clearInFlight() = true
        override fun inFlightMayReplace(txid: String) = true
        override fun noteIntent(txid: String) = true
        override fun dropIntent(txid: String) = true
    }
    private val saver = FakeSaver()
    private val dropped = mutableListOf<String>()
    private fun remove(w: WalletSends) = SendRemoval.remove(
        a, w, marks(), { if (it == a) OutgoingTxStore.Record(600L, 100L, "dgb1qpayee") else null }, saver, { dropped += it }, nowMs = 9L,
    )

    @Test fun `a removal writes its mark first, names what went with it, and saves under the lock`() {
        identity("me")
        val w = FakeWalletSends()
        w.row(a); w.row(b, sent = 900L, received = 200L, fee = "50"); w.row(c, sent = 0L); w.row(tx('d'))
        w.spends[a] = listOf("${tx('9')}|0"); w.spends[b] = listOf("$a|1"); w.spends[c] = listOf("$b|0"); w.spends[tx('d')] = listOf("${tx('8')}|0")
        w.onRemove = {
            assertEquals("marked before it is removed", setOf(a, b), marks().read().of(Kind.REMOVED).map { it.txid }.toSet())
            assertEquals(1, saver.depth)
        }
        assertEquals(setOf(a, b, c), remove(w))
        assertEquals(listOf(a), w.removed)
        assertEquals(setOf(a, b, c), dropped.toSet())
        assertEquals(1, saver.saves)
        val byId = marks().read().of(Kind.REMOVED).associateBy { it.txid }
        assertEquals(Mark(Kind.REMOVED, a, What.DGB, 600L, "dgb1qpayee", 9L), byId[a])
        assertEquals("from the wallet's own row", 650L, byId[b]!!.amountSats)
        assertNull("a receive is not a send of this wallet", byId[c])
    }

    @Test fun `a mark that does not land removes nothing`() {
        identity("me"); prefs("dgb_send_marks").refuseWrites = true
        val w = FakeWalletSends().apply { row(a) }
        assertNull(remove(w))
        assertTrue(w.removed.isEmpty() && dropped.isEmpty())
    }

    @Test fun `a removal the wallet refuses takes its mark back`() {
        identity("me")
        val w = FakeWalletSends().apply { row(a); removes = false }
        assertNull(remove(w))
        assertTrue(marks().read().marks.isEmpty())
    }

    @Test fun `a send beaten in a block is removed with no mark, one beaten by an unconfirmed one is marked`() {
        identity("me")
        val w = FakeWalletSends().apply { row(a); row(b, height = 24_000_000L); spends[a] = listOf("${tx('9')}|0"); spends[b] = listOf("${tx('9')}|0") }
        assertEquals(setOf(a), remove(w))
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

    @Test fun `a removed, a noted and a recorded send the wallet lacks are each owed once, until acknowledged`() {
        identity("me")
        val note = Mark(Kind.NOTE, b, What.DGB, 5L, "dgb1qb")
        marks().add(listOf(mark, note, Mark(Kind.NOTE, a))); marks().markRestored()
        val bare = Mark(Kind.NOTE, b)
        val all = owed(marks().read(), listOf(bare))
        assertEquals(listOf(SendNotice.Removed(mark), SendNotice.Missing(note), SendNotice.Restored), all)
        assertTrue(SendNotices.acknowledge(ctx, scope, all))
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
        }
        val real = SendOrder.Saver.Of(persister)
        fun sweep() = SendOrder.republishStranded(a, real, persister.rolledBackSends(), native, { ByteArray(1) }, {})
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
}
