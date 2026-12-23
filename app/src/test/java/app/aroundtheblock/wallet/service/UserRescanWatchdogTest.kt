package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TX-QUEUE PR 7: the sync watchdogs leave a rescan the user started to run. A rescan leaves the scan frontier where it
 * was, so to the watchdogs it looked frozen while the headers climbed: the tip-stall watchdog re-requested headers and
 * pinned a peer every 3 minutes and recreated the manager near the saved tip at 40 minutes, and the BIP158 watchdog
 * deleted the filter headers and recreated it once the headers climbed. The two loops are replayed here poll by poll
 * with the real policy functions, as SyncService runs them, around the one question they now ask first.
 */
class UserRescanWatchdogTest {

    private val minute = 60_000L
    private val scan = 23_000_000L                 // the scan frontier: frozen throughout
    private val top = 24_600_000L                  // where the headers stood, and where the peers are

    /** What fired over [minutes] of tip-stall polls, from a scan frozen 20 minutes, a rescan, then headers at [perSecond]. */
    private fun tipStall(standDown: Boolean, minutes: Int, perSecond: Long = 80L): List<String> {
        val rescan = UserRescan()
        var now = 20 * minute
        var mark = top
        var state = initialTipStallState(tip = mark, scan = scan, nowMs = 0L).step(mark, scan, now)
        rescan.started(from = top, manager = 1L, nowMs = now)
        mark = 22_000_000L                         // where the rescan went back to
        var lastTier2 = 0L; var lastFast = 0L
        val fired = mutableListOf<String>()
        repeat(minutes) { i ->
            now += minute; mark = minOf(top, mark + perSecond * 60)
            if (standDown && rescan.look(now, mark, manager = 1L, atTip = false)) {
                state = initialTipStallState(tip = mark, scan = scan, nowMs = now)
                return@repeat
            }
            state = state.step(tipNow = mark, scanNow = scan, nowMs = now)
            val window = isConvoyWindowFull(mark, scan)
            when {
                shouldForceReconnectOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, state.tier1Fired, 0) &&
                    now - lastTier2 >= 60 * minute -> { fired += "recreate@$i"; lastTier2 = now; state = state.copy(tier1Fired = false) }
                shouldRerequestHeadersOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window) && !state.tier1Fired ->
                    { fired += "rerequest@$i"; state = state.copy(tier1Fired = true) }
                shouldFastRecoverOnStall(8, state.scanStalledMs(now), state.blockTipStalledMs(now), window, 3 * minute) &&
                    now - lastFast >= 3 * minute -> { fired += "pin@$i"; lastFast = now }
            }
        }
        return fired
    }

    @Test fun `the tip-stall watchdog does nothing for an hour of a rescan that climbs at 80 headers a second`() {
        assertEquals(emptyList<String>(), tipStall(standDown = true, minutes = 60))
        val without = tipStall(standDown = false, minutes = 60)
        assertTrue("the replay sees what the watchdog did before: $without", without.any { it.startsWith("recreate") } && without.any { it.startsWith("pin") })
    }

    @Test fun `it resumes, with fresh clocks, when the rescan is over`() {
        // 2,600,000 headers at 300 a second: back in about 145 minutes. Its clocks then start again: its fast tier waits its own 3 minutes.
        val fired = tipStall(standDown = true, minutes = 200, perSecond = 300L)
        assertTrue(fired.toString(), fired.isNotEmpty() && fired.first().substringAfter('@').toInt() >= 144 + 3)
    }

    @Test fun `a rescan that stops climbing hands back to the watchdog within five minutes`() {
        val rescan = UserRescan()
        rescan.started(top, 1L, 0L)
        var now = 0L
        assertTrue(rescan.look(now, 22_000_100L, 1L, false))
        repeat(4) { now += minute; assertTrue(rescan.look(now, 22_000_100L, 1L, false)) }
        now += minute; assertEquals("a window with no climb", false, rescan.look(now, 22_000_100L, 1L, false))
        assertEquals("the rescan itself has not been given up yet", top, rescan.from())
        now += 1; rescan.look(now, 22_000_100L, 1L, false); assertEquals("five minutes without a header: it has stopped", null, rescan.from())
    }

    /** The BIP158 watchdog's destructive branch, which deletes the filter headers, over the same hour. */
    @Test fun `the BIP158 watchdog does not delete the filter headers while the rescan climbs`() {
        fun run(standDown: Boolean): Int {
            val rescan = UserRescan(); rescan.started(top, 1L, 0L)
            var now = 0L; var mark = 22_000_000L; var cfNetProgress = 0L; var scanProgress = 0L; var fired = 0
            repeat(240) {
                now += 15_000L; mark += 80 * 15
                if (standDown && rescan.look(now, mark, 1L, false)) { cfNetProgress = now; scanProgress = now; return@repeat }
                if (shouldRecoverFrozenCf(true, now - cfNetProgress, 22_000_000, false, now - scanProgress, 0)) { fired++; cfNetProgress = now; scanProgress = now }
            }
            return fired
        }
        assertEquals(0, run(standDown = true))
        assertTrue("the replay sees the deletion it stands down from", run(standDown = false) > 0)
    }

    private val sync = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText())
    private fun body(start: String): String = sync.code.substring(sync.code.indexOf(start)).let { it.substring(0, it.indexOf("\n    }\n")) }

    @Test fun `both loops ask first, and every recreate ends the rescan`() {
        for ((loop, first) in listOf("private fun startTipStallWatchdog()" to "state = state.step(", "private fun startBip158Watchdog(" to "val cfTipNow")) {
            val b = body(loop)
            val ask = b.indexOf("if (userRescanRunning()) {")
            assertTrue(loop, ask >= 0 && ask < b.indexOf(first))
            assertTrue(loop, b.substring(ask, b.indexOf(first)).contains("continue"))
        }
        assertTrue("a peer it pinned is let go", body("private fun startTipStallWatchdog()").let { it.substring(it.indexOf("if (userRescanRunning()) {")) }
            .substringBefore("state = initialTipStallState").contains("runCatching { NativeBridge.clearPinnedPeer() }"))
        val recreate = body("private suspend fun recreatePeerManagerResumingNearTip(")
        assertTrue(recreate.contains("UserRescan.PROCESS.end()"))
        assertTrue(body("private fun userRescanRunning()").contains("manager = runCatching { NativeBridge.peerManagerGeneration() }.getOrNull()"))
    }
}
