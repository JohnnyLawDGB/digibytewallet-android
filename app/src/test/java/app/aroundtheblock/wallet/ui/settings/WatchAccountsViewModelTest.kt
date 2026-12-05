package app.aroundtheblock.wallet.ui.settings

import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletManager.AccountsRebuild
import app.aroundtheblock.wallet.core.sync.AccountScan.SendWait
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts.Read
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The Settings ViewModel, run for real over a mocked WalletManager. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchAccountsViewModelTest {

    private val both = WatchedAccount.entries.toSet()
    private val wm = mockk<WalletManager>()
    private var wait: SendWait? = null
    private val restarts = AtomicInteger()
    private val resumes = AtomicInteger()

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { wm.wasRestored() } returns true
        every { wm.watchedAccounts() } returns Read.Known(emptySet())
        every { wm.accountScanHeight(any()) } returns 500L
        every { wm.addWatchedAccounts(any(), any(), any()) } returns true
        every { wm.rebuildForAccounts(any()) } returns AccountsRebuild.SENDS_PENDING
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm() = WatchAccountsViewModel(
        wm, sendWait = { wait }, recorded = { "same" }, amount = { "5 DGB" },
        restart = { restarts.incrementAndGet() }, resumeSync = { resumes.incrementAndGet() },
    )

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what, test())
    }

    private fun ready() = vm().also { v -> v.refresh(); until("the row was read") { v.shown.value != null } }

    private fun ended(v: WatchAccountsViewModel) = until("the flow ended") { v.result.value != null && !v.running.value }

    @Test fun `the height and the date reach the setting, and the same height the rebuild`() {
        val v = ready()
        v.start(77L)
        ended(v)
        verifyOrder {
            wm.accountScanHeight(77L)
            wm.addWatchedAccounts(both, 500L, 77L)
            wm.rebuildForAccounts(500L)
        }
        assertEquals(WatchAccountsResult.SENDS_PENDING, v.result.value)
        assertEquals(0, resumes.get())
        assertEquals(0, restarts.get())
    }

    @Test fun `I don't remember reaches the setting with no date`() {
        val v = ready()
        v.start(null)
        ended(v)
        verify(exactly = 1) { wm.addWatchedAccounts(both, 0L, null) }
        verify(exactly = 1) { wm.rebuildForAccounts(0L) }
    }

    @Test fun `a rebuild that did not start resumes the sync and does not restart`() {
        every { wm.rebuildForAccounts(any()) } returns AccountsRebuild.NOT_STARTED
        val v = ready()
        v.start(77L)
        until("the sync was resumed") { resumes.get() == 1 }
        assertEquals(WatchAccountsResult.SCAN_PENDING, v.result.value)
        assertEquals(0, restarts.get())
    }

    @Test fun `a started rebuild restarts once and does not resume the sync`() {
        every { wm.rebuildForAccounts(any()) } returns AccountsRebuild.STARTED
        val v = ready()
        v.start(77L)
        until("the app was restarted") { restarts.get() == 1 }
        assertEquals(0, resumes.get())
        assertTrue("the screen can be used again over a restart", v.running.value)
    }

    @Test fun `a double tap, also from a second screen, runs it once`() {
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        every { wm.rebuildForAccounts(any()) } answers { inside.countDown(); go.await(5, TimeUnit.SECONDS); AccountsRebuild.SENDS_PENDING }
        val first = ready()
        val second = ready()
        first.start(77L)
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        first.start(77L)
        second.start(78L)
        Thread.sleep(50)
        go.countDown()
        ended(first)
        verify(exactly = 1) { wm.addWatchedAccounts(any(), any(), any()) }
        verify(exactly = 1) { wm.rebuildForAccounts(any()) }
        assertNull(second.result.value)
        assertFalse(second.running.value)
    }

    @Test fun `it does not start before the row was read, nor from a row that may not`() {
        vm().start(77L)
        every { wm.watchedAccounts() } returns Read.Known(both)
        for (w in listOf(SendWait.SEARCHING, SendWait.RESTART, SendWait.UNREADABLE)) {
            wait = w
            ready().start(77L)
        }
        Thread.sleep(100)
        verify(exactly = 0) { wm.addWatchedAccounts(any(), any(), any()) }
    }

    @Test fun `a row that changed since it was shown stops it`() {
        val v = ready()
        every { wm.watchedAccounts() } returns Read.Known(both)
        wait = SendWait.SEARCHING
        v.start(77L)
        until("the new row is shown") { v.shown.value?.row == WatchAccountsRow.LOOKING }
        until("it stopped") { !v.running.value }
        verify(exactly = 0) { wm.addWatchedAccounts(any(), any(), any()) }
    }

    @Test fun `a wallet that was not restored cannot start it`() {
        every { wm.wasRestored() } returns false
        val created = ready()
        assertEquals(WatchAccountsRow.HIDDEN, created.shown.value!!.row)
        created.start(77L)
        // Also when the row alone would let it.
        wait = SendWait.SCAN_OWED
        val v = ready()
        assertTrue(v.shown.value!!.row.canStart)
        v.start(77L)
        until("it stopped") { !v.running.value }
        Thread.sleep(50)
        verify(exactly = 0) { wm.addWatchedAccounts(any(), any(), any()) }
    }

    @Test fun `the amount is shown only once the search is done`() {
        every { wm.watchedAccounts() } returns Read.Known(both)
        assertEquals("5 DGB", ready().shown.value!!.amount)
        wait = SendWait.SEARCHING
        assertEquals("", ready().shown.value!!.amount)
    }
}
