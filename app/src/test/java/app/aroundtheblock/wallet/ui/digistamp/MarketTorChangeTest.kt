package app.aroundtheblock.wallet.ui.digistamp

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * MARKET-WEBVIEW-TOR: a change of the Tor setting, either way, starts the Market over. The notice's
 * answer is forgotten, the web data is marked for the next launch, the Market session is ended (the
 * retained view destroyed, cookies and storage cleared and read back), and only when that is
 * confirmed is the change settled. Until then the Market does not open; a reset that cannot be
 * confirmed keeps it closed. The WebView calls are the seams `MarketSessionEnd` already has; here
 * they are plain functions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MarketTorChangeTest {

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        MarketTorNotice.resetForTest()
    }

    @After fun tearDown() {
        unmockkStatic(Log::class)
        MarketTorNotice.resetForTest()
    }

    /** The web data's owner mark, as `WebSessionIsolation` keeps it. */
    private inner class World {
        val calls = mutableListOf<String>()
        var owner: String? = "legacy"
        var marks = true
        var ends = true
        var caches = true
        var restores = true
        var endGate: CompletableDeferred<Unit>? = null

        fun change(initial: Long = 0) = MarketTorChange(
            forgetNoticeAnswer = { calls += "forget"; MarketTorNotice.forget() },
            markWebDataTorChanged = { calls += "mark"; if (marks) owner = TOR_CHANGED; marks },
            clearHttpCache = { calls += "cache"; caches },
            endMarketSession = { calls += "end"; endGate?.await(); ends },
            restoreWebDataOwner = { calls += "restore"; if (restores && owner == TOR_CHANGED) owner = "legacy"; restores },
            initialChange = initial,
        )
    }

    private val TOR_CHANGED = "tor-changed"

    @Test fun `a new process with no change opens the Market`() {
        val change = World().change(initial = 0)
        assertTrue(change.isSettled(0))
    }

    @Test fun `a change is not settled until its reset is done`() = runTest {
        val w = World()
        val change = w.change()
        assertFalse("a change no reset has handled opened the Market", change.isSettled(1))
        change.settle(1)
        assertTrue(change.isSettled(1))
        assertEquals(listOf("forget", "mark", "cache", "end", "restore"), w.calls)
        assertEquals("the owner was not put back after a confirmed reset", "legacy", w.owner)
    }

    /** Develop's gap: Continue held for the process, whatever the setting did after it. */
    @Test fun `the notice is asked again after a change, even if the user continued before`() = runTest {
        MarketTorNotice.accept()
        assertFalse(MarketTorNotice.mustAsk(torEnabled = true))
        World().change().settle(1)
        assertTrue("a Continue from before the change passed the notice", MarketTorNotice.mustAsk(torEnabled = true))
    }

    @Test fun `the answer is forgotten before anything that can fail or wait`() = runTest {
        val w = World().apply { marks = false; ends = false }
        MarketTorNotice.accept()
        w.change().settle(1)
        assertEquals("forget", w.calls.first())
        assertTrue(MarketTorNotice.mustAsk(torEnabled = true))
    }

    @Test fun `the web data is marked for the next launch before the session is ended`() = runTest {
        val w = World()
        w.change().settle(1)
        assertTrue(w.calls.indexOf("mark") < w.calls.indexOf("end"))
    }

    /** The cache is cleared on the retained view, which the session end destroys: so first. */
    @Test fun `the HTTP cache is cleared before the session end releases the view`() = runTest {
        val w = World()
        w.change().settle(1)
        assertTrue("the cache was not cleared", "cache" in w.calls)
        assertTrue(w.calls.indexOf("cache") < w.calls.indexOf("end"))
    }

    @Test fun `a cache clear that failed keeps the Market closed and says so`() = runTest {
        val w = World().apply { caches = false }
        val change = w.change()
        change.settle(1)
        assertEquals(MarketTorChange.State.FAILED, change.state(1))
        assertFalse("the owner was put back after a cache that was not cleared", "restore" in w.calls)
        assertEquals(TOR_CHANGED, w.owner)
    }

    @Test fun `a cache clear that throws keeps the Market closed`() = runTest {
        val change = MarketTorChange(
            forgetNoticeAnswer = {}, markWebDataTorChanged = { true },
            clearHttpCache = { throw IllegalStateException("no WebView") },
            endMarketSession = { true }, restoreWebDataOwner = { true }, initialChange = 0,
        )
        change.settle(1)
        assertEquals(MarketTorChange.State.FAILED, change.state(1))
    }

    @Test fun `a reset still running is pending, not failed`() = runTest(UnconfinedTestDispatcher()) {
        val w = World().apply { endGate = CompletableDeferred() }
        val change = w.change()
        val job = launch { change.settle(1) }
        assertEquals("a running reset reads as failed (the user would be told to restart)", MarketTorChange.State.PENDING, change.state(1))
        w.endGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(MarketTorChange.State.SETTLED, change.state(1))
        job.cancel()
    }

    @Test fun `a session end that is not confirmed keeps the Market closed and leaves the mark`() = runTest {
        val w = World().apply { ends = false }
        val change = w.change()
        change.settle(1)
        assertFalse("an unconfirmed reset opened the Market", change.isSettled(1))
        assertEquals("the screen would not say why", MarketTorChange.State.FAILED, change.state(1))
        assertFalse("the owner was put back after an unconfirmed reset", "restore" in w.calls)
        assertEquals("the next launch would not clear the web data", TOR_CHANGED, w.owner)
    }

    @Test fun `a session end that throws keeps the Market closed`() = runTest {
        val w = World()
        val change = MarketTorChange(
            forgetNoticeAnswer = { MarketTorNotice.forget() },
            markWebDataTorChanged = { w.owner = TOR_CHANGED; true },
            clearHttpCache = { true },
            endMarketSession = { throw IllegalStateException("no WebView") },
            restoreWebDataOwner = { w.owner = "legacy"; true },
            initialChange = 0,
        )
        change.settle(1)
        assertFalse(change.isSettled(1))
        assertEquals(TOR_CHANGED, w.owner)
    }

    /** The in-process clear is what the invariant rests on; the mark only covers a process that dies. */
    @Test fun `a mark that did not land does not stop a confirmed reset`() = runTest {
        val w = World().apply { marks = false }
        val change = w.change()
        change.settle(1)
        assertTrue(change.isSettled(1))
        assertTrue("the session was not ended", "end" in w.calls)
        assertFalse("an owner the reset never marked was put back", "restore" in w.calls)
    }

    /** N2: reopening the app often returns to the same process, so the screen retries a FAILED reset. */
    @Test fun `a retry of a failed reset runs it whole and settles when it holds`() = runTest {
        val w = World().apply { ends = false }
        val change = w.change()
        change.settle(1)
        assertEquals(MarketTorChange.State.FAILED, change.state(1))
        w.calls.clear()
        w.ends = true
        MarketTorNotice.accept()
        assertEquals(MarketTorChange.State.SETTLED, change.retry(1))
        assertEquals("the retry did not run the whole reset", listOf("forget", "mark", "cache", "end", "restore"), w.calls)
        assertTrue(MarketTorNotice.mustAsk(torEnabled = true))
    }

    @Test fun `a retry that fails again stays FAILED`() = runTest {
        val w = World().apply { ends = false }
        val change = w.change()
        change.settle(1)
        assertEquals(MarketTorChange.State.FAILED, change.retry(1))
        assertEquals(2, w.calls.count { it == "end" })
    }

    @Test fun `a retry runs nothing for a change that is settled or still pending`() = runTest {
        val w = World()
        val change = w.change()
        assertEquals(MarketTorChange.State.SETTLED, change.retry(0))
        assertEquals(MarketTorChange.State.PENDING, change.retry(1))
        assertTrue("a retry ran a reset that was not FAILED", w.calls.isEmpty())
    }

    @Test fun `a retry and a reset never run at once`() = runTest(UnconfinedTestDispatcher()) {
        val w = World().apply { endGate = CompletableDeferred() }
        var inside = 0
        var most = 0
        val probe = MarketTorChange(
            forgetNoticeAnswer = { inside++; most = maxOf(most, inside) },
            markWebDataTorChanged = { true }, clearHttpCache = { true },
            endMarketSession = { w.endGate!!.await(); inside--; true },
            restoreWebDataOwner = { true }, initialChange = 0,
        )
        val a = launch { probe.settle(6) }
        val b = launch { probe.settle(7) }
        w.endGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("two resets ran at once", 1, most)
        a.cancel(); b.cancel()
    }

    @Test fun `an unbound process retries nothing`() = runTest {
        MarketTorChange.unbindForTest()
        assertEquals(MarketTorChange.State.PENDING, MarketTorChange.retryNow(0))
    }

    @Test fun `a failed reset is tried again on the next change`() = runTest {
        val w = World().apply { ends = false }
        val change = w.change()
        change.settle(1)
        assertFalse(change.isSettled(1))
        w.ends = true
        assertEquals("a later change reads as the failed one", MarketTorChange.State.PENDING, change.state(2))
        change.settle(2)
        assertTrue(change.isSettled(2))
        assertFalse("an old change reads as settled", change.isSettled(1))
    }

    @Test fun `following the setting resets once per change and catches up with a change made during a reset`() = runTest(UnconfinedTestDispatcher()) {
        val w = World()
        val changes = MutableStateFlow(0L)
        val change = w.change(initial = 0)
        val follower = launch { change.follow(changes) }
        assertTrue("the current value at bind was taken for a change", w.calls.isEmpty())

        w.endGate = CompletableDeferred()
        changes.value = 1
        assertFalse("the Market opened mid-reset", change.isSettled(1))
        changes.value = 2                       // the user flips it back while the first reset waits
        w.endGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue("the change made during the reset was never handled", change.isSettled(2))
        assertEquals("not one reset per change", 2, w.calls.count { it == "end" })
        follower.cancel()
    }

    /** What the old view's visits left (a destination, a return mark) goes with it. */
    @Test fun `releasing the retained view forgets its visits`() {
        DigistampWebViewHost.pendingUrl = "https://assets.digistamp.co/x"
        DigistampWebViewHost.reloadOnReturn = true
        DigistampWebViewHost.destroy()
        assertEquals(null, DigistampWebViewHost.pendingUrl)
        assertFalse(DigistampWebViewHost.reloadOnReturn)
        assertFalse(DigistampWebViewHost.exists())
    }

    @Test fun `an unbound process opens no Market`() {
        MarketTorChange.unbindForTest()
        assertFalse(MarketTorChange.isSettledNow(0))
        assertEquals(MarketTorChange.State.PENDING, MarketTorChange.stateNow(0))
    }
}
