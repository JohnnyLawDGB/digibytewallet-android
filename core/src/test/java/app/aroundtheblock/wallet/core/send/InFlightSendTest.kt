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
        val build = wm.indexOf("val success = buildingWallet { restoreNative(")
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
        InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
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
            assertNull("where B stands is asked of the wallet, never carried over from A", InFlightSend.knownPlacement(scope))
        } finally {
            InFlightSend.walletBuilt(scope)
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
        InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
        try {
            assertTrue(runCatching { InFlightSend.load(c, scope) }.exceptionOrNull() is InFlightSend.UnreadableRecord)
            assertTrue("the record of a send in flight stays", f.exists())
            val persister = app.aroundtheblock.wallet.core.WalletTxPersister(c, scope = scope)
            assertFalse(persister.inFlightMayReplace("cd".repeat(32)))
            val n = FakeNative(placeAnswer = 0)
            assertEquals(InFlightSend.Tended.NOTHING, InFlightSend.tend(c, atTip = true, scope = scope, native = n))
            assertEquals(InFlightSend.Placement.PLACED, InFlightSend.knownPlacement(scope))
            assertTrue(f.exists())
            assertEquals(InFlightSend.Placement.PENDING, InFlightSend.noteLoaded(c, scope, n))
            assertTrue(f.exists())
        } finally {
            f.setReadable(true, false)
            InFlightSend.walletBuilt(scope)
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

    // ── PR 343 final review ───────────────────────────────────────────

    /**
     * Finding 3. `heldTransactionHeight` answered -1 for "held but invalid now" as for "not held", and the tending
     * pass deleted the record as "gone". A send the wallet holds as invalid can still beat its conflict to a block
     * (the sweep waits for that verdict to hold before it removes one): its record stays until the wallet either
     * no longer has it or has 3 confirmations of it.
     */
    @Test fun `a placed record whose send is held but invalid now is kept`() {
        var deletes = 0
        val n = FakeNative(held = HeldTx.INVALID)
        assertEquals(InFlightSend.Placement.PLACED to InFlightSend.Tended.NOTHING,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = true, native = n) { deletes++; true })
        assertEquals(0, deletes)
        // It wins after all: valid again, then confirmed. Only then does the record go.
        n.held = 998L
        assertEquals(InFlightSend.Tended.DELETED_CONFIRMED,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = n) { deletes++; true }.second)
        // Or it is removed for good: the wallet no longer has it.
        n.held = HeldTx.NOT_HELD
        assertEquals(InFlightSend.Tended.DELETED_GONE,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = false, native = n) { deletes++; true }.second)
        assertEquals(2, deletes)
    }

    /** A height that cannot be read (no wallet loaded, a call that throws) says nothing: the record stays. */
    @Test fun `a placed record is kept while its send's height cannot be read`() {
        var deletes = 0
        assertEquals(InFlightSend.Tended.NOTHING,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = true, native = FakeNative(held = HeldTx.UNKNOWN)) { deletes++; true }.second)
        val throwing = object : InFlightSend.Native by FakeNative() {
            override fun heldHeight(txid: String): Long = throw UnsatisfiedLinkError("x")
        }
        assertEquals(InFlightSend.Placement.PLACED to InFlightSend.Tended.NOTHING,
            InFlightSend.tend(record, InFlightSend.Placement.PLACED, atTip = true, native = throwing) { deletes++; true })
        assertEquals("a thrown height is not \"gone\"", 0, deletes)
    }

    @Test fun `a record is not replaced while its send is held but invalid, or cannot be asked`() {
        val other = "cd".repeat(32)
        assertFalse("held but invalid now: it may still confirm",
            InFlightSend.mayReplace(record, other, InFlightSend.Placement.PLACED, FakeNative(held = HeldTx.INVALID)))
        assertFalse("no wallet to ask",
            InFlightSend.mayReplace(record, other, InFlightSend.Placement.PLACED, FakeNative(held = HeldTx.UNKNOWN)))
        assertTrue("certainly no longer held",
            InFlightSend.mayReplace(record, other, InFlightSend.Placement.PLACED, FakeNative(held = HeldTx.NOT_HELD)))
    }

    @Test fun `at a start a record held as invalid is placed, and one that cannot be asked is pending`() {
        assertEquals(InFlightSend.Placement.PLACED, InFlightSend.placementAtLoad(record, FakeNative(held = HeldTx.INVALID)))
        assertEquals(InFlightSend.Placement.PENDING, InFlightSend.placementAtLoad(record, FakeNative(held = HeldTx.UNKNOWN)))
        val throwing = object : InFlightSend.Native by FakeNative() {
            override fun heldHeight(txid: String): Long = throw UnsatisfiedLinkError("x")
        }
        assertEquals(InFlightSend.Placement.PENDING, InFlightSend.placementAtLoad(record, throwing))
    }

    /**
     * Finding 4. The tending pass counts a send's confirmations from the send gate's VERIFIED MARK. The rule is
     * tested above through a fake; the one production line that picks the mark was not: changing it back to the
     * header tip (`getLastBlockHeight`) left every test green. The native library cannot load on a host JVM, so
     * the production bridge is held by its source.
     */
    @Test fun `the production bridge reads the gate's verified mark, never the header tip`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/core/send/InFlightSend.kt").readText()
        val bridge = src.substringAfter("object Bridge : Native {").substringBefore("\n    }\n")
        assertTrue("the production bridge was found", bridge.contains("override fun verifiedMark(): Long"))
        val body = bridge.substringAfter("override fun verifiedMark(): Long =").substringBefore("override fun").replace(Regex("\\s+"), "")
        assertEquals("app.aroundtheblock.wallet.core.bridge.NativeBridge.getSendGateVerifiedMark()", body)
        val code = src.lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("/**") || it.trim().startsWith("//") }.joinToString("\n")
        assertFalse("InFlightSend must not read the header tip at all", code.contains("getLastBlockHeight"))
        assertFalse(code.contains("getEstimatedBlockHeight"))
        assertEquals("the mark is read through the bridge in one place", 1, Regex("getSendGateVerifiedMark\\(\\)").findAll(code).count())
    }

    /**
     * Finding 6. The tending pass runs under the wallet's save lock for its whole length, the lock the send order
     * holds while it replaces the record. The test above passes with or without the lock (the deletion is by txid
     * as well); this one asks the lock itself: while the pass is inside a native call, no other thread can take it.
     */
    @Test fun `the tending pass holds the save lock while it reads the wallet`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
        val took = java.util.concurrent.atomic.AtomicBoolean(false)
        var other: Thread? = null
        var tookDuringPass: Boolean? = null
        val native = object : InFlightSend.Native {
            override fun heldHeight(txid: String): Long {
                if (other == null) {
                    other = Thread { app.aroundtheblock.wallet.core.WalletTxPersister.withSaveLock(scope) { took.set(true) } }
                        .also { it.start(); it.join(300) }
                    tookDuringPass = took.get()
                }
                return 0L
            }
            override fun place(signedTx: ByteArray, timestampSec: Long) = 1
            override fun verifiedMark() = 1_000L
        }
        try {
            assertEquals(InFlightSend.Tended.NOTHING, InFlightSend.tend(c, atTip = false, scope = scope, native = native))
            assertEquals("another thread took the save lock in the middle of the tending pass", false, tookDuringPass)
            other!!.join(5_000)
            assertTrue("the lock is free once the pass has returned", took.get())
        } finally {
            InFlightSend.walletBuilt(scope)
        }
    }

    /**
     * Finding 8. The placement used to be one process-wide value, set only when a sync started. A wallet rebuilt
     * in the same process without its record (it could not be appended) was still read as PLACED; the next pass
     * found the send "no longer held" and deleted the record of a send that was on the network. It is kept per
     * wallet and forgotten whenever a wallet object is built: the wallet now loaded is asked again.
     */
    @Test fun `a wallet rebuilt without its record does not lose the record`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        val held = FakeNative(held = 0L)
        try {
            assertEquals(InFlightSend.Placement.PLACED, InFlightSend.noteLoaded(c, scope, held))
            // The wallet object is rebuilt in this process; the record could not be appended, so the new object
            // does not hold the send, and its coins are not known yet.
            InFlightSend.walletBuilt(scope)
            assertNull("nothing is known of the new object", InFlightSend.knownPlacement(scope))
            val rebuilt = FakeNative(held = HeldTx.NOT_HELD, placeAnswer = 1)
            assertEquals("offered to the new wallet, not deleted as \"gone\"",
                InFlightSend.Tended.STILL_PENDING, InFlightSend.tend(c, atTip = false, scope = scope, native = rebuilt))
            assertEquals(txid, InFlightSend.load(c, scope)?.txid)
            assertEquals(InFlightSend.Placement.PENDING, InFlightSend.knownPlacement(scope))
            // The scan brings its coins in: placed again.
            rebuilt.placeAnswer = 0
            assertEquals(InFlightSend.Tended.PLACED, InFlightSend.tend(c, atTip = false, scope = scope, native = rebuilt))
            assertEquals(txid, InFlightSend.load(c, scope)?.txid)
        } finally {
            InFlightSend.walletBuilt(scope)
        }
    }

    @Test fun `the placement is kept per wallet`() {
        val other = WalletScope("0123456789abcdef", false)
        try {
            InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
            assertNull("another wallet's record is not placed by this one's", InFlightSend.knownPlacement(other))
            InFlightSend.setPlacement(other, InFlightSend.Placement.PENDING)
            assertEquals(InFlightSend.Placement.PLACED, InFlightSend.knownPlacement(scope))
            InFlightSend.walletBuilt(other)
            assertEquals("building one wallet forgets only its own", InFlightSend.Placement.PLACED, InFlightSend.knownPlacement(scope))
            assertNull(InFlightSend.knownPlacement(other))
        } finally {
            InFlightSend.walletBuilt(scope); InFlightSend.walletBuilt(other)
        }
    }

    /** The send order's question reads the wallet now loaded too, never a placement left by the object before it. */
    @Test fun `after a rebuild a record the new wallet does not hold is not replaced`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        val persister = app.aroundtheblock.wallet.core.WalletTxPersister(c, scope = scope)
        try {
            InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
            InFlightSend.walletBuilt(scope)
            assertFalse("not placed in the wallet now loaded: its send may be on the network with this as its only copy",
                persister.inFlightMayReplace("cd".repeat(32), FakeNative(held = HeldTx.NOT_HELD)))
        } finally {
            InFlightSend.walletBuilt(scope)
        }
    }

    /** Every native call that builds a wallet object forgets the placement (source: the library cannot load here). */
    @Test fun `WalletManager forgets the placement wherever it builds a wallet object`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/core/WalletManager.kt").readText()
        val code = src.lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("/**") || it.trim().startsWith("//") }.joinToString("\n")
        val builds = Regex("""\b(createNative|recoverNative|restoreNative)\(""").findAll(code).toList()
        assertEquals("the wallet-building calls this test knows (create, two recovers, the load from disk)", 4, builds.size)
        for (m in builds) {
            val before = code.substring(maxOf(0, m.range.first - 40), m.range.first)
            assertTrue("${m.value} is not inside buildingWallet { }: ...$before", before.trimEnd().endsWith("buildingWallet {"))
        }
        val helper = code.substringAfter("private fun buildingWallet(build: () -> Boolean): Boolean {").substringBefore("\n    }\n")
        assertTrue("whatever the build answers or throws, the placement is forgotten",
            helper.replace(Regex("\\s+"), " ").contains("build() } finally { app.aroundtheblock.wallet.core.send.InFlightSend.walletBuilt(scope)"))
        assertTrue("and no pass acts while it runs",
            helper.trimStart().startsWith("app.aroundtheblock.wallet.core.send.InFlightSend.walletBuilding(scope)"))
    }

    /**
     * A build does not hold the save lock. A pass that read "placed" of the object before it and "not held" of the
     * object after it would delete the record of a send on the network.
     */
    @Test fun `a pass overtaken by a wallet build deletes nothing and keeps no placement`() {
        val c = ctx()
        assertTrue(InFlightSend.write(c, record, scope))
        val overtaken = object : InFlightSend.Native by FakeNative() {
            override fun heldHeight(txid: String): Long {   // the old object is replaced before this answer
                InFlightSend.walletBuilding(scope); InFlightSend.walletBuilt(scope)
                return HeldTx.NOT_HELD
            }
        }
        val persister = app.aroundtheblock.wallet.core.WalletTxPersister(c, scope = scope)
        try {
            InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
            assertEquals(InFlightSend.Tended.NOTHING, InFlightSend.tend(c, atTip = true, scope = scope, native = overtaken))
            assertEquals("the record stays", txid, InFlightSend.load(c, scope)?.txid)
            assertNull("what was read of the old object is not kept for the new one", InFlightSend.knownPlacement(scope))
            InFlightSend.setPlacement(scope, InFlightSend.Placement.PLACED)
            assertFalse("nor may another send replace it", persister.inFlightMayReplace("cd".repeat(32), overtaken))
            // While the build runs nothing is asked at all.
            InFlightSend.walletBuilding(scope)
            val n = FakeNative(held = HeldTx.NOT_HELD)
            assertEquals(InFlightSend.Tended.NOTHING, InFlightSend.tend(c, atTip = true, scope = scope, native = n))
            assertTrue(n.calls.isEmpty())
            assertFalse(persister.inFlightMayReplace("cd".repeat(32), n))
            InFlightSend.noteLoaded(c, scope, FakeNative(held = 0L))
            assertNull(InFlightSend.knownPlacement(scope))
            assertEquals(txid, InFlightSend.load(c, scope)?.txid)
        } finally {
            InFlightSend.walletBuilt(scope)
        }
    }

    /** "Nothing could be done" with the offer (no wallet, a call that threw) is not the wallet refusing the send. */
    @Test fun `at the tip a record is given up only when the wallet answers that it does not hold it`() {
        var deletes = 0
        for (held in listOf(HeldTx.UNKNOWN, HeldTx.INVALID)) {
            assertEquals(InFlightSend.Placement.PENDING to InFlightSend.Tended.STILL_PENDING,
                InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = FakeNative(held = held, placeAnswer = -1)) { deletes++; true })
        }
        val throwing = object : InFlightSend.Native by FakeNative() {
            override fun place(signedTx: ByteArray, timestampSec: Long): Int = throw UnsatisfiedLinkError("x")
            override fun heldHeight(txid: String): Long = throw UnsatisfiedLinkError("x")
        }
        InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = throwing) { deletes++; true }
        assertEquals(0, deletes)
        // Bytes the wallet can never take (place -1 with a wallet loaded) do not hold the gate closed for good.
        assertEquals(InFlightSend.Tended.DELETED_UNPLACED_AT_TIP,
            InFlightSend.tend(record, InFlightSend.Placement.PENDING, atTip = true, native = FakeNative(held = HeldTx.NOT_HELD, placeAnswer = -1)) { deletes++; true }.second)
        assertEquals(1, deletes)
    }

    // ── the stranded-send sweep's wait (finding 6) ──

    @Test fun `the sweep waits for the record's send, for a waiting intent, and for everything while the record is unreadable`() {
        val none = Result.success<InFlightSend.Record?>(null)
        val stored = Result.success<InFlightSend.Record?>(record)
        val unreadable = Result.failure<InFlightSend.Record?>(InFlightSend.UnreadableRecord(null))
        val other = "cd".repeat(32)
        assertFalse("no record, no intent: an absent send may be settled", InFlightSend.sweepWaits(none, other) { false })
        assertTrue("its intent waits", InFlightSend.sweepWaits(none, other) { true })
        assertTrue("the record's own send waits to be placed", InFlightSend.sweepWaits(stored, txid) { false })
        assertFalse("another send does not", InFlightSend.sweepWaits(stored, other) { false })
        assertTrue("an unreadable record may name ANY send: every one waits", InFlightSend.sweepWaits(unreadable, other) { false })
        assertTrue(InFlightSend.sweepWaits(unreadable, txid) { false })
        assertTrue("an intent that cannot be read waits", InFlightSend.sweepWaits(none, other) { error("unreadable") })
    }
}
