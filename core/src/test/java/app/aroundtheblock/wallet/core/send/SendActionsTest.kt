package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TX-QUEUE PR 7: what a tap on an unconfirmed send runs, and when another may follow. */
@OptIn(ExperimentalCoroutinesApi::class)
class SendActionsTest {

    private val time = TestCoroutineScheduler()
    private val log = mutableListOf<String>()
    private var tried = TryAgain.Result.SENT
    private var check = ReportedConfirmations.Check.ASKED
    private var rescanStart: () -> Rescan.Start = { Rescan.Start.STARTED }
    private val actions = SendActions(
        CoroutineScope(StandardTestDispatcher(time)),
        tryAgain = { log += "try $it"; tried },
        rescan = { log += "rescan"; rescanStart() },
        checkAgain = { log += "check $it"; check },
        work = StandardTestDispatcher(time),
    )
    private fun result(txid: String = "a") = actions.status.value[txid]?.result
    private fun tap(action: Action, txid: String = "a") = actions.run(txid, action).also { time.runCurrent() }

    @Test fun `each action runs its own work, for the send that was tapped`() {
        tap(Action.TRY_AGAIN, "a"); tap(Action.CHECK_AGAIN, "b"); tap(Action.RESCAN, "c")
        assertEquals(listOf("try a", "check b", "rescan"), log)
        assertEquals(SendActions.Result.Tried(TryAgain.Result.SENT), result("a"))
        assertEquals(SendActions.Result.Checked(ReportedConfirmations.Check.ASKED), result("b"))
        assertEquals(SendActions.Result.Rescanned(Rescan.Start.STARTED), result("c"))
    }

    @Test fun `a second tap while one is under way starts nothing`() {
        assertTrue(actions.run("a", Action.TRY_AGAIN))
        assertFalse(actions.run("a", Action.TRY_AGAIN)); assertFalse(actions.run("a", Action.RESCAN))
        time.runCurrent(); assertEquals(listOf("try a"), log)
    }

    @Test fun `a send that went out waits a minute before it can go again`() {
        for (sent in listOf(TryAgain.Result.SENT, TryAgain.Result.EARLIER_ONLY)) {
            log.clear(); tried = sent
            assertTrue(tap(Action.TRY_AGAIN)); assertFalse(tap(Action.TRY_AGAIN))
            time.advanceTimeBy(59_000L); time.runCurrent(); assertFalse(tap(Action.TRY_AGAIN))
            assertTrue("another send has its own pause", tap(Action.TRY_AGAIN, "b"))
            time.advanceTimeBy(1_001L); time.runCurrent(); assertNull(result())
            assertEquals(listOf("try a", "try b"), log)
            time.advanceTimeBy(60_000L); time.runCurrent()
        }
    }

    @Test fun `one that did not go out can be tried at once, and its words go after a minute`() {
        tried = TryAgain.Result.NO_PEER
        assertTrue(tap(Action.TRY_AGAIN)); time.advanceTimeBy(30_000L); time.runCurrent()
        tried = TryAgain.Result.NOT_NOW; assertTrue(tap(Action.TRY_AGAIN))
        time.advanceTimeBy(31_000L); time.runCurrent()
        assertEquals("the first one's end took the second's words", SendActions.Result.Tried(TryAgain.Result.NOT_NOW), result())
        time.advanceTimeBy(30_000L); time.runCurrent(); assertNull(result())
    }

    @Test fun `a block that was asked for is not asked for again within the minute`() {
        assertTrue(tap(Action.CHECK_AGAIN)); assertFalse(tap(Action.CHECK_AGAIN))
        check = ReportedConfirmations.Check.NOT_ON_CHAIN; time.advanceTimeBy(60_001L); time.runCurrent()
        assertTrue(tap(Action.CHECK_AGAIN)); assertTrue("an answer that asked for nothing does not pause", tap(Action.CHECK_AGAIN))
    }

    @Test fun `a call that does not return frees the buttons after 30 seconds, and its late answer is still shown`() {
        val work = TestCoroutineScheduler()
        val slow = SendActions(CoroutineScope(StandardTestDispatcher(time)), { TryAgain.Result.SENT }, { Rescan.Start.STARTED }, { check },
            work = StandardTestDispatcher(work))
        assertTrue(slow.run("a", Action.TRY_AGAIN)); time.runCurrent()
        assertFalse(slow.status.value.getValue("a").mayRun)
        time.advanceTimeBy(29_000L); time.runCurrent(); assertFalse(slow.status.value.getValue("a").mayRun)
        time.advanceTimeBy(1_001L); time.runCurrent()
        assertEquals(SendActions.Result.TimedOut, slow.status.value.getValue("a").result)
        work.runCurrent(); time.runCurrent()
        assertEquals("the answer came after all", SendActions.Result.Tried(TryAgain.Result.SENT), slow.status.value.getValue("a").result)
    }

    @Test fun `one rescan is started at a time, from any send`() {
        assertTrue(actions.run("a", Action.RESCAN)); assertFalse(actions.run("b", Action.RESCAN))
        time.runCurrent(); assertEquals(listOf("rescan"), log)
    }

    @Test fun `work that throws ends as failed and may be tried again`() {
        rescanStart = { error("native") }
        assertTrue(tap(Action.RESCAN)); assertEquals(SendActions.Result.Failed, result()); assertTrue(tap(Action.RESCAN))
    }
}
