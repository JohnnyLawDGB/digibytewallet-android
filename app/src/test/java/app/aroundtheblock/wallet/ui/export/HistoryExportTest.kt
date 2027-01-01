package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.WalletState.Locked
import app.aroundtheblock.wallet.core.WalletState.NoWallet
import app.aroundtheblock.wallet.core.WalletState.Unlocked
import app.aroundtheblock.wallet.ui.export.HistoryExport.Left
import app.aroundtheblock.wallet.ui.export.HistoryExport.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One export from the tap to its end: the lock, the wallet it belongs to, and what is left when it does not end well. */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryExportTest {

    private class Wallet(var rowCount: Int = 3) : ExportWallet {
        override val state = MutableStateFlow<WalletState>(Unlocked)
        var identity = "one"
        var complete = mutableListOf(true)
        var held: Int? = null
        var reads = 0
        var recordsUnread = false
        var garbled = false
        /** Called for each row as its line is made. */
        var onRow: suspend (Int) -> Unit = {}
        private var made = 0
        override fun hold(): () -> Boolean { val was = identity; return { identity == was } }
        override fun historyComplete() = if (complete.size > 1) complete.removeAt(0) else complete[0]
        override suspend fun rows(): HistoryRows? {
            reads++
            if (rowCount < 0) return null
            val list = buildString {
                for (n in rowCount downTo 1) append("${"%064x".format(n)}|-$n|1|100|$n|0|0|1\n")   // newest first
                if (garbled) append("nonsense\n")
            }
            return HistoryRows(list, held ?: rowCount, recordsUnread) { row -> onRow(++made); "row ${row.shownTimestamp}" }
        }
    }

    private class Documents : ExportDocuments {
        val files = HashMap<String, ByteArrayOutputStream>().apply { put(NEW, ByteArrayOutputStream()) }
        val writes = mutableListOf<Int>()
        var opened = 0
        var deletes = true
        var onOpen: () -> Unit = {}
        var onWrite: (Int) -> Unit = {}
        var onClose: () -> Unit = {}
        override fun open(uri: String): OutputStream {
            opened++
            onOpen()
            val file = files.getValue(uri).apply { reset() }
            return object : OutputStream() {
                override fun write(b: Int) = error("one byte at a time")
                override fun write(b: ByteArray, off: Int, len: Int) { writes += len; onWrite(writes.size); file.write(b, off, len) }
                override fun close() = onClose()
            }
        }
        override fun isEmpty(uri: String) = files.getValue(uri).size() == 0
        override fun delete(uri: String) = deletes && files.remove(uri) != null
        override fun nameOf(uri: String) = "$uri.csv"
        fun text(uri: String = NEW) = files.getValue(uri).toString("UTF-8")
    }

    private class Mark : ExportMark {
        var name: String? = null
        var lands = true
        override fun name() = name
        override fun set(name: String): Boolean { if (lands) this.name = name; return lands }
        override fun clear(): Boolean { name = null; return true }
    }

    @After fun reset() { HistoryExport.leftAtWipe = false; HistoryExport.userWipes = false }

    private val mark = Mark()
    private val wallet = Wallet()
    private val documents = Documents()
    private val export = HistoryExport(wallet, documents, TestScope(UnconfinedTestDispatcher()), mark)
    private val phase get() = export.phase.value
    private fun whole(rows: Int) = HistoryCsv.BOM + HistoryCsv.HEADER + "\r\n" + (1..rows).joinToString("") { "row $it\r\n" }
    private fun choose(uri: String? = NEW) { assertTrue(export.asked()); export.picked(uri) }

    @Test fun `the file is the header and every row, oldest first`() {
        choose()
        assertEquals(Phase.Saved(3, mayBeIncomplete = false, recordsUnread = false), phase)
        assertEquals(whole(3), documents.text())
    }

    @Test fun `a wallet with no payments gets the header alone`() {
        wallet.rowCount = 0
        choose()
        assertEquals(Phase.Saved(0, mayBeIncomplete = false, recordsUnread = false), phase)
        assertEquals(whole(0), documents.text())
    }

    // ── the lock ─────────────────────────────────────────────────────────

    @Test fun `the lock the dialog brings neither loses the export nor lets it write, and it is written once`() {
        assertTrue(export.asked())
        wallet.state.value = Locked
        export.picked(NEW)
        assertEquals("written while locked", listOf(0, 0, 0), listOf(documents.opened, documents.writes.size, wallet.reads))
        wallet.state.value = Unlocked
        assertEquals(Phase.Saved(3, mayBeIncomplete = false, recordsUnread = false), phase)
        assertEquals(whole(3), documents.text())
        wallet.state.value = Locked; wallet.state.value = Unlocked
        assertEquals("written again", 1, documents.opened)
    }

    @Test fun `a lock in the middle stops the writing, and the unlock goes on with it`() {
        wallet.rowCount = 20_000
        wallet.onRow = { if (it == 10_000) wallet.state.value = Locked }
        choose()
        val before = documents.writes.size
        assertTrue(phase is Phase.Writing && before > 0 && documents.text() != whole(20_000))
        wallet.onRow = {}
        wallet.state.value = Unlocked
        assertEquals(whole(20_000), documents.text())
        assertEquals(1, documents.opened)
    }

    @Test fun `nothing is asked for while locked, and a second answer does not write a second file`() {
        wallet.state.value = Locked
        assertFalse(export.asked())
        wallet.state.value = Unlocked
        choose()
        documents.files["second"] = ByteArrayOutputStream()
        export.picked("second")
        assertEquals(1, documents.opened)
        assertFalse("an empty document is left behind", "second" in documents.files)
        assertTrue(NEW in documents.files)
    }

    @Test fun `a dialog that never answered can be opened again`() {
        assertTrue(export.asked())
        choose()
        assertTrue(phase is Phase.Saved)
    }

    // ── one wallet's ─────────────────────────────────────────────────────

    @Test fun `another wallet's rows never go into it`() {
        assertTrue(export.asked())
        wallet.state.value = Locked
        export.picked(NEW)
        wallet.identity = "two"
        wallet.state.value = Unlocked
        assertEquals(Phase.Failed(), phase)
        assertEquals(listOf(0, 0), listOf(wallet.reads, documents.opened))
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `a wallet that changes in the middle ends it, and the part written goes`() {
        wallet.rowCount = 20_000
        wallet.onRow = { if (it == 10_000) wallet.identity = "two" }
        choose()
        assertTrue(documents.writes.isNotEmpty())
        assertEquals(Phase.Failed(), phase)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `a wallet erased while the export waited ends it`() {
        assertTrue(export.asked())
        wallet.state.value = Locked
        export.picked(NEW)
        wallet.state.value = NoWallet
        assertEquals(Phase.Failed(), phase)
        assertTrue(documents.files.isEmpty())
    }

    // ── what does not end well ───────────────────────────────────────────

    @Test fun `closed without a place, nothing is claimed`() {
        choose(null)
        assertEquals(Phase.Cancelled(), phase)
        assertEquals(0, documents.opened)
    }

    @Test fun `a write that fails is no success, and the part written goes`() {
        wallet.rowCount = 20_000
        documents.onWrite = { if (it == 3) throw IOException("full") }
        choose()
        assertEquals(Phase.Failed(), phase)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `one that fails only when it is closed is no success either`() {
        documents.onClose = { throw IOException("the cloud said no") }
        choose()
        assertEquals(Phase.Failed(), phase)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `a part that cannot be deleted is named`() {
        documents.deletes = false
        documents.onWrite = { throw IOException("full") }
        choose()
        assertEquals(Phase.Failed(Left("new.csv")), phase)
    }

    @Test fun `stopped by the user, the part written goes`() {
        wallet.rowCount = 20_000
        wallet.onRow = { if (it == 10_000) wallet.state.value = Locked }
        choose()
        export.stop()
        assertEquals(Phase.Cancelled(), phase)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `a file of the user's own that was never opened is not deleted`() {
        documents.files["mine"] = ByteArrayOutputStream().apply { write("my own".toByteArray()) }
        documents.onOpen = { throw IOException("cannot be written") }
        choose("mine")
        assertEquals(Phase.Failed(), phase)
        assertEquals("my own", documents.text("mine"))
    }

    @Test fun `rows that cannot be read make no empty file`() {
        wallet.rowCount = -1
        choose()
        assertEquals(Phase.Failed(), phase)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `stopped before it was started, it still ends`() {
        val scope = TestScope(StandardTestDispatcher())
        val e = HistoryExport(wallet, documents, scope, mark)
        assertTrue(e.asked()); e.picked(NEW)
        e.stop()
        scope.testScheduler.advanceUntilIdle()
        assertEquals(Phase.Cancelled(), e.phase.value)
        assertTrue(documents.files.isEmpty())
    }

    // ── the process ends ─────────────────────────────────────────────────

    /** An export that has written a part and waits for an unlock. */
    private fun halfWritten() {
        wallet.rowCount = 20_000
        wallet.onRow = { if (it == 10_000) wallet.state.value = Locked }
        choose()
        assertTrue(phase is Phase.Writing && documents.writes.isNotEmpty())
    }

    @Test fun `the file is marked from before its first byte until it is whole or gone`() {
        documents.onWrite = { assertEquals("new.csv", mark.name) }
        choose()
        assertTrue(phase is Phase.Saved)
        assertNull(mark.name)
        documents.files[NEW] = ByteArrayOutputStream()
        documents.onWrite = { throw IOException("full") }
        choose()
        assertEquals(Phase.Failed(), phase)
        assertNull("the file is gone and still marked", mark.name)
    }

    @Test fun `a mark that does not land writes nothing`() {
        mark.lands = false
        choose()
        assertEquals(Phase.Failed(), phase)
        assertEquals(0, documents.writes.size)
        assertTrue(documents.files.isEmpty())
    }

    @Test fun `a restart ends the export and deletes its part first`() {
        halfWritten()
        export.endNow()
        assertTrue(documents.files.isEmpty())
        assertNull(mark.name)
        assertEquals(Phase.Cancelled(), phase)
    }

    @Test fun `a part that cannot be deleted is named by the next start, until the user has read it`() {
        documents.deletes = false
        halfWritten()
        export.endNow()
        assertEquals("new.csv", mark.name)
        val next = HistoryExport(Wallet(), Documents(), TestScope(UnconfinedTestDispatcher()), mark)
        assertEquals(Left("new.csv"), next.leftBefore.value)
        next.leftBeforeSeen()
        assertNull(next.leftBefore.value)
        assertNull(mark.name)
    }

    @Test fun `a wipe ends it before anything else, on the lock screen too, and is told only what is left`() {
        halfWritten()
        export.endForWipe()
        assertTrue(documents.files.isEmpty())
        assertFalse(HistoryExport.leftAtWipe)
    }

    @Test fun `a wipe that cannot see the part deleted goes on and keeps the fact for the start after it`() {
        documents.deletes = false
        halfWritten()
        HistoryExport.userWipes = true
        export.endForWipe()
        assertTrue(HistoryExport.leftAtWipe)
        assertNull("a name shown after the wipe", export.leftBefore.value)
    }

    @Test fun `a wipe the user did not start says nothing of the file, also after one that they did`() {
        documents.deletes = false
        halfWritten()
        export.endForWipe()
        assertFalse("told to whoever typed the wrong PINs", HistoryExport.leftAtWipe)
        HistoryExport.userWipes = true
        export.endForWipe()
        assertTrue(HistoryExport.leftAtWipe)
        // That wipe left the seed and the process ran on; now wrong PINs cause one.
        export.endForWipe()
        assertFalse("the user's own wipe speaks for the next one", HistoryExport.leftAtWipe)
    }

    @Test fun `a provider that does not answer holds nobody up`() {
        val stuck = CountDownLatch(1)
        val writing = CountDownLatch(1)
        documents.onWrite = { writing.countDown(); stuck.await(30, TimeUnit.SECONDS) }
        val e = HistoryExport(wallet, documents, CoroutineScope(Dispatchers.IO), mark)
        assertTrue(e.asked()); e.picked(NEW)
        assertTrue(writing.await(10, TimeUnit.SECONDS))
        HistoryExport.userWipes = true
        val from = System.nanoTime()
        e.endForWipe()
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - from)
        stuck.countDown()
        assertTrue("waited $waited ms", waited in 1_000..10_000)
        assertTrue(HistoryExport.leftAtWipe)
    }

    // ── what the user is told ────────────────────────────────────────────

    @Test fun `a history that is not whole is said, whenever that was seen`() {
        fun incomplete(set: Wallet.() -> Unit): Boolean {
            val w = Wallet().apply(set)
            val e = HistoryExport(w, Documents(), TestScope(UnconfinedTestDispatcher()), Mark())
            assertTrue(e.asked()); e.picked(NEW)
            return (e.phase.value as Phase.Saved).mayBeIncomplete
        }
        assertFalse(incomplete {})
        assertTrue("before", incomplete { complete = mutableListOf(false, true) })
        assertTrue("after", incomplete { complete = mutableListOf(true, false) })
        assertTrue("rows the core left out", incomplete { held = 4 })
        assertTrue("a row that does not read", incomplete { garbled = true })
    }

    @Test fun `names that could not be read are said`() {
        wallet.recordsUnread = true
        choose()
        assertTrue((phase as Phase.Saved).recordsUnread)
    }

    @Test fun `how it ended stays until it is dismissed, and one under way is not dismissed`() {
        choose()
        assertTrue(phase is Phase.Saved)
        export.dismiss()
        assertEquals(Phase.Idle, phase)
        assertTrue(export.asked())
        export.dismiss()
        assertEquals(Phase.Choosing, phase)
    }

    // ── size ─────────────────────────────────────────────────────────────

    @Test fun `a hundred thousand rows are written in small parts`() {
        wallet.rowCount = 100_000
        choose()
        assertEquals(100_000, (phase as Phase.Saved).rows)
        assertEquals(whole(100_000), documents.text())
        assertTrue("largest part: ${documents.writes.max()}", documents.writes.max() < 64 * 1024)
    }

    private companion object { const val NEW = "new" }
}
