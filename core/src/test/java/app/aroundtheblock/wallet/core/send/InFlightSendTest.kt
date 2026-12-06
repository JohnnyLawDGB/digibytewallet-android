package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint
import app.aroundtheblock.wallet.core.sync.SavedTransactionsStore
import app.aroundtheblock.wallet.core.sync.fakeContext
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import io.mockk.every
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TX-QUEUE D7 (design 5.6, option A as corrected): a wallet above the 100,000-record checkpoint limit saves its
 * one send in flight in a record of its own, so the send is on disk before it is on the network for that wallet
 * too. Before this, such a wallet published without any save, and a process death after the publish left a send
 * on the network that the restarted wallet did not hold.
 */
class InFlightSendTest {

    @get:Rule val tmp = TemporaryFolder()

    private val scope = WalletScope.legacy(false)
    private val txid = "ab".repeat(32)
    private val tx = byteArrayOf(9, 8, 7, 6, 5)
    private val record = InFlightSend.Record(txid, tx, 1_700_000_000L)

    private fun ctx(): Context = fakeContext().also { c ->
        val dir = tmp.newFolder()
        every { c.filesDir } returns dir
    }

    /** A checkpoint of [n] records, each [size] bytes, as BRWalletSerializeTransactions writes it. */
    private fun checkpoint(n: Int, size: Int = 3): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u32(v: Long) { for (i in 0 until 4) out.write(((v shr (8 * i)) and 0xff).toInt()) }
        u32(n.toLong())
        repeat(n) { i -> u32(size.toLong()); u32(100L + i); u32(1_600_000_000L + i); repeat(size) { out.write(i) } }
        return out.toByteArray()
    }

    private fun u32(b: ByteArray, at: Int): Long =
        (0 until 4).fold(0L) { acc, i -> acc or ((b[at + i].toLong() and 0xff) shl (8 * i)) }

    // ── the format ──

    @Test fun `a record survives its encoding`() {
        val back = InFlightSend.decode(InFlightSend.encode(record))
        assertNotNull(back)
        assertEquals(txid, back!!.txid)
        assertArrayEquals(tx, back.signedTx())
        assertEquals(1_700_000_000L, back.timestampSec)
    }

    @Test fun `bytes that are not one whole record of a known version are no record`() {
        val good = InFlightSend.encode(record)
        assertNull(InFlightSend.decode(good.copyOf(good.size - 1)))           // cut short
        assertNull(InFlightSend.decode(good + byteArrayOf(0)))                 // trailing bytes
        assertNull(InFlightSend.decode(good.copyOf().also { it[0] = 2 }))      // a later version (a cancel's, PR 8)
        assertNull(InFlightSend.decode(good.copyOf().also { it[1] = 'Z'.code.toByte() }))
        assertNull(InFlightSend.decode(ByteArray(0)))
    }

    // ── the load: appended last, never first ──

    @Test fun `the send is appended as the LAST record of a whole checkpoint, unconfirmed, at its own time`() {
        val cp = checkpoint(2)
        val out = InFlightSend.appendLast(cp, record)!!
        assertEquals("the count says one more", 3L, SavedTransactionsCheckpoint.declaredCount(out))
        assertTrue("the blob is whole", SavedTransactionsStore.isComplete(out))
        assertArrayEquals("every checkpoint record is first, as it was", cp.copyOfRange(4, cp.size), out.copyOfRange(4, cp.size))
        val at = cp.size
        assertEquals(tx.size.toLong(), u32(out, at))
        assertEquals("unconfirmed (TX_UNCONFIRMED)", Int.MAX_VALUE.toLong(), u32(out, at + 4))
        assertEquals(1_700_000_000L, u32(out, at + 8))
        assertArrayEquals(tx, out.copyOfRange(at + 12, out.size))
    }

    /** The wallet tests its first record against its addresses (BRWallet.c): the send is never put first. */
    @Test fun `with no checkpoint record before it the send is not appended - it is not placed yet`() {
        assertNull("no checkpoint", InFlightSend.appendLast(null, record))
        assertNull("an empty one", InFlightSend.appendLast(checkpoint(0), record))
        assertNull("an unreadable one", InFlightSend.appendLast(byteArrayOf(1, 0), record))
    }

    @Test fun `a checkpoint that is not whole, or already at the record limit, is not appended to`() {
        val cp = checkpoint(2)
        assertNull(InFlightSend.appendLast(cp.copyOf(cp.size - 1), record))
        val atLimit = cp.copyOf().also {
            val v = SavedTransactionsCheckpoint.MAX_RECORDS
            for (i in 0 until 4) it[i] = ((v shr (8 * i)) and 0xff).toByte()
        }
        assertNull("one more and the reader would refuse the whole blob", InFlightSend.appendLast(atLimit, record))
    }

    // ── the load, wired as WalletManager runs it ──

    @Test fun `a checkpoint that loaded whole is loaded again with the send appended last`() {
        val cp = checkpoint(2)
        val loads = mutableListOf<ByteArray>()
        val did = InFlightSend.loadWith(cp, loaded = 2, record = record, rolledBack = emptySet(),
            load = { loads += it; SavedTransactionsCheckpoint.declaredCount(it)!!.toInt() }, deleteRecord = { error("not deleted") })
        assertEquals(InFlightSend.Loaded.APPENDED, did)
        assertEquals(1, loads.size)
        assertArrayEquals(InFlightSend.appendLast(cp, record), loads[0])
    }

    @Test fun `a short load, or no checkpoint record, leaves the send not placed and the load as it was`() {
        val loads = mutableListOf<ByteArray>()
        assertEquals(InFlightSend.Loaded.NOT_PLACED,
            InFlightSend.loadWith(checkpoint(2), loaded = 1, record = record, rolledBack = emptySet(), load = { loads += it; 0 }, deleteRecord = {}))
        assertEquals(InFlightSend.Loaded.NOT_PLACED,
            InFlightSend.loadWith(checkpoint(0), loaded = 0, record = record, rolledBack = emptySet(), load = { loads += it; 0 }, deleteRecord = {}))
        assertTrue(loads.isEmpty())
    }

    @Test fun `a load that does not take the send is undone - the checkpoint alone is loaded again`() {
        val cp = checkpoint(2)
        val loads = mutableListOf<ByteArray>()
        assertEquals(InFlightSend.Loaded.UNDONE,
            InFlightSend.loadWith(cp, loaded = 2, record = record, rolledBack = emptySet(), load = { loads += it; 2 }, deleteRecord = {}))
        assertEquals(2, loads.size)
        assertArrayEquals(cp, loads[1])
    }

    @Test fun `a record of a send that was taken back is deleted, never loaded`() {
        var deleted = false
        val loads = mutableListOf<ByteArray>()
        assertEquals(InFlightSend.Loaded.ROLLED_BACK_DELETED,
            InFlightSend.loadWith(checkpoint(2), loaded = 2, record = record, rolledBack = setOf(txid), load = { loads += it; 3 }, deleteRecord = { deleted = true }))
        assertTrue(deleted)
        assertTrue(loads.isEmpty())
    }

    @Test fun `WalletManager loads the record after the checkpoint and before the wallet is built`() {
        val wm = File("src/main/java/app/aroundtheblock/wallet/core/WalletManager.kt").readText()
        val ckpt = wm.indexOf("loaded = loadTxNative(savedTx)")
        val rec = wm.indexOf("loadInFlightRecord(savedTx, loaded)")
        val build = wm.indexOf("val success = restoreNative(")
        assertTrue("the order moved: $ckpt $rec $build", ckpt in 0 until rec && rec < build)
    }

    // ── the file ──

    @Test fun `the record is written durably, read back, and deleted`() {
        val c = ctx()
        assertNull(InFlightSend.load(c, scope))
        assertTrue(InFlightSend.write(c, record, scope))
        assertEquals("named through WalletStores", WalletStores.fileName("in_flight_send", scope), InFlightSend.file(c, scope).name)
        assertEquals(txid, InFlightSend.load(c, scope)!!.txid)
        assertTrue(InFlightSend.delete(c, scope))
        assertFalse(InFlightSend.file(c, scope).exists())
        assertNull(InFlightSend.load(c, scope))
    }

    @Test fun `a file that is not a record is deleted at the load, so it can never stop a start`() {
        val c = ctx()
        InFlightSend.file(c, scope).writeBytes(byteArrayOf(1, 2, 3))
        assertNull(InFlightSend.load(c, scope))
        assertFalse(InFlightSend.file(c, scope).exists())
    }

    @Test fun `it is cleared wherever the saved transactions are`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        assertTrue(SavedTransactionsStore.delete(c, scope))
        assertFalse("SavedTransactionsStore.delete left the in-flight record", InFlightSend.file(c, scope).exists())

        assertTrue(InFlightSend.write(c, record, scope))
        assertTrue(InFlightSend.write(c, record, WalletScope.legacy(true)))
        assertTrue(SavedTransactionsStore.deleteAllNetworks(c))
        assertFalse(InFlightSend.file(c, scope).exists())
        assertFalse(InFlightSend.file(c, WalletScope.legacy(true)).exists())
    }

    @Test fun `removing a wallet erases it by the list`() {
        assertTrue("in_flight_send" in WalletStores.WALLET_AND_NETWORK_FILES)
    }

    // ── while the wallet runs ──

    /** [tip] the header tip, which nothing may count from; [mark] the send gate's verified mark (the same unless a test sets them apart). */
    private class FakeNative(var held: Long = -1L, var tip: Long = 1_000L, var placeAnswer: Int = 1, var mark: Long = tip) : InFlightSend.Native {
        override fun verifiedMark(): Long = mark
        val calls = mutableListOf<String>()
        override fun heldHeight(txid: String): Long = held
        override fun place(signedTx: ByteArray, timestampSec: Long): Int {
            calls += "place"
            if (placeAnswer == 0) held = 0L
            return placeAnswer
        }
    }

    @Test fun `at a start a record the wallet holds is placed, one it does not is pending`() {
        assertEquals(InFlightSend.Placement.NONE, InFlightSend.placementAtLoad(null, FakeNative()))
        assertEquals(InFlightSend.Placement.PLACED, InFlightSend.placementAtLoad(record, FakeNative(held = 0L)))
        assertEquals(InFlightSend.Placement.PENDING, InFlightSend.placementAtLoad(record, FakeNative(held = -1L)))
    }

    @Test fun `a pending record is offered as the scan moves on, and placed once the wallet takes it`() {
        val n = FakeNative(placeAnswer = 1)
        var deleted = 0
        assertEquals(
            InFlightSend.Placement.PENDING to InFlightSend.Tended.STILL_PENDING,
            InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = false, native = n) { deleted++; true },
        )
        assertEquals("not deleted before the tip", 0, deleted)
        n.placeAnswer = 0
        assertEquals(
            InFlightSend.Placement.PLACED to InFlightSend.Tended.PLACED,
            InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = false, native = n) { deleted++; true },
        )
        assertEquals(listOf("place", "place"), n.calls)
    }

    @Test fun `at the tip a record the wallet still does not take is deleted, and only then may the flag go on`() {
        val n = FakeNative(placeAnswer = 1)
        assertFalse(InFlightSend.mayArmOverLimit(InFlightSend.Placement.PENDING))
        val (next, did) = InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = n) { true }
        assertEquals(InFlightSend.Tended.DELETED_UNPLACED_AT_TIP, did)
        assertTrue(InFlightSend.mayArmOverLimit(next))
        // A deletion that did not land keeps it pending, and the flag off.
        val (kept, _) = InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = n) { false }
        assertEquals(InFlightSend.Placement.PENDING, kept)
        assertFalse(InFlightSend.mayArmOverLimit(kept))
    }

    @Test fun `a placed record goes at 3 confirmations, or when the wallet no longer holds its send`() {
        var deletes = 0
        fun tend(held: Long, tip: Long) =
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = FakeNative(held = held, tip = tip)) { deletes++; true }
        assertEquals(InFlightSend.Tended.NOTHING, tend(held = 0L, tip = 1_000L).second)        // unconfirmed
        assertEquals(InFlightSend.Tended.NOTHING, tend(held = 999L, tip = 1_000L).second)      // 2 confirmations
        assertEquals(0, deletes)
        assertEquals(InFlightSend.Tended.DELETED_CONFIRMED, tend(held = 998L, tip = 1_000L).second)   // 3
        assertEquals(InFlightSend.Tended.DELETED_GONE, tend(held = -1L, tip = 1_000L).second)        // removed or beaten
        assertEquals(2, deletes)
    }

    /**
     * PR 343 final review (D7): confirmations are counted from the send gate's verified mark, the height the gate
     * counts its 3 against, never from the header tip. Headers past the mark are not verified; a record deleted
     * on them leaves a send the gate still waits on with no saved copy.
     */
    @Test fun `confirmations are counted from the gate's verified mark, not the header tip`() {
        var deletes = 0
        // held at 998: 3 confirmations by the header tip (1000), 2 by the verified mark (999).
        val n = FakeNative(held = 998L, tip = 1_000L, mark = 999L)
        assertEquals(InFlightSend.Placement.PLACED to InFlightSend.Tended.NOTHING,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = n) { deletes++; true })
        assertEquals("not deleted on header-only confirmations", 0, deletes)
        assertFalse("not replaced on header-only confirmations",
            InFlightSend.mayReplace(record, "cd".repeat(32), InFlightSend.Placement.PLACED, n))
        // No verified mark yet: nothing is counted, whatever the headers say.
        n.mark = 0L
        assertEquals(InFlightSend.Tended.NOTHING,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = n) { deletes++; true }.second)
        assertFalse(InFlightSend.mayReplace(record, "cd".repeat(32), InFlightSend.Placement.PLACED, n))
        // The mark reaches 1000: the third confirmation is verified, and the record goes.
        n.mark = 1_000L
        assertTrue(InFlightSend.mayReplace(record, "cd".repeat(32), InFlightSend.Placement.PLACED, n))
        assertEquals(InFlightSend.Tended.DELETED_CONFIRMED,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = n) { deletes++; true }.second)
        assertEquals(1, deletes)
    }

    // ── review 2 of PR 4 ──────────────────────────────────────────────

    /** High: the record holds one send; a new send may replace it only once tend would delete it. */
    @Test fun `the record is replaced only when its send no longer needs it`() {
        val other = "cd".repeat(32)
        fun may(held: Long, tip: Long = 1_000L, placement: InFlightSend.Placement = InFlightSend.Placement.PLACED) =
            InFlightSend.mayReplace(record, other, placement, FakeNative(held = held, tip = tip))
        assertTrue("no record", InFlightSend.mayReplace(null, other, InFlightSend.Placement.NONE, FakeNative()))
        assertTrue("the same send", InFlightSend.mayReplace(record, txid, InFlightSend.Placement.PENDING, FakeNative()))
        assertFalse("unconfirmed", may(held = 0L))
        assertFalse("2 confirmations", may(held = 999L))
        assertTrue("3 confirmations", may(held = 998L))
        assertTrue("placed and no longer held", may(held = -1L))
        assertFalse("not placed yet: the wallet may not know its coins are spent", may(held = -1L, placement = InFlightSend.Placement.PENDING))
        assertFalse("placement unknown", may(held = 998L, placement = InFlightSend.Placement.NONE))
        assertFalse("no tip", may(held = 998L, tip = 0L))
        val throwing = object : InFlightSend.Native by FakeNative() {
            override fun heldHeight(txid: String): Long = throw UnsatisfiedLinkError("x")
        }
        assertFalse("a height that cannot be read", InFlightSend.mayReplace(record, other, InFlightSend.Placement.PLACED, throwing))
    }

    /** Low: a record whose send was taken back is never placed by the tending pass, as at load. */
    @Test fun `a rolled-back record is deleted, never placed`() {
        val n = FakeNative(placeAnswer = 0)
        var deleted = 0
        assertEquals(
            InFlightSend.Placement.NONE to InFlightSend.Tended.DELETED_ROLLED_BACK,
            InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = false, native = n, rolledBack = setOf(txid)) { deleted++; true },
        )
        assertEquals(1, deleted)
        assertTrue("never offered to the wallet", n.calls.isEmpty())
        // Its deletion did not land: still not placed, and it keeps the flag off.
        val (kept, did) = InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = n, rolledBack = setOf(txid)) { false }
        assertEquals(InFlightSend.Placement.PENDING to InFlightSend.Tended.NOTHING, kept to did)
        assertTrue(n.calls.isEmpty())
    }

    @Test fun `with no record there is nothing to tend`() {
        val n = FakeNative()
        assertEquals(InFlightSend.Placement.NONE to InFlightSend.Tended.NOTHING,
            InFlightSend.tend(null, InFlightSend.Placement.PENDING, atTip = true, native = n) { true })
        assertTrue(n.calls.isEmpty())
    }

    @Test fun `the store's file name is under filesDir`() {
        val c = ctx()
        assertEquals(c.filesDir, InFlightSend.file(c, scope).parentFile)
        assertEquals(File(c.filesDir, "in_flight_send.bin"), InFlightSend.file(c, scope))
    }

    // ── review 3: the tending pass and the send order share the save lock; an unreadable record is kept ──

    /**
     * Important (review 3): the poll's tend read A (placed, 3 confirmations) and, before it deleted the file, the
     * send order wrote B under the save lock (A may be replaced). A delete by path then removed B's record: B on
     * the network, nothing on disk. tend now holds the save lock for its whole pass, so B's write waits for it.
     */
    @Test fun `the tending pass never deletes a record written after it read the old one`() {
        val c = ctx()
        val a = InFlightSend.Record("aa".repeat(32), byteArrayOf(1, 2, 3), 1L)
        val b = InFlightSend.Record("bb".repeat(32), byteArrayOf(4, 5, 6), 2L)
        assertTrue(InFlightSend.write(c, a, scope))
        InFlightSend.placement = InFlightSend.Placement.PLACED
        val persister = app.aroundtheblock.wallet.core.WalletTxPersister(c, scope = scope)
        var writer: Thread? = null
        val native = object : InFlightSend.Native {
            override fun heldHeight(txid: String): Long {
                // A was read; the send order now writes B (as SendOrder does, under the save lock).
                if (writer == null) {
                    writer = Thread { persister.saveInFlight(b.txid, b.signedTx()) }.also { it.start(); it.join(500) }
                }
                return 100L
            }
            override fun place(signedTx: ByteArray, timestampSec: Long) = -1
            override fun verifiedMark() = 102L
        }
        try {
            InFlightSend.tend(c, atTip = false, scope = scope, native = native)
            writer!!.join(5_000)
            assertFalse(writer!!.isAlive)
            assertEquals("B's record is on disk", b.txid, InFlightSend.load(c, scope)?.txid)
            assertEquals(InFlightSend.Placement.PLACED, InFlightSend.placement)
        } finally {
            InFlightSend.placement = InFlightSend.Placement.NONE
        }
    }

    /** The wired deletion is by txid: a record that is no longer the one read is not deleted. */
    @Test fun `deleteIf keeps a record of another send`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        assertFalse(InFlightSend.deleteIf(c, "cd".repeat(32), scope))
        assertEquals(txid, InFlightSend.load(c, scope)?.txid)
        assertTrue(InFlightSend.deleteIf(c, txid, scope))
        assertNull(InFlightSend.load(c, scope))
        assertTrue("no record: nothing left to delete", InFlightSend.deleteIf(c, txid, scope))
    }

    /**
     * Important (review 3): a record that cannot be read (an I/O error) is not a bad record. It used to be
     * deleted, and the next send then overwrote nothing: the send in flight had no saved copy. Now the read
     * error is an answer of its own: the file stays, nothing may replace it, and the tending pass does nothing.
     */
    @Test fun `an unreadable record is kept and refuses a replacement`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        val f = InFlightSend.file(c, scope)
        assertTrue(f.setReadable(false, false))
        org.junit.Assume.assumeFalse("running as root: the file stays readable", f.canRead())
        InFlightSend.placement = InFlightSend.Placement.PLACED
        try {
            assertTrue(runCatching { InFlightSend.load(c, scope) }.exceptionOrNull() is InFlightSend.UnreadableRecord)
            assertTrue("the record of a send in flight stays", f.exists())
            val persister = app.aroundtheblock.wallet.core.WalletTxPersister(c, scope = scope)
            assertFalse(persister.inFlightMayReplace("cd".repeat(32)))
            val n = FakeNative(placeAnswer = 0)
            assertEquals(InFlightSend.Tended.NOTHING, InFlightSend.tend(c, atTip = true, scope = scope, native = n))
            assertEquals(InFlightSend.Placement.PLACED, InFlightSend.placement)
            assertTrue(f.exists())
            assertEquals(InFlightSend.Placement.PENDING, InFlightSend.noteLoaded(c, scope, n))
            assertTrue(f.exists())
        } finally {
            f.setReadable(true, false)
            InFlightSend.placement = InFlightSend.Placement.NONE
        }
        assertEquals(txid, InFlightSend.load(c, scope)?.txid)
    }

    /** A file that was read whole and is not a record is still deleted: loading it can never stop a start. */
    @Test fun `a record that reads but does not decode is still deleted`() {
        val c = ctx()
        InFlightSend.file(c, scope).writeBytes(byteArrayOf(7, 7, 7))
        assertNull(InFlightSend.load(c, scope))
        assertFalse(InFlightSend.file(c, scope).exists())
    }
}
